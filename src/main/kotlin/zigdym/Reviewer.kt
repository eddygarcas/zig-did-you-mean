package zigdym

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Asks the model to look over a function that compiles, for lines written an outdated or roundabout
 * way that no rule in [Idioms] or std's deprecation notes catches. Every rewrite it proposes must
 * keep the file compiling, on a line zig really checks, and use only names and values the line
 * already had; the rest is dropped. Accepted rewrites are saved, so the same line elsewhere is
 * rewritten without the model ([learned]).
 */
class Reviewer(
    private val zig: ZigCompiler,
    private val ollama: Ollama,
    private val store: FixStore? = null,
    private val onAnswer: (String) -> Unit = {}, // the model's raw answer, for scoring models
) {

    /** Checked rewrites inside [function] of [source], which compiles ([check]); lines in [skip] are left alone. */
    fun review(source: String, check: CheckResult, function: ZigFunction, skip: Set<Int> = emptySet()): List<Suggestion> {
        val lines = source.split("\n")
        val numbered = (function.start..function.end).joinToString("\n") { "$it: ${lines[it - 1]}" }
        val messages = mutableListOf(
            mapOf("role" to "system", "content" to "You review Zig ${zig.version()} code that compiles. $SYSTEM$RULES"),
            mapOf("role" to "user", "content" to "Function (line numbers on the left):\n$numbered"),
        )
        val accepted = mutableListOf<Suggestion>()
        repeat(ROUNDS) {
            val raw = ollama.chat(messages, SCHEMA, 0.0, MAX_TOKENS).also(onAnswer)
            val changes = runCatching { JsonParser.parseString(raw).asJsonObject["changes"].asJsonArray }
                .getOrNull() ?: return accepted // a truncated answer
            val failed = linkedMapOf<Int, String>() // why the compiler (or a check) rejected a change, by line
            for (change in changes.filterIsInstance<JsonObject>().take(MAX_CHANGES)) {
                val number = change["line"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
                val line = locate(lines, function, number, change.text("original")) ?: continue
                if (line in skip || accepted.any { it.line == line }) continue
                val original = lines[line - 1]
                val code = change.text("replacement").lineSequence().first().trim().removePrefix("$line:").trim()
                val reason = change.text("reason").trim()
                if (code.isEmpty() || reason.isEmpty()) continue
                val replacement = original.takeWhile { it.isWhitespace() } + Suggester.restoreEnding(code, original)
                doubt(original, replacement)?.let { why ->
                    failed.putIfAbsent(line, "Line $line, `${replacement.trim()}`: $why")
                    continue
                }
                val pattern = Pattern.of(Pattern.REVIEW, original)
                if (store?.isRejected(pattern.key, pattern.template(replacement)) == true) continue
                // Only a line zig analyses can show that a rewrite compiles.
                if (!zig.analyses(source, line)) continue
                val after = zig.check(lines.toMutableList().also { it[line - 1] = replacement }.joinToString("\n"))
                if (!zig.keepsWorking(check, after)) {
                    val errors = after.errors.filter { it !in check.errors }.take(2).joinToString("; ") { it.message }
                    failed.putIfAbsent(line, "Line $line, `${replacement.trim()}`: ${errors.ifEmpty { "it no longer compiles" }}")
                    continue
                }
                store?.save(pattern.key, SavedFix(pattern.template(replacement), CODE_SPAN.replace(reason) { pattern.template(it.value) }))
                accepted += Suggestion(line, original, replacement, reason, Pattern.REVIEW)
            }
            accepted.forEach { failed.remove(it.line) } // another change for that line worked
            if (failed.isEmpty()) return accepted
            messages += mapOf("role" to "assistant", "content" to raw)
            messages += mapOf("role" to "user", "content" to "The compiler rejected these changes:\n" + failed.values.joinToString("\n") +
                "\nGive a corrected change for those lines only if there is one that does exactly the same; otherwise an " +
                "empty list. In 'reason', compare with the original line, not with the rejected change.")
        }
        return accepted
    }

    companion object {
        private const val MAX_CHANGES = 3
        /** A second round gives the model the compiler's reasons, as for errors. */
        private const val ROUNDS = 2
        private const val MAX_TOKENS = 600
        private val CODE_SPAN = Regex("`[^`\n]+`")
        private val CAPTURES = Regex("""\|([^|]*)\|""")
        private val WHOLE_MEMCPY = Regex("""@memcpy\(\s*&?([\w.]+)\s*,\s*&?([\w.]+)\s*\)""")
        private val CRASHES = listOf("unreachable", "undefined", "@panic", "@trap")
        private val LOOP = Regex("""\bfor\s*\(([^)]*)\)""")
        private val RULES = Reviewer::class.java.getResource("/zig-rules.md")!!.readText()
        private const val SYSTEM =
            "Find lines that do by hand, or in an outdated way, what this Zig version has a shorter current form for. " +
                "Current forms include: the builtins @max, @min, @abs, @memcpy, @memset and @splat; `orelse` for " +
                "optionals and `catch` for error unions; decl literals such as .empty and .init; result types instead " +
                "of @as; std functions that replaced older ones. Each change replaces ONE line with ONE shorter or " +
                "simpler line that does exactly the same: same names, same values, same result type, same behaviour. " +
                "Never change only spacing, names or comments, never only make something explicit, never add error " +
                "handling. If no line needs changing, return an empty list. In 'original' copy the line as it is, " +
                "without its number; in 'reason' say in one short sentence why the new way is better. " +
                "The rules below override what you remember.\n"
        private val SCHEMA = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "changes" to mapOf(
                    "type" to "array",
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "line" to mapOf("type" to "integer"),
                            "original" to mapOf("type" to "string"),
                            "replacement" to mapOf("type" to "string"),
                            "reason" to mapOf("type" to "string"),
                        ),
                        "required" to listOf("line", "original", "replacement", "reason"),
                    ),
                ),
            ),
            "required" to listOf("changes"),
        )

        private fun JsonObject.text(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

        /** Rewrites the model taught for lines like these before, to be checked like those from [Idioms]. */
        fun learned(lines: List<String>, store: FixStore): List<IdiomMatch> = lines.mapIndexedNotNull { index, line ->
            val (code, comment) = Suggester.splitComment(line)
            if (code.isBlank()) return@mapIndexedNotNull null
            val pattern = Pattern.of(Pattern.REVIEW, line)
            val saved = store.find(pattern.key) ?: return@mapIndexedNotNull null
            val rewrite = pattern.render(saved.template) ?: return@mapIndexedNotNull null
            val gap = code.substring(code.trimEnd().length)
            val candidate = code.takeWhile { it.isWhitespace() } + rewrite + (comment?.let { gap + it } ?: "")
            IdiomMatch(index + 1, line, listOf(candidate), pattern.render(saved.reason).orEmpty(), Pattern.REVIEW)
        }

        /** The model's line number if [original] is on it, else the one line of [function] that reads [original]. */
        fun locate(lines: List<String>, function: ZigFunction, number: Int, original: String): Int? {
            fun normal(text: String) = Suggester.splitComment(text).first.replace(Regex("""\s+"""), "")
            val wanted = normal(original.replace(Regex("""^\s*\d+:\s?"""), ""))
            if (wanted.isEmpty()) return null
            if (number in function.start..function.end && normal(lines[number - 1]) == wanted) return number
            return (function.start..function.end).filter { normal(lines[it - 1]) == wanted }.singleOrNull()
        }

        fun plausible(original: String, replacement: String) = doubt(original, replacement) == null

        /**
         * Why [replacement] may not do the same as [original], which the compiler can't tell; null if no reason
         * is known. It must change the code, and use no value (number, string, character) and no local name
         * the line didn't have, apart from new loop captures (`std`, types and members are fine). Known traps
         * that compile are caught too.
         */
        fun doubt(original: String, replacement: String): String? {
            val before = Suggester.splitComment(original).first
            val after = Suggester.splitComment(replacement).first
            if (after.isBlank() || before.filterNot { it.isWhitespace() } == after.filterNot { it.isWhitespace() }) {
                return "it doesn't change the code."
            }
            val old = Pattern.tokens(before).toSet()
            val captures = CAPTURES.findAll(after).flatMap { Pattern.tokens(it.groupValues[1]) }.toSet()
            var previous = ""
            var beforePrevious = ""
            for (token in Pattern.tokens(after).filter { it.isNotBlank() }) {
                val member = previous == "." && beforePrevious != "." // not the end of a range, `0..n`
                beforePrevious = previous
                previous = token
                val literal = token[0] == '"' || token[0] == '\'' || token[0].isDigit()
                if (literal && token !in old) return "it uses the value $token, which the line doesn't have."
                if (Pattern.isName(token) && !member && !Pattern.isKnown(token) && token !in old && token !in captures) {
                    return "it uses the name $token, which the line doesn't have."
                }
            }
            val oldTokens = Pattern.tokens(before).filter { it.isNotBlank() }
            val newTokens = Pattern.tokens(after).filter { it.isNotBlank() }
            if (oldTokens.sorted() == newTokens.sorted()) return "it only reorders the line."
            // Errors must still be returned, not turned into crashes or ignored.
            if (newTokens.count { it == "try" } < oldTokens.count { it == "try" }) return "it no longer returns the error with try."
            CRASHES.firstOrNull { it in newTokens && it !in oldTokens }?.let { return "it adds $it, which the line didn't have." }
                        // @memcpy panics unless both have the same length; only a loop over both together ensured that.
            WHOLE_MEMCPY.find(after)?.takeIf { "@memcpy" !in before }?.let { copy ->
                val looped = LOOP.find(before)?.groupValues?.get(1)?.split(",")?.map { it.trim().removePrefix("&") }.orEmpty()
                if (copy.groupValues[1] !in looped || copy.groupValues[2] !in looped) {
                    return "@memcpy needs both of the same length, which the line doesn't ensure; copy into a slice " +
                        "of the right length, such as dst[0..src.len]."
                }
            }
            return null
        }
    }
}
