package com.helltar.vusan

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.fail

/**
 * The top-level packages form layers: no package reaches, through any chain of imports, back to itself.
 *
 * Two packages that import each other are one package split in two, and a change to either ripples through
 * both; `docs/architecture/layers.md` draws the order this holds. Only imports between top-level packages
 * count: `tools/` and its tool sets, or `telegram/` and its parts, are one family each.
 */
class PackageLayersTest {

    @Test
    fun `no top-level package imports its way back to itself`() {
        val imports = importsBetweenPackages()
        val cycles = stronglyConnected(imports).filter { it.size > 1 }

        if (cycles.isNotEmpty()) {
            fail(
                "these packages import each other, directly or through others:\n" +
                        cycles.joinToString("\n") { cycle ->
                            cycle.sorted().joinToString("\n") { from -> "  $from -> ${imports[from].orEmpty().filter { it in cycle }.sorted()}" }
                        } +
                        "\n\nmove what both need to the lower one, or into a package of its own.",
            )
        }
    }

    // package -> the other top-level packages its files import
    private fun importsBetweenPackages(): Map<String, Set<String>> {
        val sources = projectRoot().resolve("src/main/kotlin")

        return sources.walk()
            .filter { it.isRegularFile() && it.extension == "kt" }
            .map { file ->
                val lines = file.readLines()
                val from = lines.firstNotNullOfOrNull { PACKAGE.find(it)?.groupValues?.get(1) }?.topLevel() ?: ROOT
                val to = lines.mapNotNull { IMPORT.find(it)?.groupValues?.get(1)?.topLevel() }.filter { it != from }

                from to to
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, targets) -> targets.flatten().toSet() }
    }

    // a class nested in the import keeps its capital, so the first segment is the package
    private fun String.topLevel(): String =
        split('.').first().takeIf { it.isNotEmpty() && it.first().isLowerCase() } ?: ROOT

    // tarjan's algorithm: each component is a set of packages that all reach one another
    private fun stronglyConnected(graph: Map<String, Set<String>>): List<Set<String>> {
        val index = HashMap<String, Int>()
        val low = HashMap<String, Int>()
        val stack = ArrayDeque<String>()
        val components = mutableListOf<Set<String>>()

        fun visit(node: String) {
            index[node] = index.size
            low[node] = index.getValue(node)
            stack.addLast(node)

            for (next in graph[node].orEmpty()) {
                if (next !in index) {
                    visit(next)
                    low[node] = minOf(low.getValue(node), low.getValue(next))
                } else if (next in stack) {
                    low[node] = minOf(low.getValue(node), index.getValue(next))
                }
            }

            if (low[node] == index[node]) {
                val component = mutableSetOf<String>()

                do {
                    val member = stack.removeLast()
                    component += member
                } while (member != node)

                components += component
            }
        }

        graph.keys.forEach { if (it !in index) visit(it) }

        return components
    }

    private fun projectRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { it.resolve("src/main/kotlin").exists() }
            ?: fail("could not locate the project root from ${Path.of("").toAbsolutePath()}")

    private companion object {
        const val ROOT = "(root)"
        val PACKAGE = Regex("""^package\s+com\.helltar\.vusan\.?([\w.]*)""")
        val IMPORT = Regex("""^import\s+com\.helltar\.vusan\.([\w.]+)""")
    }
}
