package zigdym

import java.io.File

/**
 * What the standard library really offers, read from the source of the user's own Zig. Models remember
 * older APIs (`ArrayList(T).init(gpa)`, `std.time.sleep(ns)`); the actual signatures, and how to make
 * the values they take, let them write the current one.
 */
class StdApi(private val std: File) {

    /**
     * Lines describing what an error is about: the types [message] names, the declarations zig's notes
     * point at ([hints]), and in [paramTypes] (the types the function receives, like `Io`) the members
     * [code] calls or the error says are missing. Then how to make the values those signatures take.
     */
    fun facts(message: String, code: String, hints: List<String> = emptyList(), paramTypes: List<String> = emptyList()): String? {
        val used = USED.findAll(code).map { it.groupValues[1] }.toSet()
        val missing = NO_MEMBER.find(message)?.groupValues?.get(1)
        val out = mutableListOf<String>()
        val signatures = mutableListOf<Pair<String, String>>() // (owner type, signature) to explain
        val types = (TYPE.findAll(message).map { it.groupValues[1] } + NAME.findAll(message).map { it.groupValues[1] })
            .map { it.removePrefix("std.") }.distinct().toList()
        val missingWords = missing?.let(::words).orEmpty()
        for (type in types) {
            val members = members(type) ?: continue
            val ranked = members.sortedBy { (name, _) ->
                when {
                    missing != null && (name.startsWith(missing) || missing.startsWith(name)) -> 0
                    // GeneralPurposeAllocator -> SafeAllocator, DebugAllocator
                    words(name).any { it in missingWords } -> 1
                    name in used -> 1
                    name == "empty" || name.startsWith("init") || name == "deinit" -> 2
                    else -> 3
                }
            }.take(MAX_MEMBERS)
            out += "${qualified(type)} has:\n" + ranked.joinToString("\n") { "  " + it.second }
        }
        // zig's "declared here" notes point at the exact declaration.
        for (hint in hints) {
            val (path, line) = PLACE.find(hint)?.destructured ?: continue
            val file = File(std, path).takeIf { it.isFile } ?: continue
            val lines = file.readLines()
            val at = line.toInt() - 1
            val signature = lines.getOrNull(at)?.let { declarations(lines, at, at, it.takeWhile(Char::isWhitespace)).firstOrNull() } ?: continue
            val owner = path.removeSuffix(".zig").replace('/', '.')
            if (out.none { signature.second in it }) out += "std.$owner has:\n  ${signature.second}"
            signatures += owner to signature.second
        }
        // The types the function receives: what it calls on them, or what the error says is missing.
        for (type in paramTypes.map { it.removePrefix("std.") }.distinct()) {
            val wanted = members(type)?.filter { (name, _) ->
                name in used || missing != null && (name.startsWith(missing) || missing.startsWith(name))
            } ?: continue
            if (wanted.isEmpty()) continue
            out += "${qualified(type)} has:\n" + wanted.joinToString("\n") { "  " + it.second }
            wanted.forEach { signatures += type to it.second }
        }
        // How to make the values those signatures take (constructors, enum values).
        val explained = mutableSetOf<String>()
        for ((owner, signature) in signatures) {
            for (param in PARAM_TYPE.findAll(signature.substringAfter("(")).map { it.groupValues[1] }) {
                if (param in BORING || !explained.add(param)) continue
                val full = if ('.' in param) param else "$owner.$param"
                val values = values(full)
                val makers = members(full)?.filter { (name, sig) -> MAKER.containsMatchIn(name) || sig.startsWith("pub const") }
                    ?.take(6).orEmpty()
                if (values.isNullOrEmpty() && makers.isEmpty()) continue
                out += "${qualified(full)}:" + (values?.takeIf { it.isNotEmpty() }?.let { "\n  values: " + it.joinToString(", ") { v -> ".$v" } } ?: "") +
                    makers.joinToString("") { "\n  " + it.second }
            }
        }
        return out.joinToString("\n").ifEmpty { null }
    }

    /** The public members of the std type or function result named like `array_list.Aligned` or `heap.SafeAllocator`. */
    fun members(type: String): List<Pair<String, String>>? {
        val decl = find(type) ?: return null
        if (decl.header < 0) return declarations(decl.lines, 0, decl.lines.size - 1, "")
        val end = decl.end
        val indent = end?.let { decl.lines.subList(decl.header + 1, it + 1).filter { l -> DECL.containsMatchIn(l) } }
            ?.minOfOrNull { it.takeWhile(Char::isWhitespace).length }
        // A type (or a function returning one) lists its members; anything else is its own signature.
        if (end != null && indent != null) return declarations(decl.lines, decl.header + 1, end, " ".repeat(indent))
        return declarations(decl.lines, decl.header, decl.header, decl.lines[decl.header].takeWhile(Char::isWhitespace))
    }

    /** The values of the std enum named [type], or null if it isn't one. */
    fun values(type: String): List<String>? {
        val decl = find(type)?.takeIf { it.header >= 0 && it.end != null } ?: return null
        if (!Regex("""=\s*enum\b""").containsMatchIn(decl.lines[decl.header])) return null
        val body = decl.lines.subList(decl.header + 1, decl.end!!)
        val indent = body.filter { it.isNotBlank() && !it.trim().startsWith("//") }.minOfOrNull { it.takeWhile(Char::isWhitespace).length } ?: return null
        return body.filter { it.takeWhile(Char::isWhitespace).length == indent }
            .mapNotNull { VALUE.find(it)?.groupValues?.get(1) }.filter { it != "_" }
    }

    /** Whether std declares [name], like `mem.trimStart` or `Io.Dir.max_path_bytes`. */
    fun has(name: String): Boolean = find(name) != null

    /** The doc comment of [name] if it says the declaration is deprecated. */
    fun deprecation(name: String): String? {
        val decl = find(name)?.takeIf { it.header >= 0 } ?: return null
        val doc = generateSequence(decl.header - 1) { it - 1 }.takeWhile { it >= 0 && decl.lines[it].trim().startsWith("///") }
            .map { decl.lines[it].trim().removePrefix("///").trim() }.toList().reversed().joinToString(" ")
        return doc.takeIf { "deprecated" in it.lowercase() }
    }

    /**
     * What std says to use instead of the deprecated [name], as code names it from `std`, if the note
     * names one declaration that exists: `mem.indexOf` -> `std.mem.find`.
     */
    fun replacement(name: String): String? {
        val note = deprecation(name) ?: return null
        val named = INSTEAD.find(note)?.groupValues?.get(1)?.removePrefix("std.") ?: return null
        val owner = name.substringBeforeLast('.', "")
        return listOfNotNull(owner.ifEmpty { null }?.let { "$it.$named" }, named).firstOrNull(::has)?.let { "std.$it" }
    }

    /**
     * The public members of [type] that std doesn't deprecate, as (name, signature), and for each
     * deprecated one the member it names instead, if any: `indexOf` -> `find`.
     */
    fun currentMembers(type: String): Pair<List<Pair<String, String>>, Map<String, String?>>? {
        val all = members(type) ?: return null
        val decl = find(type) ?: return null
        val from = if (decl.header < 0) 0 else decl.header + 1
        val to = decl.end ?: (decl.lines.size - 1)
        val deprecated = mutableMapOf<String, String?>()
        for ((name, _) in all) {
            val pattern = Regex("""^\s*pub\s+(?:inline\s+)?(?:fn|const|var)\s+${Regex.escape(name)}\b""")
            val at = (from..minOf(to, decl.lines.size - 1)).firstOrNull { pattern.containsMatchIn(decl.lines[it]) } ?: continue
            val doc = generateSequence(at - 1) { it - 1 }.takeWhile { it >= 0 && decl.lines[it].trim().startsWith("///") }
                .joinToString(" ") { decl.lines[it].trim().removePrefix("///") }
            if ("deprecated" !in doc.lowercase()) continue
            deprecated[name] = INSTEAD.find(doc)?.groupValues?.get(1)?.substringAfterLast('.')?.takeIf { r -> all.any { it.first == r } }
        }
        return all.filter { it.first !in deprecated } to deprecated
    }

    /** [type] as code names it from `std`: `Allocator.print` is `std.mem.Allocator.print`. */
    fun qualified(type: String): String {
        val parts = type.split(".").filter { it.isNotEmpty() }
        if ((parts.size downTo 1).any { File(std, parts.take(it).joinToString("/") + ".zig").isFile }) return "std.$type"
        val files = listOf(File(std, "std.zig")) + std.listFiles { f -> f.extension == "zig" }.orEmpty().sortedBy { it.name }
        val home = files.firstOrNull { inFile(it, parts) != null } ?: return "std.$type"
        return if (home.name == "std.zig") "std.$type" else "std.${home.nameWithoutExtension}.$type"
    }

    /** The words of a name: GeneralPurposeAllocator -> general, purpose, allocator (short ones left out). */
    private fun words(name: String) = name.split(Regex("""(?<=[a-z0-9])(?=[A-Z])|_""")).map { it.lowercase() }.filter { it.length >= 4 }

    /** A declaration: [header] is its line in [lines] (-1 for a whole file), [end] where its body closes. */
    private class Decl(val lines: List<String>, val header: Int, val end: Int?)

    private fun find(type: String): Decl? {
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

    private fun inFile(file: File, path: List<String>, depth: Int = 0): Decl? {
        val lines = file.readLines()
        if (path.isEmpty()) return Decl(lines, -1, null)
        val header = declaration(lines, 0, lines.size - 1, path.first()) ?: return null
        // `pub const X = @import("x.zig");` (or `.X` of it): follow it into that file.
        IMPORT.find(lines[header])?.let { import ->
            if (depth > 3) return null
            val target = File(file.parentFile, import.groupValues[1]).takeIf { it.isFile } ?: return null
            val rest = import.groupValues[2].split(".").filter { it.isNotEmpty() }
            return inFile(target, rest + path.drop(1), depth + 1)
        }
        var decl = Decl(lines, header, Functions.bodyEnd(lines, header))
        // Deeper names, like `Io.Duration`: declarations inside this one's body.
        for (name in path.drop(1)) {
            val end = decl.end ?: return null
            val inner = declaration(lines, decl.header + 1, end, name) ?: return null
            decl = Decl(lines, inner, Functions.bodyEnd(lines, inner))
        }
        return decl
    }

    /** The line of the outermost `pub` declaration of [name] between [from] and [to]. */
    private fun declaration(lines: List<String>, from: Int, to: Int, name: String): Int? {
        val pattern = Regex("""^\s*pub\s+(?:inline\s+)?(?:fn|const|var)\s+${Regex.escape(name)}\b""")
        return (from..minOf(to, lines.size - 1)).filter { pattern.containsMatchIn(lines[it]) }
            .minByOrNull { lines[it].takeWhile(Char::isWhitespace).length }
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
            for (j in i until minOf(i + 12, lines.size)) {
                val part = Suggester.splitComment(lines[j]).first.trim()
                if (part.isEmpty()) continue
                text.append(if (text.isEmpty() || text.endsWith("(")) part else " $part")
                if (part.endsWith("{") || part.endsWith(";") || " = " in part) break
            }
            val signature = text.toString().replace(Regex("""\(\s+"""), "(").replace(Regex(""",\s*\)"""), ")")
                .substringBefore(" = ").removeSuffix("{").trim().take(MAX_SIGNATURE)
            name to signature
        }

    companion object {
        private const val MAX_MEMBERS = 24
        private const val MAX_SIGNATURE = 180
        private val DECL = Regex("""^\s*pub\s+(?:inline\s+)?(?:fn|const|var)\s+(\w+)""")
        private val IMPORT = Regex("""@import\("([^"]+\.zig)"\)((?:\.\w+)*)""")
        /** `struct 'array_list.Aligned(t.Row,null)' has no member named 'init'` */
        private val TYPE = Regex("""(?:struct|union|enum|opaque) '([\w.]+?)(?:\(.*?\))?'""")
        private val NO_MEMBER = Regex("""has no member named '(\w+)'""")
        /** Names in a deprecation note: Deprecated; use `SafeAllocator`. */
        private val NAME = Regex("""`(?:std\.)?([\w.]+)`""")
        private val USED = Regex("""\.(\w+)\(""")
        /** A hint [ZigCompiler] tagged with where in std it points: `[std/Io/Dir.zig:1333]`. */
        private val PLACE = Regex("""\[std/(\S+\.zig):(\d+)]""")
        private val PARAM_TYPE = Regex(""":\s*(?:\*|\?|\[\]|const\s+)*([A-Z]\w*(?:\.[A-Z]\w*)?)\b""")
        private val BORING = setOf("Self", "Allocator", "Io", "T", "Error")
        private val MAKER = Regex("""^(?:from|init|limited|unlimited|of)""")
        /** Deprecated in favor of `findScalar`. / Deprecated; use `SafeAllocator` instead. */
        private val INSTEAD = Regex("""Deprecated(?:\s+in favou?r of|[,;:]?\s+use)\s+`((?:std\.)?\w+(?:\.\w+)*)`""", RegexOption.IGNORE_CASE)
        private val VALUE = Regex("""^\s*(\w+)\s*(?:,|=)""")
    }
}
