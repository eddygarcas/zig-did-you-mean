package zigdym

import java.io.File

/**
 * What the standard library really offers, read from the source of the user's own Zig, for the
 * types an error or a deprecation note names. Models remember older APIs (`ArrayList(T).init(gpa)`);
 * the members' actual signatures let them write the current one.
 */
class StdApi(private val std: File) {

    /** Lines describing the std types [message] names, members used in [code] first; null if none is found. */
    fun facts(message: String, code: String): String? {
        val used = USED.findAll(code).map { it.groupValues[1] }.toSet()
        val missing = NO_MEMBER.find(message)?.groupValues?.get(1)
        val types = (TYPE.findAll(message).map { it.groupValues[1] } + NAME.findAll(message).map { it.groupValues[1] })
            .map { it.removePrefix("std.") }.distinct().toList()
        val described = types.mapNotNull { type ->
            val members = members(type) ?: return@mapNotNull null
            val ranked = members.sortedBy { (name, _) ->
                when {
                    missing != null && (name.startsWith(missing) || missing.startsWith(name)) -> 0
                    name in used -> 1
                    name == "empty" || name.startsWith("init") || name == "deinit" -> 2
                    else -> 3
                }
            }.take(MAX_MEMBERS)
            "$type has:\n" + ranked.joinToString("\n") { "  " + it.second }
        }
        return described.joinToString("\n").ifEmpty { null }
    }

    /** The public members of the std type or function result named like `array_list.Aligned` or `heap.SafeAllocator`. */
    private fun members(type: String): List<Pair<String, String>>? {
        val parts = type.split(".").filter { it.isNotEmpty() }
        // The longest start of the name that is a file; the rest are declarations inside it.
        for (split in parts.size downTo 1) {
            val file = File(std, parts.take(split).joinToString("/") + ".zig").takeIf { it.isFile } ?: continue
            return inFile(file, parts.drop(split))
        }
        // A name like `SafeAllocator`: declared in one of std's top-level files (heap.zig, here).
        val files = listOf(File(std, "std.zig")) + std.listFiles { f -> f.extension == "zig" }.orEmpty().sortedBy { it.name }
        return files.firstNotNullOfOrNull { inFile(it, parts) }
    }

    private fun inFile(file: File, path: List<String>, depth: Int = 0): List<Pair<String, String>>? {
        val lines = file.readLines()
        if (path.isEmpty()) return declarations(lines, 0, lines.size - 1, "")
        val name = path.first()
        val header = lines.indexOfFirst { Regex("""^\s*pub\s+(?:inline\s+)?(?:fn|const|var)\s+${Regex.escape(name)}\b""").containsMatchIn(it) }
        if (header < 0) return null
        // `pub const X = @import("x.zig");` (or `.X` of it): follow it into that file.
        IMPORT.find(lines[header])?.let { import ->
            if (depth > 3) return null
            val target = File(file.parentFile, import.groupValues[1]).takeIf { it.isFile } ?: return null
            val rest = import.groupValues[2].split(".").filter { it.isNotEmpty() }
            return inFile(target, rest + path.drop(1), depth + 1)
        }
        val own = lines[header].takeWhile(Char::isWhitespace)
        val end = Functions.bodyEnd(lines, header)
        val indent = end?.let { lines.subList(header + 1, it + 1).filter { l -> DECL.containsMatchIn(l) } }
            ?.minOfOrNull { it.takeWhile(Char::isWhitespace).length }
        if (path.size > 1) {
            // A member of it, like `Allocator.print`: the member's own declaration.
            if (end == null || indent == null) return null
            return declarations(lines, header + 1, end, " ".repeat(indent)).filter { it.first == path[1] }.ifEmpty { null }
        }
        // A type (or a function returning one) lists its members; anything else is its own signature.
        if (end != null && indent != null) return declarations(lines, header + 1, end, " ".repeat(indent))
        return declarations(lines, header, header, own)
    }

    /** `pub` declarations at exactly [indent] between lines [from] and [to], as (name, signature). */
    private fun declarations(lines: List<String>, from: Int, to: Int, indent: String): List<Pair<String, String>> =
        (from..to).mapNotNull { i ->
            val line = lines.getOrNull(i) ?: return@mapNotNull null
            if (!line.startsWith(indent) || line.getOrNull(indent.length)?.isWhitespace() == true) return@mapNotNull null
            val name = DECL.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
            if (name.startsWith("zigdym_")) return@mapNotNull null
            // Signatures may span lines; stop at the body, the value or the end of the declaration.
            val text = StringBuilder()
            for (j in i until minOf(i + 8, lines.size)) {
                val part = Suggester.splitComment(lines[j]).first.trim()
                text.append(if (text.isEmpty() || text.endsWith("(")) part else " $part")
                if (part.endsWith("{") || part.endsWith(";") || " = " in part) break
            }
            val signature = text.toString().replace(Regex("""\(\s+"""), "(").replace(Regex(""",\s*\)"""), ")")
                .substringBefore(" = ").removeSuffix("{").trim().take(MAX_SIGNATURE)
            name to signature
        }

    companion object {
        private const val MAX_MEMBERS = 24
        private const val MAX_SIGNATURE = 150
        private val DECL = Regex("""^\s*pub\s+(?:inline\s+)?(?:fn|const|var)\s+(\w+)""")
        private val IMPORT = Regex("""@import\("([^"]+\.zig)"\)((?:\.\w+)*)""")
        /** `struct 'array_list.Aligned(t.Row,null)' has no member named 'init'` */
        private val TYPE = Regex("""(?:struct|union|enum|opaque) '([\w.]+?)(?:\(.*?\))?'""")
        private val NO_MEMBER = Regex("""has no member named '(\w+)'""")
        /** Names in a deprecation note: Deprecated; use `SafeAllocator`. */
        private val NAME = Regex("""`(?:std\.)?([\w.]+)`""")
        private val USED = Regex("""\.(\w+)\(""")
    }
}
