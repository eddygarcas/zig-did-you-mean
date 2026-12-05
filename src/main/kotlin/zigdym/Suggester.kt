package zigdym

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Something to show on one line: a compile error with a suggestion, or code that works but isn't the
 * current way ([weak]), with or without a suggestion so far. [note] is shown under the suggestion.
 */
data class Finding(val line: Int, val text: String, val note: String?, val weak: Boolean, val suggestion: Suggestion?)

/** [error] is the compiler's message for the line, which together with [original] identifies the saved fix. */
data class Suggestion(val line: Int, val original: String, val replacement: String, val reason: String, val error: String)

/**
 * Asks a local Ollama model what a broken line was meant to be, and keeps only answers the compiler accepts.
 * With a [store], fixes it saved earlier for the same mistake are tried first, without the model.
 */
class Suggester(private val zig: ZigCompiler, private val ollama: Ollama, private val store: FixStore? = null) {

    fun suggest(source: String, check: CheckResult, error: ZigError): Suggestion? {
        val lines = source.split("\n")
        val original = lines.getOrNull(error.line - 1)?.takeIf { it.isNotBlank() } ?: return null
        val pattern = Pattern.of(error.message, original)
        fun attempt(code: String): Pair<String?, String?> { // replacement, or why it failed
            val replacement = original.takeWhile { it.isWhitespace() } + restoreEnding(code, original)
            if (code.isEmpty() || replacement.trim() == original.trim()) return null to "That does not change the line."
            val fixed = lines.toMutableList().also { it[error.line - 1] = replacement }.joinToString("\n")
            val after = zig.check(fixed)
            if (zig.isFixed(check, after, error.line, original)) {
                if (store?.isRejected(pattern.key, pattern.template(replacement)) == true) {
                    return null to "The programmer rejected that fix."
                }
                return replacement to null
            }
            return null to "That still fails: " + after.errors.take(3).joinToString("; ") { it.message }
        }

        store?.find(pattern.key)?.let { saved ->
            val replacement = pattern.render(saved.template)?.let { attempt(it).first }
            if (replacement != null) return Suggestion(error.line, original, replacement, pattern.render(saved.reason).orEmpty(), error.message)
        }

        val messages = mutableListOf(
            message("system", "You fix mistakes in Zig ${zig.version()} code. $SYSTEM$RULES"),
            message("user", problem(check.stage, error) + "\n\nCode (wrong line marked >>):\n" + excerpt(lines, error.line)),
        )
        repeat(ATTEMPTS) { round ->
            // Retries get some randomness, or the model tends to repeat itself.
            val answer = ask(messages, temperature = round * 0.4) ?: return null
            val code = answer["replacement"]?.asString?.trim()?.lineSequence()?.first()?.trim().orEmpty()
            val (replacement, problem) = attempt(code)
            if (replacement != null) {
                val reason = answer["reason"]?.asString.orEmpty()
                // Names in `code` within the reason are blanked too, so a saved reason fits the next line's names.
                val reasonTemplate = CODE_SPAN.replace(reason) { pattern.template(it.value) }
                store?.save(pattern.key, SavedFix(pattern.template(replacement), reasonTemplate))
                return Suggestion(error.line, original, replacement, reason, error.message)
            }
            messages += message("assistant", answer.toString())
            messages += message("user", "$problem\nTry a different fix.")
        }
        return null
    }

    private fun ask(messages: List<Map<String, String>>, temperature: Double): JsonObject? {
        val content = ollama.chat(messages, SCHEMA, temperature)
        return runCatching { JsonParser.parseString(content).asJsonObject }.getOrNull() // truncated answer
    }

    companion object {
        private const val ATTEMPTS = 3
        private val CODE_SPAN = Regex("`[^`\n]+`")
        private const val CONTEXT = 20
        private val RULES = Suggester::class.java.getResource("/zig-rules.md")!!.readText()
        private const val SYSTEM =
            "Infer what the programmer MEANT and return the corrected text for " +
                "ONLY the marked line (no line number, no marker). Keep names and intent. In 'reason', explain the " +
                "mistake in one short sentence. The rules below override what you remember.\n"
        private val SCHEMA = mapOf(
            "type" to "object",
            "properties" to mapOf("replacement" to mapOf("type" to "string"), "reason" to mapOf("type" to "string")),
            "required" to listOf("replacement", "reason"),
        )

        private fun message(role: String, content: String) = mapOf("role" to role, "content" to content)

        private fun problem(stage: Stage, error: ZigError) =
            if (stage == Stage.OUTDATED) {
                "This line compiles, but uses something the standard library marks as deprecated. " +
                    "Rewrite it the current way. The standard library's note:\n${error.message}"
            } else {
                "Compiler error:\n" + (listOf(error.message) + error.hints).joinToString("\n")
            }

        /** Models often drop the final ';' of a statement, which would make a good fix fail to compile. */
        /**
         * Models often drop a line's final ';' or ',' (a struct field, an argument) and its comment,
         * which makes a good fix fail to compile or lose the programmer's note.
         */
        fun restoreEnding(code: String, original: String): String {
            if (code.isEmpty()) return code
            val (oldCode, oldComment) = splitComment(original)
            val (newCode, newComment) = splitComment(code)
            var result = newCode.trimEnd()
            val end = oldCode.trimEnd().lastOrNull()
            if ((end == ';' || end == ',') && result.isNotEmpty() && result.last() !in ";,{([") result += end
            return when {
                newComment != null -> result + newCode.substring(newCode.trimEnd().length) + newComment
                oldComment != null -> result + oldCode.substring(oldCode.trimEnd().length) + oldComment
                else -> result
            }
        }

        /** Splits off a trailing `//` comment that isn't inside a string or character literal. */
        fun splitComment(line: String): Pair<String, String?> {
            var quote: Char? = null
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    quote != null && c == '\\' -> i++
                    quote != null && c == quote -> quote = null
                    quote == null && (c == '"' || c == '\'') -> quote = c
                    quote == null && line.startsWith("//", i) -> return line.substring(0, i) to line.substring(i)
                }
                i++
            }
            return line to null
        }

        /** Also the cache key: a suggestion stays valid while the code around it is unchanged. */
        fun excerpt(lines: List<String>, line: Int): String =
            (maxOf(1, line - CONTEXT)..minOf(lines.size, line + CONTEXT))
                .joinToString("\n") { (if (it == line) ">> " else "   ") + lines[it - 1] }
    }
}
