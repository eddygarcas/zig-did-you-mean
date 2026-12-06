package zigdym

/**
 * "Did you mean" for an old name at the cursor, found while typing, before anything compiles: from the
 * renames [Migrations] knows, and from what the user's own std marks as deprecated in favor of something
 * else. Only names the user's std really has are suggested.
 */
object TypingHints {
    /** Replace columns [start] until [end] of the line, which hold [old], with [new]. */
    data class Hint(val start: Int, val end: Int, val old: String, val new: String, val note: String? = null)

    /**
     * The hint for [before], the line up to the cursor, in the file [source]; null if there is none or
     * the cursor is in a comment or a string.
     */
    fun find(before: String, source: String, std: StdApi?): Hint? {
        val (code, comment) = Suggester.splitComment(before)
        if (comment != null || inString(code)) return null
        return renamed(code, std) ?: deprecated(code, source, std)
    }

    private fun renamed(code: String, std: StdApi?): Hint? {
        for (r in Migrations.TYPING) {
            // Right at the cursor, or followed by the one character that ended the name.
            val end = when {
                code.endsWith(r.old) -> code.length
                r.old.last().isIdent() && code.isNotEmpty() && !code.last().isIdent() && code.dropLast(1).endsWith(r.old) -> code.length - 1
                else -> continue
            }
            val start = end - r.old.length
            if (!r.old.startsWith(".") && start > 0 && (code[start - 1].isIdent() || code[start - 1] == '.' || code[start - 1] == '@')) continue
            val new = current(r, std) ?: continue
            return Hint(start, end, r.old, new, r.note)
        }
        return null
    }

    /** [r]'s new name, or what std deprecated it for since; null if std doesn't have it or still has the old one. */
    private fun current(r: Migrations.Rename, std: StdApi?): String? {
        val oldPath = stdPath(r.old)
        val newPath = stdPath(r.new)
        if (oldPath != null && std != null && std.has(oldPath) && std.deprecation(oldPath) == null) return null
        if (newPath == null) return r.new
        if (std == null || !std.has(newPath)) return null
        val newer = std.replacement(newPath) ?: return r.new
        return r.new.replaceFirst("std.$newPath", newer)
    }

    /** `std.mem.indexOf` (or `mem.indexOf` after `const mem = std.mem;`) that std deprecates in favor of another name. */
    private fun deprecated(code: String, source: String, std: StdApi?): Hint? {
        std ?: return null
        val m = CHAIN.find(code) ?: return null
        val chain = m.groupValues[1]
        val first = chain.substringBefore('.')
        val path = when {
            first == "std" -> chain.removePrefix("std.")
            Regex("""\bconst\s+$first\s*=\s*std\.$first\s*;""").containsMatchIn(source) -> chain
            else -> return null
        }
        val newer = std.replacement(path) ?: return null
        val new = if (first == "std") newer else newer.removePrefix("std.").let { if (it.startsWith("$first.")) it else newer }
        if (new == chain) return null
        val start = m.groups[1]!!.range.first
        return Hint(start, start + chain.length, chain, new, null)
    }

    /** `std.mem.trimStart(` -> `mem.trimStart`; null for builtins and other code. */
    private fun stdPath(name: String): String? {
        if (!name.startsWith("std.")) return null
        return name.removePrefix("std.").substringBefore('(').trimEnd('.').takeIf { NAME.matches(it) }
    }

    private fun inString(code: String): Boolean {
        var quote: Char? = null
        var i = 0
        while (i < code.length) {
            val c = code[i]
            when {
                quote != null && c == '\\' -> i++
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'') -> quote = c
            }
            i++
        }
        // A `\\` multiline string line is a string to its end.
        return quote != null || code.trimStart().startsWith("\\\\")
    }

    private fun Char.isIdent() = isLetterOrDigit() || this == '_'

    private val NAME = Regex("""\w+(?:\.\w+)*""")
    /** A dotted name ending at the cursor, or just before the one character that ended it. */
    private val CHAIN = Regex("""(?<![\w.@])([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)+)[(.;,) ]?$""")
}
