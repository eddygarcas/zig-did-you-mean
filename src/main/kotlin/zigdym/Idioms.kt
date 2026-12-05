package zigdym

/**
 * A line that compiles but has a current way of writing it; the first of [candidates] the compiler accepts
 * is offered. [key] is what a rejection is saved under ([Pattern.of]'s error).
 */
data class IdiomMatch(val line: Int, val original: String, val candidates: List<String>, val reason: String, val key: String = reason)

/**
 * Rewrites of single lines into the current way of writing them, each meaning exactly the same as the
 * original. Rules only look at text, so when they can't know a type (array or slice?) they offer
 * several candidates and the compiler decides; a rewrite is only shown if the file still compiles.
 */
object Idioms {
    private class Rule(val reason: String, val apply: (code: String) -> List<String>?)

    private val name = """[A-Za-z_]\w*"""
    private val operand = """[A-Za-z_][\w.\[\]]*"""

    private val rules = listOf(
        Rule("Fill memory with @memset instead of a loop.") { code ->
            val pointer = Regex("""^for \((&?$operand)\) \|\*($name)\| \{?\s*\2\.\* = (.+?);\s*}?$""").find(code)
            val index = Regex("""^for \(0\.\.($operand)\.len\) \|($name)\| \{?\s*\1\[\2] = (.+?);\s*}?$""").find(code)
            val m = pointer ?: index ?: return@Rule null
            val (target, variable, value) = m.destructured
            // One plain value (no calls, which could give a different value each time), not using the element or index.
            if (!Regex("""^-?[\w.]+$|^'(?:\\.|[^'\\])+'$""").matches(value)) return@Rule null
            if (Regex("""\b${Regex.escape(variable)}\b""").containsMatchIn(value)) return@Rule null
            // An array is looped over by address (`&buf`), a slice directly: the compiler accepts only the right one.
            listOf("@memset($target, $value);", "@memset(&$target, $value);")
        },
        Rule("Fill an array with one value using @splat.") { code ->
            val m = Regex("""^((?:pub )?(?:const|var) $name)(?:: \[(\d+)]($name))? = \[(\d+|_)]($name)\{\s*(.+?)\s*};$""").find(code)
                ?: return@Rule null
            val (decl, declaredLength, declaredType, length, type, items) = m.destructured
            val values = items.trimEnd(',').split(",").map { it.trim() }
            if (values.size < 3 || values.any { it != values[0] || it.isEmpty() }) return@Rule null
            if (length != "_" && length.toInt() != values.size) return@Rule null
            if (declaredType.isNotEmpty() && (declaredType != type || declaredLength.toInt() != values.size)) return@Rule null
            listOf("$decl: [${values.size}]$type = @splat(${values[0]});")
        },
        Rule("The declared type already says what @as would.") { code ->
            val m = Regex("""^((?:pub )?(?:const|var) $name: (\S+) = )@as\(\s*(\S+?)\s*,\s*(.+)\);$""").find(code) ?: return@Rule null
            val (start, declared, asType, value) = m.destructured
            if (declared != asType || !balanced(value)) return@Rule null
            listOf("$start$value;")
        },
        Rule("Give the type in the declaration instead of using @as.") { code ->
            val m = Regex("""^((?:pub )?(?:const|var) $name) = @as\(\s*(\S+?)\s*,\s*(.+)\);$""").find(code) ?: return@Rule null
            val (decl, type, value) = m.destructured
            if (!balanced(value)) return@Rule null
            listOf("$decl: $type = $value;")
        },
        Rule("The type is already known, so .{ } is enough.") { code ->
            val declared = Regex("""^((?:pub )?(?:const|var) $name: (\S+) = )(\S+)\{(.*)$""").find(code)
            if (declared != null) {
                val (start, type, literalType, rest) = declared.destructured
                if (type == literalType) return@Rule listOf("$start.{$rest")
            }
            // The compiler rejects this unless the return type is that type.
            val returned = Regex("""^return ([A-Z][\w.]*|[\w.]+\([^{}]*\))\{(.*)$""").find(code) ?: return@Rule null
            listOf("return .{${returned.groupValues[2]}")
        },
        Rule("The condition is already a bool.") { code ->
            val m = Regex("""\bif \((.+?)\) (true|false) else (true|false)\b""").find(code) ?: return@Rule null
            val (condition, then, otherwise) = m.destructured
            if (then == otherwise || !balanced(condition)) return@Rule null
            val simple = Regex("""^[\w.]+(\(.*\))?$""").matches(condition) && balanced(condition)
            val value = if (then == "true") condition else if (simple) "!$condition" else "!($condition)"
            listOf(code.replaceRange(m.range, value))
        },
        Rule("Use a decl literal: the declared type says where .${"$"}{name} comes from.") { code ->
            // Only well-known constructors, after something that looks like a type, so `const x = a.b;` is left alone.
            val m = Regex("""^((?:pub )?(?:const|var) $name) = ((?:[\w.]+\([^;]*\)|(?:[\w.]*\.)?[A-Z]\w*))\.(empty|init)(\(.*\))?;$""")
                .find(code) ?: return@Rule null
            val (decl, type, constructor, args) = m.destructured
            listOf("$decl: $type = .$constructor$args;")
        },
    )

    /** Rewrites for [lines] (a whole file); comments and indentation are kept. */
    fun find(lines: List<String>): List<IdiomMatch> = lines.mapIndexedNotNull { index, line ->
        val (code, comment) = Suggester.splitComment(line)
        val indent = code.takeWhile { it.isWhitespace() }
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return@mapIndexedNotNull null
        val gap = code.substring(code.trimEnd().length)
        for (rule in rules) {
            val rewrites = rule.apply(trimmed) ?: continue
            val reason = rule.reason.replace("\${name}", trimmed.substringAfterLast(".").substringBefore("(").trimEnd(';'))
            return@mapIndexedNotNull IdiomMatch(index + 1, line, rewrites.map { indent + it + (comment?.let { c -> gap + c } ?: "") }, reason)
        }
        null
    }

    private fun balanced(text: String): Boolean {
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quote != null && c == '\\' -> i++
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'') -> quote = c
                quote == null && c in "([{" -> depth++
                quote == null && c in ")]}" -> if (--depth < 0) return false
            }
            i++
        }
        return depth == 0 && quote == null
    }
}
