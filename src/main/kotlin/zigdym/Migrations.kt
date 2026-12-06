package zigdym

/**
 * Mechanical updates of code written for an older Zig, tried before the model: models tend to repeat
 * the old API they remember. They only propose candidates; the compiler decides, as for every fix.
 */
object Migrations {
    /** Renamed builtins that took the same arguments. */
    private val RENAMED = mapOf(
        "@enumToInt" to "@intFromEnum", "@boolToInt" to "@intFromBool", "@errorToInt" to "@intFromError",
        "@ptrToInt" to "@intFromPtr", "@intToError" to "@errorFromInt",
    )

    /** Builtins that took the result type first and now get it from where the result goes. */
    private val TYPED = mapOf(
        "@intCast" to "@intCast", "@floatCast" to "@floatCast", "@truncate" to "@truncate", "@bitCast" to "@bitCast",
        "@ptrCast" to "@ptrCast", "@errSetCast" to "@errSetCast", "@intToEnum" to "@enumFromInt",
        "@intToFloat" to "@floatFromInt", "@floatToInt" to "@intFromFloat", "@intToPtr" to "@ptrFromInt",
    )

    /** std names that changed with the same arguments and meaning (the compiler still checks each). */
    private val STD_RENAMED = listOf(
        "std.debug.warn(" to "std.debug.print(", "std.ascii.isAlpha(" to "std.ascii.isAlphabetic(",
        "std.ascii.isAlNum(" to "std.ascii.isAlphanumeric(", "std.mem.trimLeft(" to "std.mem.trimStart(",
        "std.mem.trimRight(" to "std.mem.trimEnd(", "std.mem.splitBackwards(" to "std.mem.splitBackwardsSequence(",
        "std.mem.tokenizeBackwards(" to "std.mem.tokenizeBackwardsAny(", "std.rand." to "std.Random.",
        "std.ChildProcess" to "std.process.Child", "std.math.min(" to "@min(", "std.math.max(" to "@max(",
        "std.mem.page_size" to "std.heap.pageSize()", ".popOrNull()" to ".pop()",
        "@setCold(true)" to "@branchHint(.cold)",
    )

    /**
     * Rewrites of [line] that the error [message] itself points to: an enum or union value that was
     * renamed to lowercase (`.Little` is `.little`, `.Struct` is `.@"struct"` now).
     */
    fun forError(line: String, message: String): List<String> {
        val tag = TAG_ERROR.find(message)?.groupValues?.get(1) ?: return emptyList()
        if (!tag[0].isUpperCase() || ".$tag" !in line) return emptyList()
        val lower = tag.replaceFirstChar { it.lowercase() }.let { if (it in KEYWORDS) "@\"$it\"" else it }
        val snake = tag.replace(Regex("""(?<=[a-z0-9])([A-Z])"""), "_$1").lowercase().let { if (it in KEYWORDS) "@\"$it\"" else it }
        val at = Regex("""\.${Regex.escape(tag)}\b""")
        return listOf(lower, snake).distinct().map { at.replace(line, ".$it") }
    }

    private val TAG_ERROR = Regex("""(?:(?:enum|union) '.*' has no member|no field) named '(\w+)'""")
    /** Lowercase tags that are keywords, written `.@"struct"`. */
    private val KEYWORDS = setOf("struct", "enum", "union", "opaque", "fn", "anyframe", "error")

    /** Rewrites of one line; the first the compiler accepts is used. */
    fun line(line: String): List<String> {
        val (code, comment) = Suggester.splitComment(line)
        val tail = comment?.let { code.substring(code.trimEnd().length) + it } ?: ""
        val base = code.trimEnd()
        val results = linkedSetOf<String>()
        // Casts: dropping the type works where the result type is known; elsewhere it moves into @as.
        for (wrap in listOf(false, true)) {
            val rewritten = builtins(base, wrap)
            if (rewritten != base) results += rewritten
        }
        val simple = listOf(base, *results.toTypedArray()).flatMap { other(it) }
        results += simple
        return results.filter { it != base }.map { it + tail }
    }

    private fun other(code: String): List<String> {
        val out = mutableListOf<String>()
        var c = code
        // Old split/tokenize meant what the Sequence/Any versions do now; sort.sort was the stable block sort.
        c = c.replace("std.mem.split(", "std.mem.splitSequence(").replace("mem.split(", "mem.splitSequence(")
            .replace("std.mem.tokenize(", "std.mem.tokenizeAny(").replace("mem.tokenize(", "mem.tokenizeAny(")
            .replace("std.sort.sort(", "std.mem.sort(")
        for ((old, new) in STD_RENAMED) c = c.replace(old, new)
            // Renamed in 0.14; later deprecated in turn, which the outdated-code check then points out.
            .replace("std.heap.GeneralPurposeAllocator(", "std.heap.DebugAllocator(")
        // for (items) |item, i| -> for (items, 0..) |item, i|
        c = FOR_INDEX.replace(c) { m -> "for (${m.groupValues[1]}, 0..) |${m.groupValues[2]}, ${m.groupValues[3]}|" }
        // std.mem.copy(T, dst, src): src.len items into the start of dst. std.mem.set(T, dst, v).
        c = call(c, "std.mem.copy") { args ->
            if (args.size == 3 && OPERAND.matches(args[2])) "@memcpy(${args[1]}[0..${args[2]}.len], ${args[2]})" else null
        }
        c = call(c, "std.mem.set") { args -> if (args.size == 3) "@memset(${args[1]}, ${args[2]})" else null }
        // readIntBig(T, buf) -> readInt(T, buf, .big); writeIntLittle(T, buf, v) -> writeInt(T, buf, v, .little).
        for (prefix in listOf("std.mem.", "mem.")) for ((suffix, endian) in ENDIANS) {
            c = call(c, "${prefix}readInt$suffix") { args -> if (args.size == 2) "${prefix}readInt(${args[0]}, ${args[1]}, .$endian)" else null }
            c = call(c, "${prefix}writeInt$suffix") { args ->
                if (args.size == 3) "${prefix}writeInt(${args[0]}, ${args[1]}, ${args[2]}, .$endian)" else null
            }
        }
        if (c != code) out += c
        // A C-style dereference: *p = x;
        DEREF.find(code)?.let { m -> out += "${m.groupValues[1]}${m.groupValues[2]}.* =${m.groupValues[3]}" }
        // Type names from other languages, where a type goes (after `:`, before `{` of a function, in `[]`).
        val typed = FOREIGN_TYPE.replace(code) { m -> m.groupValues[1] + (FOREIGN[m.groupValues[2]] ?: m.groupValues[2]) }
        if (typed != code) out += typed
        // The general-purpose allocator with default options, as each later Zig spells it; the compiler
        // (and the outdated-code check) keeps the one this Zig has and doesn't deprecate.
        GPA.find(code)?.let { m ->
            out += "${m.groupValues[1]}: std.heap.DebugAllocator(.{}) = .init;"
            out += "${m.groupValues[1]} = std.heap.SafeAllocator.init(std.heap.page_allocator, .{});"
        }
        // `var x = Type{};` for a type that now starts from `.empty` or `.init` (or plain defaults).
        for (line in listOf(code, c).distinct()) {
            val m = EMPTY_BRACES.find(line) ?: continue
            val (decl, type) = m.destructured
            val type2 = type.replace("std.ArrayListUnmanaged(", "std.ArrayList(")
            out += "$decl: $type2 = .empty;"
            if (type2 != type) out += "$decl: $type = .empty;"
            out += "$decl: $type = .init;"
            out += "$decl: $type = .{};"
        }
        return out
    }

    /** [code] with old builtins updated; with [wrap], a dropped result type is kept in `@as`. */
    private fun builtins(code: String, wrap: Boolean): String {
        var c = code
        for ((old, new) in RENAMED) c = c.replace("$old(", "$new(")
        // Innermost first, so `@ptrCast(*u32, @alignCast(4, p))` works out.
        repeat(8) {
            val before = c
            c = call(c, "@alignCast") { args -> if (args.size == 2) "@alignCast(${args[1]})" else null }
            // @fieldParentPtr(Parent, "field", ptr): the parent type now comes from the result type.
            c = call(c, "@fieldParentPtr") { args ->
                if (args.size != 3) null else if (wrap) "@as(*${args[0]}, @fieldParentPtr(${args[1]}, ${args[2]}))" else "@fieldParentPtr(${args[1]}, ${args[2]})"
            }
            for ((old, new) in TYPED) {
                c = call(c, old) { args ->
                    if (args.size != 2) null else if (wrap) "@as(${args[0]}, $new(${args[1]}))" else "$new(${args[1]})"
                }
            }
            if (c == before) return c
        }
        return c
    }

    /** Replaces calls of [name] whose arguments contain no further call of it, through [rewrite]. */
    private fun call(code: String, name: String, rewrite: (List<String>) -> String?): String {
        var result = code
        var from = 0
        while (true) {
            val start = result.indexOf("$name(", from).takeIf { it >= 0 } ?: return result
            if (start > 0 && (result[start - 1].isLetterOrDigit() || result[start - 1] == '_' || result[start - 1] == '.') && !name.startsWith("@")) {
                from = start + 1; continue
            }
            val open = start + name.length
            val close = matching(result, open) ?: return result
            val args = splitArgs(result.substring(open + 1, close))
            val replacement = rewrite(args)
            if (replacement == null) { from = start + 1; continue }
            result = result.replaceRange(start, close + 1, replacement)
            from = start + replacement.length
        }
    }

    /** The index of the `)` closing the `(` at [open], skipping strings. */
    fun matching(text: String, open: Int): Int? {
        var depth = 0
        var quote: Char? = null
        var i = open
        while (i < text.length) {
            val ch = text[i]
            when {
                quote != null && ch == '\\' -> i++
                quote != null && ch == quote -> quote = null
                quote != null -> {}
                ch == '"' || ch == '\'' -> quote = ch
                ch in "([{" -> depth++
                ch in ")]}" -> if (--depth == 0) return i
            }
            i++
        }
        return null
    }

    /** Top-level comma-separated arguments, trimmed; empty for none. */
    fun splitArgs(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val args = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quote != null && ch == '\\' -> i++
                quote != null && ch == quote -> quote = null
                quote != null -> {}
                ch == '"' || ch == '\'' -> quote = ch
                ch in "([{" -> depth++
                ch in ")]}" -> depth--
                ch == ',' && depth == 0 -> { args += text.substring(start, i).trim(); start = i + 1 }
            }
            i++
        }
        args += text.substring(start).trim()
        return args.filter { it.isNotEmpty() }
    }

    /**
     * A container that used to keep its allocator (`var v = std.ArrayList(T).init(a);`) now starts
     * `.empty` and takes the allocator in each call that needs one: [function] with that done for the
     * variable declared on [line] (1-based, in the file), using std's real signatures from [members].
     */
    fun unmanaged(lines: List<String>, function: ZigFunction, line: Int, members: List<Pair<String, String>>): String? {
        val m = MANAGED_INIT.find(lines[line - 1]) ?: return null
        val (indent, keyword, name, type, allocator) = m.destructured
        if (members.none { it.first == "empty" }) return null
        val needs = members.filter { (_, signature) -> TAKES_ALLOCATOR.containsMatchIn(signature) }
            .associate { (member, signature) -> member to paramCount(signature) }
        val out = (function.start..function.end).map { lines[it - 1] }.toMutableList()
        out[line - function.start] = "$indent$keyword $name: $type = .empty;" + (Suggester.splitComment(lines[line - 1]).second?.let { " $it" } ?: "")
        val receiver = Regex("""\b${Regex.escape(name)}\.(\w+)\(""")
        for (i in (line - function.start + 1) until out.size) {
            var text = out[i]
            // v.writer().print(fmt, args) -> v.print(a, fmt, args), when the container prints itself.
            if ("print" in needs) text = text.replace("$name.writer().print(", "$name.print(")
            var from = 0
            while (true) {
                val hit = receiver.find(text, from) ?: break
                val member = hit.groupValues[1]
                val open = hit.range.last
                val close = matching(text, open) ?: break
                val args = splitArgs(text.substring(open + 1, close))
                val count = needs[member]
                // The call lacks exactly the allocator: self and the allocator aren't passed as arguments.
                if (count != null && args.size == count - 2 && args.firstOrNull() != allocator) {
                    val inner = (listOf(allocator) + args).joinToString(", ")
                    text = text.replaceRange(open + 1, close, inner)
                }
                from = open + 1
            }
            out[i] = text
        }
        return out.joinToString("\n")
    }

    private fun paramCount(signature: String): Int {
        val open = signature.indexOf('(')
        val close = matching(signature, open) ?: return -1
        return splitArgs(signature.substring(open + 1, close)).size
    }

    /** What other languages call Zig's types; a string a function receives is usually only read. */
    private val FOREIGN = mapOf(
        "string" to "[]const u8", "String" to "[]const u8", "str" to "[]const u8", "int" to "i32", "uint" to "u32",
        "long" to "i64", "char" to "u8", "byte" to "u8", "float" to "f32", "double" to "f64", "boolean" to "bool",
    )
    private val FOREIGN_TYPE = Regex("""((?::|\)\s|\[\])\s*(?:const\s+)?)(${FOREIGN.keys.joinToString("|")})\b(?!\s*[(.])""")
    private val ENDIANS = listOf("Big" to "big", "Little" to "little", "Native" to "native")
    private val GPA = Regex("""^(\s*(?:pub\s+)?var\s+\w+)\s*=\s*std\.heap\.GeneralPurposeAllocator\(\.\{\s*}\)\{\s*};$""")
    private val DEREF = Regex("""^(\s*)\*(\w+)\s*=(.*)$""")
    private val OPERAND = Regex("""[A-Za-z_][\w.]*""")
    private val FOR_INDEX = Regex("""\bfor \(([^,()]+(?:\([^()]*\))?)\) \|(\*?\w+), *(\w+)\|""")
    private val EMPTY_BRACES = Regex("""^(\s*(?:pub\s+)?(?:var|const)\s+\w+)\s*=\s*([\w.]+\(.*\))\{\s*};$""")
    private val MANAGED_INIT = Regex("""^(\s*)(var|const)\s+(\w+)\s*=\s*(?:try\s+)?([\w.]+\(.*\))\.init\((\w+)\);""")
    /** `pub fn append(self: *Self, gpa: Allocator, item: T)`: the second parameter is an allocator. */
    private val TAKES_ALLOCATOR = Regex("""^pub fn \w+\(\s*self: [^,]+,\s*\w+: (?:std\.mem\.|mem\.)?Allocator\b""")
}
