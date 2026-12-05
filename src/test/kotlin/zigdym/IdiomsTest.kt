package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Each file in src/test/testData/idioms starts with `// expect: <line> => <rewrite>` or `// expect: nothing`.
 * The rewrite must keep the file compiling, and the hidden test must pass before and after it.
 */
class IdiomsTest {
    private val zig = ZigCompiler("zig", null, OutdatedStdTest.STD)

    @Test
    fun examples() {
        val problems = File("src/test/testData/idioms").listFiles()!!.sorted().mapNotNull { file ->
            val (source, hidden) = file.readText().split("// ---- hidden\n")
            val expect = source.lineSequence().first().removePrefix("// expect: ")
            if (!passes(source + hidden)) return@mapNotNull "${file.name}: the original doesn't pass its test"
            val check = zig.check(source)
            val lines = source.split("\n")
            val accepted = Idioms.find(lines).filter { zig.analyses(source, it.line) }.mapNotNull { match ->
                match.candidates.firstOrNull { candidate ->
                    zig.keepsWorking(check, zig.check(lines.toMutableList().also { it[match.line - 1] = candidate }.joinToString("\n")))
                }?.let { match to it }
            }
            val got = accepted.joinToString { "${it.first.original.trim()} => ${it.second.trim()}" }.ifEmpty { "nothing" }
            when {
                got != expect -> "${file.name}: expected $expect, got $got"
                accepted.isEmpty() -> null
                else -> {
                    val (match, rewrite) = accepted.single()
                    val rewritten = lines.toMutableList().also { it[match.line - 1] = rewrite }.joinToString("\n")
                    if (passes(rewritten + hidden)) null else "${file.name}: the rewrite changes what the code does"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun indentationAndCommentsAreKept() {
        val match = Idioms.find(listOf("        for (&buf) |*b| b.* = 0; // clear")).single()
        assertEquals("        @memset(&buf, 0); // clear", match.candidates.first())
    }

    private fun passes(source: String): Boolean {
        val dir = kotlin.io.path.createTempDirectory("idiom").toFile()
        try {
            val file = File(dir, "t.zig").apply { writeText(source) }
            val process = ProcessBuilder("zig", "test", file.path, "--cache-dir", File(dir, "c").path)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            return process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            dir.deleteRecursively()
        }
    }
}
