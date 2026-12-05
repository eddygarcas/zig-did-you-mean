package zigdym

/** A function or test block: lines [start]..[end], 1-based and inclusive. */
data class ZigFunction(val start: Int, val end: Int, val text: String)

/** Finds functions by their text alone, so it works on any file, even with mistakes elsewhere. */
object Functions {
    private val HEADER = Regex("""^\s*(?:pub\s+)?(?:(?:export|extern|inline|noinline)\s+)*fn\s+@?[A-Za-z_"]|^\s*test\b""")

    fun find(lines: List<String>): List<ZigFunction> {
        val found = mutableListOf<ZigFunction>()
        var i = 0
        while (i < lines.size) {
            val end = if (HEADER.containsMatchIn(lines[i])) bodyEnd(lines, i) else null
            if (end == null) { i++; continue }
            found += ZigFunction(i + 1, end + 1, lines.subList(i, end + 1).joinToString("\n"))
            i = end + 1 // functions inside a function belong to it
        }
        return found
    }

    /** The line (0-based) where the body opened on line [from] closes; null for a declaration without a body. */
    fun bodyEnd(lines: List<String>, from: Int): Int? {
        var depth = 0
        var opened = false
        for (index in from until lines.size) {
            val line = lines[index]
            if (line.trimStart().startsWith("\\\\")) continue // a line of a multiline string
            var quote: Char? = null
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    quote != null && c == '\\' -> i++
                    quote != null && c == quote -> quote = null
                    quote != null -> {}
                    c == '"' || c == '\'' -> quote = c
                    line.startsWith("//", i) -> break
                    c == ';' && !opened && depth == 0 -> return null
                    c == '{' -> { depth++; opened = true }
                    // A brace closing before another opens was a return type, such as `error{A}!void {`.
                    c == '}' -> if (--depth == 0 && opened && '{' !in line.substring(i + 1).substringBefore("//")) return index
                }
                i++
            }
        }
        return null
    }
}
