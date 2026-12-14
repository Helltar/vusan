package com.helltar.vusan.config

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.fail

/**
 * Only `AppConfig.Companion` reads the environment, so every setting is parsed, defaulted and documented in one
 * place.
 *
 * detekt's `ForbiddenMethodCall` would say the same, but it needs type resolution, which the `detekt` task the
 * build runs does not have; a call to `System.getenv` needs no import, so `ForbiddenImport` cannot see it either.
 */
class EnvAccessTest {

    @Test
    fun `only AppConfig reads the environment`() {
        val root = projectRoot()
        val offenders =
            root.resolve("src/main/kotlin")
                .walk()
                .filter { it.isRegularFile() && it.extension == "kt" }
                .filterNot { it.relativeTo(root).toString() == APP_CONFIG }
                .filter { file -> file.readText().let { GETENV.containsMatchIn(it) || DOTENV_IMPORT.containsMatchIn(it) } }
                .map { it.relativeTo(root).toString() }
                .sorted()
                .toList()

        if (offenders.isNotEmpty()) {
            fail(
                "these files read the environment themselves:\n" +
                        offenders.joinToString("\n") { "  $it" } +
                        "\n\nadd the setting to AppConfig, read through readEnv or requireEnv, and pass it in.",
            )
        }
    }

    // the working directory is the project under gradle, but not under every ide runner.
    private fun projectRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { it.resolve("src/main/kotlin").exists() }
            ?: fail("could not locate the project root from ${Path.of("").toAbsolutePath()}")

    private companion object {
        const val APP_CONFIG = "src/main/kotlin/com/helltar/vusan/config/AppConfig.kt"

        val GETENV = Regex("""\bgetenv\s*\(""")
        val DOTENV_IMPORT = Regex("""^import\s+io\.github\.cdimascio\.dotenv\.""", RegexOption.MULTILINE)
    }
}
