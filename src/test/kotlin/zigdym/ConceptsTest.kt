package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** The learning mode's ideas, against the zig on PATH (0.17). */
class ConceptsTest {
    private val zig = ZigCompiler("zig")

    @Test
    fun everyIdeaInTheFileIsRead() {
        val text = Concepts::class.java.getResource("/learning/concepts.md")!!.readText()
        val headers = Regex("""^## (\S+)""", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList()
        assertEquals(headers, Concepts.all.map { it.id })
        assertTrue(Concepts.all.all { it.example.isNotBlank() && it.why.isNotBlank() })
        assertEquals("ids are unique", headers.size, headers.toSet().size)
    }

    /** What the lessons show must build with this zig: they teach the version the learner has. */
    @Test
    fun everyExampleCompiles() {
        val failed = Concepts.all.filterNot { c ->
            passes("const std = @import(\"std\");\n${c.example}\ntest { std.testing.refAllDecls(@This()); }\n")
        }.map { it.id }
        assertEquals(emptyList<String>(), failed)
    }

    /** The idea each habit from other languages in testData/habits gets, from the compiler's first error. */
    @Test
    fun eachHabitGetsItsIdea() {
        val expected = mapOf(
            "array_sum" to "slice-methods", "case_when" to "case-when", "const_reassign" to "const-var",
            "each_block" to "blocks", "elsif" to "else-if", "float_div" to "to-float", "for_in" to "for-in",
            "implicit_return" to "semicolon", "include" to "include", "interpolation" to "interpolation",
            "is_empty" to "empty", "is_nil" to "nil-check", "length" to "slice-len", "missing_try" to "try",
            "nil" to "nil", "no_semicolon" to "semicolon", "or_equals" to "or-equals", "param_mutate" to "const-var",
            "plus_concat" to "concat", "push" to "array-list", "puts" to "print", "raise" to "raise",
            "rescue" to "rescue", "safe_navigation" to "safe-navigation", "single_quotes" to "single-quotes",
            "size" to "slice-len", "string_eq" to "string-eq", "symbol" to "symbol", "times" to "blocks",
            "to_i" to "to-int", "to_s" to "to-string", "truthy_int" to "bool-condition",
            "truthy_optional" to "optional-condition", "unless" to "unless", "untyped_params" to "param-types",
            "untyped_var" to "var-type", "unused_var" to "unused", "upcase" to "case-change",
            "if_no_parens" to "condition-parens", "const_iterator" to "mutable-value",
            "ternary" to "ternary", "runtime_literal" to "runtime-literal", "split_each" to "iterator-loop",
        )
        val found = File("src/test/testData/habits").listFiles()!!.sorted().associate { file ->
            val source = file.readText().substringBefore("// ---- hidden from the model\n")
            val error = zig.check(source).errors.first()
            file.nameWithoutExtension to (Concepts.find(error, source.split("\n"))?.id ?: "none: ${error.message}")
        }
        assertEquals(expected, found)
    }

    /**
     * The other mistakes (from C, Rust, Python and older Zig) get the right idea or none: a lesson that
     * doesn't fit teaches the wrong thing. Ideas for them are added as tests here.
     */
    @Test
    fun otherMistakesGetTheRightIdeaOrNone() {
        val expected = mapOf(
            "andand" to "and-or", "oror" to "and-or", "syntax_c_int_as_bool" to "bool-condition",
            "syntax_c_switch_case" to "case-when", "syntax_char_vs_string" to "char-vs-string", "str_concat" to "concat",
            "syntax_for_in" to "for-in", "syntax_null_nil" to "nil", "syntax_missing_semicolon" to "semicolon",
            "single_quote_str" to "single-quotes", "new_length" to "slice-len", "syntax_len_call" to "slice-len",
            "str_eq" to "string-eq", "syntax_if_no_parens" to "condition-parens", "syntax_while_no_parens" to "condition-parens",
            "ternary" to "ternary",
        )
        val found = File("src/test/testData/mistakes").listFiles()!!.sorted().mapNotNull { file ->
            val source = file.readText().substringBefore("// ---- hidden from the model\n")
            val error = zig.check(source).errors.firstOrNull() ?: return@mapNotNull null
            Concepts.find(error, source.split("\n"))?.let { file.nameWithoutExtension to it.id }
        }.toMap()
        assertEquals(expected, found)
    }

    /**
     * ZIGDYM_PICK=<model>: the model's pick for every test mistake, ignoring the patterns, next to the
     * pattern's idea where there is one. Written to build/live-picks.tsv, for checking by hand.
     */
    @Test
    fun livePicks() {
        val model = System.getenv("ZIGDYM_PICK")
        org.junit.Assume.assumeTrue(model != null)
        val ollama = Ollama(System.getenv("ZIGDYM_OLLAMA") ?: "http://localhost:11434", model!!)
        val rows = listOf("habits", "mistakes").flatMap { dir ->
            File("src/test/testData/$dir").listFiles()!!.sorted().mapNotNull { file ->
                val source = file.readText().substringBefore("// ---- hidden from the model\n")
                val lines = source.split("\n")
                val error = zig.check(source).errors.firstOrNull() ?: return@mapNotNull null
                val label = Concepts.find(error, lines)?.id ?: "-"
                val start = System.nanoTime()
                val pick = Concepts.pick(error, lines, ollama)?.id ?: "none"
                val ms = (System.nanoTime() - start) / 1_000_000
                listOf("$dir/${file.nameWithoutExtension}", label, pick, "$ms", error.message.take(70), lines[error.line - 1].trim().take(60))
            }
        }
        val labeled = rows.filter { it[1] != "-" }
        val summary = "labeled ${labeled.size}: same ${labeled.count { it[1] == it[2] }}, " +
            "other idea ${labeled.count { it[2] != "none" && it[1] != it[2] }}, none ${labeled.count { it[2] == "none" }}; " +
            "unlabeled ${rows.size - labeled.size}: picked ${rows.count { it[1] == "-" && it[2] != "none" }}; " +
            "median ${rows.map { it[3].toLong() }.sorted()[rows.size / 2]} ms"
        File("build/live-picks.tsv").writeText(rows.joinToString("\n") { it.joinToString("\t") } + "\n# $summary\n")
        println(summary)
    }

    private fun passes(source: String): Boolean {
        val file = File.createTempFile("concept", ".zig").apply { writeText(source) }
        try {
            val process = ProcessBuilder("zig", "test", file.path).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val ok = process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0
            if (!ok) println(source + output)
            return ok
        } finally {
            file.delete()
        }
    }
}
