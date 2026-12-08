package zigdym

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Something to show on one line: a compile error with a suggestion, or code that works but isn't the
 * current way ([weak]), with or without a suggestion so far. [note] is shown under the suggestion.
 * In learning mode, also a compile error without one: [error] is the compiler's message, [concept] the
 * Zig idea behind it, if one fits, and [docs] where the Zig language reference is.
 */
data class Finding(
    val line: Int,
    val text: String,
    val note: String?,
    val weak: Boolean,
    val suggestion: Suggestion?,
    val error: String? = null,
    val concept: Concept? = null,
    val docs: String? = null,
    /** The model picked [concept], as no pattern did: the learner is told, as it may not fit. */
    val pickedByModel: Boolean = false,
)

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
    private val skills: List<Skill> = Skills.builtIn, // the project's own first
) {

    fun suggest(source: String, check: CheckResult, error: ZigError): Suggestion? {
        val lines = source.split("\n")
        val original = lines.getOrNull(error.line - 1)?.takeIf { it.isNotBlank() } ?: return null
        val pattern = Pattern.of(error.message, original)
        var unchecked = false // zig doesn't analyse this line (generic, or nothing uses it): no fix can be checked
        fun attempt(code: String): Pair<String?, String?> { // replacement, or why it failed
            val replacement = original.takeWhile { it.isWhitespace() } + restoreEnding(code, original)
            if (code.isEmpty() || replacement.trim() == original.trim()) return null to "That does not change the line."
            // Callers elsewhere, which aren't checked here, rely on a function's parameters.
            if (FN_HEADER.containsMatchIn(original) && parameterNames(original) != parameterNames(replacement)) {
                return null to "Keep the function's parameters as they are: other code calls it with them."
            }
            if (!keepsText(original, replacement)) return null to KEEP_TEXT
            val fixed = lines.toMutableList().also { it[error.line - 1] = replacement }.joinToString("\n")
            val after = zig.check(fixed)
            if (zig.isFixed(check, after, error.line, original, fixed)) {
                // Errors zig finds before analysis (syntax, unknown names) say nothing about the rest.
                // The probe is a statement, so only lines in a function body can be checked this way; the
                // risk is there anyway: methods and generic functions that nothing in the file calls.
                val inBody = Functions.find(fixed.split("\n")).any { error.line > it.start && error.line < it.end }
                if (check.stage < Stage.TYPES && inBody && !zig.mayAnalyse(fixed, error.line, after)) {
                    unchecked = true
                    return null to "Zig doesn't analyse this code, so the fix can't be checked."
                }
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

        // An unused parameter usually means the code that should use it is still written the old way:
        // look past the error to what it hides, and fix the function for that.
        if (error.message == "unused function parameter") {
            val hidden = hiddenBehindUnused(lines, error.line) ?: return null
            return suggestFunction(source, check, hidden, "the parameter stays unused", anchor = error.line)
        }

        // Mechanical updates of older code first: the model tends to repeat the old API it remembers.
        for (candidate in Migrations.forError(original, error.message) + Migrations.line(original)) {
            val replacement = attempt(candidate.trimStart()).first
            if (unchecked) return null
            replacement ?: continue
            return Suggestion(error.line, original, replacement, MIGRATED, error.message)
        }
        unmanaged(lines, check, error)?.let { return it }
        formatMethod(lines, check, error)?.let { return it }

        val messages = mutableListOf(
            message("system", "You fix mistakes in Zig ${zig.version()} code. $SYSTEM$RULES"),
            message("user", problem(check.stage, error) + api(error, excerpt(lines, error.line)) + notes(error, excerpt(lines, error.line)) +
                "\n\nCode (wrong line marked >>):\n" + excerpt(lines, error.line)),
        )
        var lastProblem = ""
        repeat(ATTEMPTS) { round ->
            // Retries get some randomness, or the model tends to repeat itself.
            val answer = ask(messages, temperature = round * 0.4) ?: return null
            val code = answer["replacement"]?.asString?.trim()?.lineSequence()?.first()?.trim().orEmpty()
            var (replacement, problem) = attempt(code)
            if (unchecked) return null
            // The model often writes an older form (@intCast(u8, x)): the rules may update its answer.
            if (replacement == null) for (updated in Migrations.line(code)) {
                replacement = attempt(updated.trimStart()).first ?: continue
                break
            }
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
    private fun suggestFunction(source: String, check: CheckResult, error: ZigError, lineProblem: String, anchor: Int = error.line): Suggestion? {
        val lines = source.split("\n")
        val function = Functions.find(lines).firstOrNull { error.line in it.start..it.end }
            ?.takeIf { it.end - it.start < MAX_FUNCTION_LINES && it.start < error.line } ?: return null
        val original = function.text
        val indent = lines[function.start - 1].takeWhile { it.isWhitespace() }
        val marked = (function.start..function.end).joinToString("\n") { (if (it == error.line) ">> " else "   ") + lines[it - 1] }
        // The std types the function receives (`io: std.Io`) may offer what the old code called elsewhere.
        val paramTypes = parameters(lines[function.start - 1]).orEmpty().let { PARAM_STD_TYPE.findAll(it).map { m -> m.groupValues[1] }.toList() }
        val facts = runCatching { zig.stdApi?.facts(error.message, marked, error.hints, paramTypes) }.getOrNull()
        // The value the broken line makes is usually used the old way further down too.
        val declared = DECLARED.find(lines[error.line - 1])?.groupValues?.get(1)
        val users = declared?.let { name ->
            ((error.line + 1)..function.end).filter { Regex("""\b${Regex.escape(name)}\b""").containsMatchIn(lines[it - 1]) }
                .joinToString("\n") { "   " + lines[it - 1].trim() }
        }.orEmpty()
        val messages = mutableListOf(
            message("system", "You fix mistakes in Zig ${zig.version()} code. $FUNCTION_SYSTEM$RULES"),
            message("user", problem(check.stage, error) +
                (facts?.let { "\n\nFrom this Zig's standard library (use these, not what you remember):\n$it" } ?: "") +
                notes(error, marked) +
                "\n\nFixing only the marked line leaves: $lineProblem" +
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
                !keepsText(original, replacement) -> KEEP_TEXT
                store?.isRejected(pattern.key, pattern.template(replacement)) == true -> "The programmer rejected that fix."
                else -> {
                    val fixed = (lines.subList(0, function.start - 1) + newLines + lines.subList(function.end, lines.size)).joinToString("\n")
                    val after = zig.check(fixed)
                    if (zig.isFunctionFixed(check, after, function.start, function.end, function.start + newLines.size - 1)) {
                        // A function nothing uses, or a generic one, isn't analysed: the rewrite isn't checked.
                        if (check.stage < Stage.TYPES && newLines.size > 2 && !zig.mayAnalyse(fixed, function.start + 1, after)) return null
                        val reason = answer["reason"]?.asString.orEmpty()
                        return Suggestion(function.start, original, replacement, reason, check.errors.firstOrNull { it.line == anchor }?.message ?: error.message, anchor - function.start)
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

    /**
     * `var v = std.ArrayList(T).init(a);` where the type no longer keeps an allocator: the function with
     * `v` made `.empty` and the allocator passed to each call whose std signature takes one.
     */
    private fun unmanaged(lines: List<String>, check: CheckResult, error: ZigError): Suggestion? {
        // std.AutoArrayHashMap is gone: under its new name the type is the unmanaged one, rewritten as below.
        MANAGED_GONE.find(error.message)?.let { m ->
            val renamed = lines.toMutableList()
            renamed[error.line - 1] = renamed[error.line - 1].replace("std.${m.groupValues[1]}ArrayHashMap(", "std.array_hash_map.${m.groupValues[1]}(")
            return unmanaged(renamed, check, error, "array_hash_map.Custom", original = lines) // Auto and String return a Custom
        }
        if (!error.message.endsWith("has no member named 'init'")) return null
        val type = Regex("""'([\w.]+?)(?:\(.*?\))?'""").find(error.message)?.groupValues?.get(1) ?: return null
        return unmanaged(lines, check, error, type, original = lines)
    }

    /** [lines] with [type]'s variable on [error]'s line made unmanaged; [original] is the text before any renaming. */
    private fun unmanaged(lines: List<String>, check: CheckResult, error: ZigError, type: String, original: List<String>): Suggestion? {
        val members = runCatching { zig.stdApi?.members(type) }.getOrNull() ?: return null
        val function = Functions.find(lines).firstOrNull { error.line in it.start..it.end && it.start < error.line } ?: return null
        val replacement = Migrations.unmanaged(lines, function, error.line, members) ?: return null
        val newLines = replacement.split("\n")
        val fixed = (lines.subList(0, function.start - 1) + newLines + lines.subList(function.end, lines.size)).joinToString("\n")
        if (!zig.isFunctionFixed(check, zig.check(fixed), function.start, function.end, function.start + newLines.size - 1)) return null
        val text = original.subList(function.start - 1, function.end).joinToString("\n")
        val pattern = Pattern.of(error.message, text)
        if (store?.isRejected(pattern.key, pattern.template(replacement)) == true) return null
        return Suggestion(function.start, text, replacement, UNMANAGED, error.message, error.line - function.start)
    }

    /** A format method with the signature from before 0.15, which any error inside it may come from. */
    private fun formatMethod(lines: List<String>, check: CheckResult, error: ZigError): Suggestion? {
        val function = Functions.find(lines).firstOrNull { error.line in it.start..it.end } ?: return null
        val replacement = Migrations.formatMethod(function) ?: return null
        val newLines = replacement.split("\n")
        val fixed = (lines.subList(0, function.start - 1) + newLines + lines.subList(function.end, lines.size)).joinToString("\n")
        if (!zig.isFunctionFixed(check, zig.check(fixed), function.start, function.end, function.start + newLines.size - 1)) return null
        val pattern = Pattern.of(error.message, function.text)
        if (store?.isRejected(pattern.key, pattern.template(replacement)) == true) return null
        return Suggestion(function.start, function.text, replacement, FORMAT_METHOD, error.message, error.line - function.start)
    }

    /**
     * The error an unused parameter on [line] (a function's first line) hides: with the parameter
     * discarded, zig gets on to checking the body. Null if nothing else is wrong there.
     */
    private fun hiddenBehindUnused(lines: List<String>, line: Int): ZigError? {
        val header = lines[line - 1]
        if (!header.trimEnd().endsWith("{")) return null
        val open = header.indexOf('(').takeIf { it >= 0 } ?: return null
        val close = Migrations.matching(header, open) ?: return null
        val names = Migrations.splitArgs(header.substring(open + 1, close)).mapNotNull { Regex("""^(?:comptime\s+|noalias\s+)?(\w+)\s*:""").find(it)?.groupValues?.get(1) }
        val indent = lines.getOrNull(line)?.takeWhile { it.isWhitespace() }?.ifEmpty { null } ?: "    "
        for (name in names) {
            val probe = (lines.subList(0, line) + "${indent}_ = $name;" + lines.subList(line, lines.size)).joinToString("\n")
            val result = zig.check(probe)
            // That was the unused one if its error went away without a "pointless discard" in its place.
            if (result.errors.any { it.line == line || it.line == line + 1 }) continue
            val hidden = result.errors.firstOrNull { it.line > line + 1 } ?: return null
            return hidden.copy(line = hidden.line - 1)
        }
        return null
    }

    /** The skills for [error] in [code]: guides for this kind of mistake, chosen by what the error and code say. */
    private fun notes(error: ZigError, code: String) =
        Skills.prompt(Skills.select(skills, (listOf(error.message) + error.hints + code).joinToString("\n")))

    /** The real signatures of what [error] names, from the user's Zig: models remember older APIs. */
    private fun api(error: ZigError, code: String): String {
        val facts = runCatching { zig.stdApi?.facts(error.message, code, error.hints) }.getOrNull() ?: return ""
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
        private const val MIGRATED = "This was written for an older Zig; this is the current form."
        private const val UNMANAGED = "This type no longer keeps its allocator: it starts as .empty, and each call " +
            "that allocates takes the allocator."
        private val MANAGED_GONE = Regex("""^root source file struct 'std' has no member named '(Auto|String)ArrayHashMap'$""")
        private const val FORMAT_METHOD = "Since Zig 0.15 a format method takes only the value and a *std.Io.Writer; " +
            "print it with {f}."
        private val PARAM_STD_TYPE = Regex(""":\s*(?:\*|\?|const\s+)*std\.([\w.]+)""")
        private val FN_HEADER = Regex("""^\s*(?:pub\s+)?(?:(?:export|extern|inline|noinline)\s+)*fn\s+\w+\s*\(""")

        /** The parameter list of a function's first line, without spacing. */
        private fun parameters(line: String): String? {
            val open = line.indexOf('(').takeIf { it >= 0 } ?: return null
            val close = Migrations.matching(line, open) ?: return line.substring(open).filterNot(Char::isWhitespace)
            return line.substring(open, close + 1).filterNot(Char::isWhitespace)
        }

        private const val KEEP_TEXT = "Keep the text inside the strings as it is; only the {} placeholders may change."
        private val STRING = Regex(""""(?:[^"\\]|\\.)*"""")
        private val CHAR = Regex("""'([^'\\]|\\.)'""")
        /** `{d}`, a line end, or a C printf specifier (`%d`, `%5.2f`), which becomes a `{}` placeholder. */
        private val PLACEHOLDER = Regex("""\{[^{}]*}|\\n|%[-+ #0]*\d*(?:\.\d+)?[diouxXeEfgGcsp]""")

        /**
         * Whether [replacement] keeps the text of [original]'s strings: the compiler can't tell `"hi {s}"`
         * from `"hi {s}??"`. Format placeholders and line ends may change (`{}` to `{s}`, print adding `\n`).
         */
        fun keepsText(original: String, replacement: String): Boolean {
            // A one-character string may become that character: "0" ** 100 is @splat('0').
            val kept = STRING.findAll(replacement).map { PLACEHOLDER.replace(it.value, "") }.toList() +
                CHAR.findAll(replacement).map { "\"" + it.groupValues[1] + "\"" }
            return STRING.findAll(original).all { PLACEHOLDER.replace(it.value, "") in kept }
        }

        /** The parameters' names, in order: callers rely on them, while a type may be what is wrong (`name: string`). */
        private fun parameterNames(line: String): List<String>? {
            val list = parameters(line)?.removePrefix("(")?.removeSuffix(")") ?: return null
            return Migrations.splitArgs(list).map { it.substringBefore(':').removePrefix("comptime").removePrefix("noalias") }
        }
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
