package zigdym

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Something to show on one line: a compile error with a suggestion, or code that works but isn't the
 * current way ([weak]), with or without a suggestion so far. [note] is shown under the suggestion.
 */
data class Finding(val line: Int, val text: String, val note: String?, val weak: Boolean, val suggestion: Suggestion?)

/**
 * [error] is the compiler's message for the line, which together with [original] identifies the saved fix.
 * Usually one line is replaced; a whole function when [original] has several lines, starting at [line],
 * with the error [offset] lines further down.
 */
data class Suggestion(
    val line: Int,
    val original: String,
    val replacement: String,
    val reason: String,
    val error: String,
    val offset: Int = 0,
) {
    val isFunction get() = '\n' in original

    /** Lines of [replacement] that [original] didn't have. */
    val changedLines get() = replacement.split("\n").toMutableList().also { new -> original.split("\n").forEach { new.remove(it) } }.size
}

/**
 * Asks a local Ollama model what a broken line was meant to be, and keeps only answers the compiler accepts.
 * With a [store], fixes it saved earlier for the same mistake are tried first, without the model.
 */
class Suggester(
    private val zig: ZigCompiler,
    private val ollama: Ollama,
    private val store: FixStore? = null,
    private val onAnswer: (String) -> Unit = {}, // the model's raw answers, for scoring models
) {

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
            message("user", problem(check.stage, error) + api(error, excerpt(lines, error.line)) +
                "\n\nCode (wrong line marked >>):\n" + excerpt(lines, error.line)),
        )
        var lastProblem = ""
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
            lastProblem = problem.orEmpty()
        }
        // No change to that line alone works: older code often needs the lines using it changed too.
        return suggestFunction(source, check, error, lastProblem)
    }

    /**
     * Rewrites the whole function around [error]'s line, keeping its first line (the signature, which
     * other files may rely on). Shown only if the compiler accepts it and nothing else in the file breaks.
     */
    private fun suggestFunction(source: String, check: CheckResult, error: ZigError, lineProblem: String): Suggestion? {
        val lines = source.split("\n")
        val function = Functions.find(lines).firstOrNull { error.line in it.start..it.end }
            ?.takeIf { it.end - it.start < MAX_FUNCTION_LINES && it.start < error.line } ?: return null
        val original = function.text
        val indent = lines[function.start - 1].takeWhile { it.isWhitespace() }
        val marked = (function.start..function.end).joinToString("\n") { (if (it == error.line) ">> " else "   ") + lines[it - 1] }
        val facts = runCatching { zig.stdApi?.facts(error.message, marked) }.getOrNull()
        // The value the broken line makes is usually used the old way further down too.
        val declared = DECLARED.find(lines[error.line - 1])?.groupValues?.get(1)
        val users = declared?.let { name ->
            ((error.line + 1)..function.end).filter { Regex("""\b${Regex.escape(name)}\b""").containsMatchIn(lines[it - 1]) }
                .joinToString("\n") { "   " + lines[it - 1].trim() }
        }.orEmpty()
        val messages = mutableListOf(
            message("system", "You fix mistakes in Zig ${zig.version()} code. $FUNCTION_SYSTEM$RULES"),
            message("user", problem(check.stage, error) + api(error, marked) + "\n\nFixing only the marked line leaves: $lineProblem" +
                (if (users.isNotEmpty()) "\n\nThese lines use `$declared` too; check each against the signatures above:\n$users" else "") +
                "\n\nFunction (wrong line marked >>):\n$marked"),
        )
        val pattern = Pattern.of(error.message, original)
        repeat(FUNCTION_ATTEMPTS) { round ->
            val answer = ask(messages, temperature = round * 0.4, maxTokens = 300 + 40 * (function.end - function.start)) ?: return null
            val code = answer["function"]?.asString.orEmpty()
            // Models often lose the indentation: zig fmt restores it, when the function parses on its own.
            val replacement = reindent(zig.format(code) ?: code, indent)
            val newLines = replacement.split("\n")
            val problem = when {
                replacement.isBlank() || replacement == original -> "That does not change the function."
                newLines.first().trim() != lines[function.start - 1].trim() -> "Keep the first line exactly as it is."
                store?.isRejected(pattern.key, pattern.template(replacement)) == true -> "The programmer rejected that fix."
                else -> {
                    val fixed = (lines.subList(0, function.start - 1) + newLines + lines.subList(function.end, lines.size)).joinToString("\n")
                    val after = zig.check(fixed)
                    if (zig.isFunctionFixed(check, after, function.start, function.end, function.start + newLines.size - 1)) {
                        val reason = answer["reason"]?.asString.orEmpty()
                        return Suggestion(function.start, original, replacement, reason, error.message, error.line - function.start)
                    }
                    // Each failing line with the real signature of what it calls, if known.
                    val newLines = fixed.split("\n")
                    "That still fails:\n" + after.errors.take(4).joinToString("\n") { e ->
                        val text = newLines.getOrNull(e.line - 1)?.trim().orEmpty()
                        val signatures = CALLED.findAll(text).mapNotNull { call ->
                            facts?.lines()?.map { it.trim() }?.firstOrNull { it.startsWith("pub fn ${call.groupValues[1]}(") }
                        }.joinToString("; ")
                        "`$text`: ${e.message}" + if (signatures.isNotEmpty()) " ($signatures)" else ""
                    }
                }
            }
            messages += message("assistant", answer.toString())
            messages += message("user", "$problem\nTry again.")
        }
        return null
    }

    /** The real signatures of what [error] names, from the user's Zig: models remember older APIs. */
    private fun api(error: ZigError, code: String): String {
        val facts = runCatching { zig.stdApi?.facts(error.message, code) }.getOrNull() ?: return ""
        return "\n\nFrom this Zig's standard library (use these, not what you remember):\n$facts"
    }

    private fun ask(messages: List<Map<String, String>>, temperature: Double, maxTokens: Int? = null): JsonObject? {
        val content = if (maxTokens == null) ollama.chat(messages, SCHEMA, temperature)
        else ollama.chat(messages, FUNCTION_SCHEMA, temperature, minOf(maxTokens, 2000))
        onAnswer(content)
        return runCatching { JsonParser.parseString(content).asJsonObject }.getOrNull() // truncated answer
    }

    companion object {
        private const val ATTEMPTS = 3
        private const val FUNCTION_ATTEMPTS = 3
        private val DECLARED = Regex("""^\s*(?:var|const)\s+(\w+)""")
        private val CALLED = Regex("""\.(\w+)\(""")
        private const val MAX_FUNCTION_LINES = 60
        private const val FUNCTION_SYSTEM =
            "The marked line fails to compile, and no change to that line alone fixes it: usually the function " +
                "uses an API the way an older Zig did, and the lines using it must change with it. Return the whole " +
                "function, from its first line to its closing brace, rewritten so it compiles: change the marked line, " +
                "and every other line that uses what it declares the old way, following the real signatures given. " +
                "Keep the first line " +
                "(the signature) exactly as it is, keep names and intent, and change only what must change. " +
                "In 'reason', explain the mistake in one short sentence. The rules below override what you remember.\n"
        private val FUNCTION_SCHEMA = mapOf(
            "type" to "object",
            "properties" to mapOf("function" to mapOf("type" to "string"), "reason" to mapOf("type" to "string")),
            "required" to listOf("function", "reason"),
        )

        /** The model's function with its own common indentation replaced by [indent], the original's. */
        fun reindent(code: String, indent: String): String {
            val lines = code.trimEnd().lines().dropWhile { it.isBlank() }
            val common = lines.filter { it.isNotBlank() }.minOfOrNull { it.takeWhile(Char::isWhitespace).length } ?: 0
            return lines.joinToString("\n") { if (it.isBlank()) "" else indent + it.substring(common) }
        }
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
