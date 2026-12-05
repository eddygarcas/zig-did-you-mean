package zigdym

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Scores real Ollama models on src/test/testData/mistakes. Opt-in:
 * ZIGDYM_MODELS=qwen3:14b,qwen2.5:latest ./gradlew test --tests '*LiveModelTest' --rerun
 * The report is written to build/live-models.txt.
 */
class LiveModelTest {
    @Test
    fun score() {
        val models = System.getenv("ZIGDYM_MODELS")?.split(",").orEmpty()
        assumeTrue("ZIGDYM_MODELS is not set", models.isNotEmpty())
        val report = File("build/live-models.txt").apply { writeText("") }
        val zig = ZigCompiler("zig", null, OutdatedStdTest.STD)
        for (model in models) {
            val suggester = Suggester(zig, Ollama("http://localhost:11434", model, "10m"))
            val results = File("src/test/testData/mistakes").listFiles()!!.sorted().map { file ->
                val (source, hidden) = file.readText().split("// ---- hidden from the model\n")
                val check = zig.check(source)
                val start = System.nanoTime()
                val suggestion = check.errors.firstOrNull()?.let { suggester.suggest(source, check, it) }
                val seconds = (System.nanoTime() - start) / 1e9
                val verdict = when {
                    check.errors.isEmpty() -> "NOT DETECTED"
                    suggestion == null -> "none"
                    passes(source.replace(suggestion.original, suggestion.replacement) + hidden) -> "OK"
                    else -> "WRONG"
                }
                report.appendText("%-18s %-13s %5.1fs  %s\n".format(
                    file.nameWithoutExtension, verdict, seconds, suggestion?.replacement?.trim() ?: check.errors.firstOrNull()?.message))
                verdict
            }
            report.appendText("== $model: ${results.groupingBy { it }.eachCount()}\n\n")
        }
    }

    private fun passes(source: String): Boolean {
        val file = File.createTempFile("live", ".zig").apply { writeText(source) }
        try {
            val process = ProcessBuilder("zig", "test", file.path)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            file.delete()
        }
    }
}
