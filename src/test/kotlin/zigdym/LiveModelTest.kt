package zigdym

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Scores real Ollama models on src/test/testData/mistakes. Opt-in:
 * ZIGDYM_MODELS=qwen3:14b,qwen2.5:latest ./gradlew test --tests '*LiveModelTest' --rerun
 * The report is written to build/live-models.txt. ZIGDYM_CASES=habits scores src/test/testData/habits instead,
 * and ZIGDYM_OLLAMA sets the Ollama address.
 */
class LiveModelTest {
    @Test
    fun score() {
        val models = System.getenv("ZIGDYM_MODELS")?.split(",").orEmpty()
        assumeTrue("ZIGDYM_MODELS is not set", models.isNotEmpty())
        val report = File("build/live-models.txt").apply { writeText("") }
        // Where each case's time went: model requests, prompt and answer tokens, model and other time.
        val timing = File("build/live-timing.tsv").apply { writeText("case\tverdict\tseconds\trequests\tprompt_tokens\tanswer_tokens\tprompt_s\tanswer_s\tload_s\tother_s\n") }
        val zig = ZigCompiler("zig", null, OutdatedStdTest.STD)
        for (model in models) {
            var raw = ""
            val stats = mutableListOf<com.google.gson.JsonObject>()
            val ollama = Ollama(System.getenv("ZIGDYM_OLLAMA") ?: "http://localhost:11434", model, "10m").apply { onStats = { stats += it } }
            val suggester = Suggester(zig, ollama, onAnswer = { raw += it + "\n" })
            val only = System.getenv("ZIGDYM_ONLY")?.split(",") // file names, to look into a few
            val results = File("src/test/testData/" + (System.getenv("ZIGDYM_CASES") ?: "mistakes")).listFiles()!!.sorted()
                .filter { only == null || it.nameWithoutExtension in only }.map { file ->
                val (source, hidden) = file.readText().split("// ---- hidden from the model\n")
                val check = zig.check(source)
                raw = ""
                stats.clear()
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
                if (verdict != "OK" && System.getenv("ZIGDYM_ONLY") != null) report.appendText(raw)
                fun sum(key: String) = stats.sumOf { it[key]?.asLong ?: 0L }
                val modelSeconds = sum("total_duration") / 1e9
                timing.appendText(listOf(file.nameWithoutExtension, verdict, "%.1f".format(seconds), stats.size, sum("prompt_eval_count"),
                    sum("eval_count"), "%.1f".format(sum("prompt_eval_duration") / 1e9), "%.1f".format(sum("eval_duration") / 1e9),
                    "%.1f".format(sum("load_duration") / 1e9), "%.1f".format(seconds - modelSeconds)).joinToString("\t") + "\n")
                verdict
            }
            report.appendText("== $model: ${results.groupingBy { it }.eachCount()}\n\n")
        }
    }

    /**
     * Scores reviews on src/test/testData/reviews, each `// expect: change` or `// expect: nothing`.
     * WRONG means a shown rewrite changed what the code does (its hidden test fails); NOISE, a rewrite of fine code.
     */
    @Test
    fun reviews() {
        val models = System.getenv("ZIGDYM_MODELS")?.split(",").orEmpty()
        assumeTrue("ZIGDYM_MODELS is not set", models.isNotEmpty())
        val report = File("build/live-reviews.txt").apply { writeText("") }
        val zig = ZigCompiler("zig", null, OutdatedStdTest.STD)
        for (model in models) {
            var raw = ""
            val reviewer = Reviewer(zig, Ollama("http://localhost:11434", model, "10m"), onAnswer = { raw += it.replace("\\s+".toRegex(), " ") + "\n      " })
            val results = File("src/test/testData/reviews").listFiles()!!.sorted().map { file ->
                val (source, hidden) = file.readText().split("// ---- hidden\n")
                val wanted = source.lineSequence().first().removePrefix("// expect: ")
                val lines = source.split("\n")
                raw = ""
                val start = System.nanoTime()
                val found = reviewer.review(source, zig.check(source), Functions.find(lines).first())
                val seconds = (System.nanoTime() - start) / 1e9
                val rewritten = lines.toMutableList().also { l -> found.forEach { l[it.line - 1] = it.replacement } }.joinToString("\n")
                val verdict = when {
                    found.isEmpty() -> if (wanted == "nothing") "OK" else "none"
                    !passes(rewritten + hidden) -> "WRONG"
                    wanted == "nothing" -> "NOISE"
                    else -> "OK"
                }
                report.appendText("%-14s %-6s %5.1fs  %s\n".format(
                    file.nameWithoutExtension, verdict, seconds, found.joinToString(" | ") { it.replacement.trim() + "  -- " + it.reason }))
                if (verdict != "OK") report.appendText("      model: $raw\n")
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
