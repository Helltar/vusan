package com.helltar.vusan

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.fail

/**
 * Only `telegram/` talks to the Bot API.
 *
 * Shared code may know it serves telegram (its formatting, its limits, its ids) but holds no `TelegramClient`
 * and imports neither the SDK nor the `telegram/` package, so the agent, tools and scheduler stay testable
 * with plain fakes and the Bot API's mechanics stay in one place. This walks every package outside
 * `telegram/` and fails on such an import; the exception list is empty, the state to hold.
 *
 * **What this does not catch.** A shared file can reach the client *through another type* and pass:
 * `AgentRunner` once held a `StickerCatalog` holding a `TelegramClient` while importing nothing from
 * `telegram/`. A green run means no shared file names the SDK or the package, not that none reaches it; check
 * what the constructors actually take.
 */
class PlatformBoundaryTest {

    @Test
    fun `nothing outside telegram imports the Bot API or its package`() {
        val root = projectRoot()
        val offenders =
            sequenceOf("src/main/kotlin", "src/test/kotlin")
                .map(root::resolve)
                .flatMap { it.kotlinFiles() }
                .filterNot { "/telegram/" in it.pathIn(root) }
                .filter { it.hasTelegramImport() }
                .map { it.pathIn(root) }
                .toSet()

        val regrown = offenders - ALLOWED.keys - COMPOSITION_ROOT
        val cleaned = ALLOWED.keys - offenders

        if (regrown.isNotEmpty()) {
            fail(
                "these files outside telegram/ started importing Telegram:\n" +
                        regrown.sorted().joinToString("\n") { "  $it" } +
                        "\n\nreach the Bot API only from telegram/, or add the file to " +
                        "PlatformBoundaryTest.ALLOWED with the reason it cannot be.",
            )
        }

        if (cleaned.isNotEmpty()) {
            fail(
                "these files no longer import Telegram — drop them from PlatformBoundaryTest.ALLOWED:\n" +
                        cleaned.sorted().joinToString("\n") { "  $it" },
            )
        }
    }

    private fun Path.kotlinFiles(): Sequence<Path> =
        if (exists()) walk().filter { it.isRegularFile() && it.extension == "kt" } else emptySequence()

    private fun Path.hasTelegramImport(): Boolean =
        readLines().any { TELEGRAM_IMPORT.containsMatchIn(it) }

    private fun Path.pathIn(root: Path): String = relativeTo(root).toString()

    // the working directory is the project under gradle, but not under every ide runner.
    private fun projectRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { it.resolve("src/main/kotlin").exists() }
            ?: fail("could not locate the project root from ${Path.of("").toAbsolutePath()}")

    private companion object {
        val TELEGRAM_IMPORT = Regex("""^import\s+(org\.telegram\.|com\.helltar\.vusan\.telegram\.)""")

        // the composition root wires `telegram/` in, so it is expected to name it: exempt rather than
        // allowlisted.
        val COMPOSITION_ROOT = setOf("src/main/kotlin/com/helltar/vusan/Main.kt")

        /**
         * Shared files still reaching into telegram, and what each waits for. Empty, the state to hold: a new
         * entry means the boundary moved the wrong way. A tool that needs the Bot API client belongs in
         * `telegram/tools/` and reaches the registry through `PlatformToolSets`.
         */
        val ALLOWED = emptyMap<String, String>()
    }
}
