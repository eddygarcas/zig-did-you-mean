package zigdym

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Finishing the line being typed. When typing stops on an unfinished call or assignment, such as
 * `intern = @splat(` after `var intern: [100]u8 = undefined;`, the ways to finish it are worked out: from
 * what ZLS knows there (the call's parameters and their types, the names in scope with theirs), from what
 * a builtin needs and the types the file declares (one u8 for every element of `intern`), and from the
 * hints model. Only ways zig accepts, checked with the rest of the file, are offered: first in completion,
 * as an intention, and as a hint at the cursor that says what the call does.
 */
object Finish {
    /** At most this many ways are checked with zig, and this many offered. */
    const val MAX_CHECKS = 6
    const val MAX_OFFERED = 3
    /** At most this many values in scope, and fields of each, are looked inside for an argument. */
    const val EXPAND_ROOTS = 4

    /** What a call does: its signature, and the first sentence of its documentation. */
    data class Doc(val signature: String, val about: String?)

    /** A way to finish the call: [text] goes at the cursor, and passes the names [uses]. */
    data class Way(val text: String, val uses: List<String> = emptyList())

    /** The call still open before the cursor: what is typed inside it is [args]; [callee] is its whole name. */
    data class Call(val name: String, val builtin: Boolean, val args: String, val callee: String?)

    /**
     * A way to finish the line: the finished [line], the [text] put at the cursor, [why] (the call it
     * finishes, `=` for an assignment, null for one only the model thought of), the names it [uses], and
     * what the call does.
     */
    class Found(val line: String, val text: String, val why: String?, val uses: List<String>, val doc: Doc?) {
        /** Whether zig really looked at the line (it skips functions nothing calls). */
        var checked = false
        /** Whether the statement's value isn't used yet. */
        var unused = false
        /** Where the values come from: "`width` is `u32` (line 6)". */
        var from: List<String> = emptyList()
    }

    /** What the hints model writes between a prefix and a suffix: (prefix, suffix, temperature, seed). */
    fun interface Fill {
        fun fill(prefix: String, suffix: String, temperature: Double, seed: Int): String
    }

    // Builtins ------------------------------------------------------------------------------------------

    /** Builtins that take one value and make the type the result needs (the assignment's type). */
    private val ONE_VALUE = setOf(
        "intCast", "truncate", "floatFromInt", "intFromFloat", "floatCast", "enumFromInt", "intFromEnum", "intFromBool",
        "bitCast", "ptrCast", "errorFromInt", "intFromError", "alignCast", "constCast",
    )

    private val langrefs = ConcurrentHashMap<String, Optional<String>>()

    private fun textOf(html: String) = html.replace(Regex("<[^>]+>"), "")
        .replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&amp;", "&")
        .replace(Regex("""\s+"""), " ").trim()

    /** The first sentence: enough at the cursor. */
    private fun firstSentence(text: String) = Regex("""^(.*?\.)\s""").find(text)?.groupValues?.get(1) ?: text

    /**
     * What this Zig's language reference says of the builtin @[name]; null if the reference isn't installed
     * beside zig's [lib] folder or doesn't have it.
     */
    fun builtinDoc(lib: File?, name: String): Doc? {
        lib ?: return null
        val html = langrefs.computeIfAbsent(lib.path) {
            Optional.ofNullable(runCatching { File(lib.parentFile, "doc/langref.html").readText() }.getOrNull())
        }.orElse(null) ?: return null
        val at = html.indexOf("<h3 id=\"$name\">").takeIf { it >= 0 } ?: return null
        val stop = html.indexOf("<h3 ", at + 1).takeIf { it >= 0 } ?: html.length
        val section = html.substring(at, stop)
        val signature = Regex("""(?s)<pre><code>(.*?)</code></pre>""").find(section)?.groupValues?.get(1) ?: return null
        val about = Regex("""(?s)<p>(.*?)</p>""").find(section)?.groupValues?.get(1)?.let { firstSentence(textOf(it)) }
        return Doc(textOf(signature), about)
    }

    // The line ------------------------------------------------------------------------------------------

    /** Parentheses opened and not closed in [code], outside strings, characters and comments. */
    private fun openParens(code: String): Int {
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < code.length) {
            val c = code[i]
            when {
                quote != null -> if (c == '\\') i++ else if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '/' && code.startsWith("//", i) -> break
                c == '(' -> depth++
                c == ')' -> depth--
            }
            i++
        }
        return depth
    }

    /** The innermost call still open in [before]. */
    fun openCall(before: String): Call? {
        var depth = 0
        for (i in before.indices.reversed()) {
            when (before[i]) {
                ')' -> depth++
                '(' -> {
                    if (depth == 0) {
                        val head = before.substring(0, i)
                        val name = Regex("""\w+$""").find(head)?.value ?: return null
                        val builtin = head.length > name.length && head[head.length - name.length - 1] == '@'
                        return Call(name, builtin, before.substring(i + 1), Regex("""[\w.]+$""").find(head)?.value)
                    }
                    depth--
                }
            }
        }
        return null
    }

    /**
     * Whether the cursor is on an unfinished statement worth finishing: inside a call left open, or right
     * after `=`; and what follows the cursor on the line is only what an editor closes by itself.
     */
    fun unfinished(before: String, after: String): Boolean {
        if (!Regex("""^[\s)\];]*$""").matches(after)) return false
        if (Regex("""^\s*//""").containsMatchIn(before)) return false
        if (openParens(before) > 0) return true
        return Regex("""[^=!<>]=\s*$""").containsMatchIn(before)
    }

    /** [line] with its calls closed and the statement ended, as zig fmt would want it. */
    fun closed(line: String): String {
        var out = line.trimEnd()
        val n = openParens(out)
        if (n > 0) out += ")".repeat(n)
        if (!Regex("""[;{},]$""").containsMatchIn(out)) out += ";"
        return out
    }

    /** [before] plus [text], closed: what was after the cursor is dropped, as the closing it held is redone. */
    fun finishedLine(before: String, text: String) = closed(before + text)

    // Types ---------------------------------------------------------------------------------------------

    /**
     * The name [before] assigns to (`intern = ...`, `self.intern = ...`, `var intern: T = ...`) and the type
     * written there, if any.
     */
    fun assigned(before: String): Pair<String, String?>? {
        val typed = Regex("""^\s*var\s+(\w+)\s*:\s*(.*?)\s*=[^=]""").find(before)
            ?: Regex("""^\s*const\s+(\w+)\s*:\s*(.*?)\s*=[^=]""").find(before)
        if (typed != null) return typed.groupValues[1] to typed.groupValues[2]
        val target = Regex("""^\s*([\w.]+)\s*=[^=]""").find(before)?.groupValues?.get(1) ?: return null
        return (Regex("""\w+$""").find(target)?.value ?: return null) to null
    }

    private fun noComment(line: String) = line.replace(Regex("//.*$"), "")

    /**
     * The type [name] is declared with above line [row] (from 1) of [lines]: a var or const with a type, a
     * parameter, or a struct field. Nearest first.
     */
    fun declaredType(lines: List<String>, row: Int, name: String): String? {
        val n = Regex.escape(name)
        val patterns = listOf(
            Regex("""(?<!\w)var\s+$n\s*:\s*(.*?)\s*="""),
            Regex("""(?<!\w)const\s+$n\s*:\s*(.*?)\s*="""),
            Regex("""[(,]\s*$n\s*:\s*([^,)]+)"""),
            Regex("""^\s*$n\s*:\s*([^,=]+),?\s*$"""),
        )
        for (i in (row - 2) downTo 0) {
            val l = noComment(lines.getOrNull(i) ?: continue)
            for (p in patterns) p.find(l)?.let { return it.groupValues[1].trim() }
        }
        return null
    }

    /** The element type of an array or vector type, or null. */
    fun elementType(type: String?): String? {
        type ?: return null
        Regex("""^\[[^\]]+]\s*(.+)$""").find(type)?.let { return it.groupValues[1].trim() }
        return Regex("""^@Vector\(\s*[^,]+,\s*(.*?)\s*\)$""").find(type)?.groupValues?.get(1)
    }

    /** Values of type [type] to try where any value will do. */
    fun plainValues(type: String?): List<String> {
        type ?: return emptyList()
        return when {
            type.startsWith("?") -> listOf("null")
            Regex("""^[iu]\d+$|^[iu]size$|^c_u?[A-Za-z]+$""").matches(type) || type == "comptime_int" -> listOf("0")
            Regex("""^f\d+$""").matches(type) || type == "comptime_float" -> listOf("0")
            type == "bool" -> listOf("false")
            // A struct (a capitalised name, maybe namespaced) may take its defaults.
            Regex("""^[A-Z]\w*$""").matches(type) || Regex("""\.[A-Z]\w*$""").containsMatchIn(type) -> listOf(".{}")
            else -> emptyList()
        }
    }

    /** Names declared before line [row] in the function holding it (parameters first), nearest first. */
    private fun namesInScope(lines: List<String>, row: Int): List<String> {
        val first = Functions.find(lines).firstOrNull { row in it.start..it.end }?.start ?: 1
        val out = LinkedHashSet<String>()
        for (i in (row - 1) downTo first) {
            val l = lines.getOrNull(i - 1) ?: continue
            Regex("""(?<!\w)var\s+(\w+)""").findAll(l).forEach { out += it.groupValues[1] }
            Regex("""(?<!\w)const\s+(\w+)""").findAll(l).forEach { out += it.groupValues[1] }
            if (i == first) Regex("""[(,]\s*(\w+)\s*:""").findAll(l).forEach { out += it.groupValues[1] }
        }
        return out.toList()
    }

    // Candidates ----------------------------------------------------------------------------------------

    /**
     * Ways to finish the builtin call open in [before] that follow from the builtin and the declared types:
     * each is what goes at the cursor (the line is closed after it).
     */
    fun candidates(before: String, lines: List<String>, row: Int): List<Way> {
        val call = openCall(before) ?: return emptyList()
        if (!call.builtin || call.args.isNotBlank()) return emptyList()
        val (name, written) = assigned(before) ?: (null to null)
        val type = written ?: name?.let { declaredType(lines, row, it) }
        val out = mutableListOf<String>()
        when {
            call.name == "splat" -> out += plainValues(elementType(type))
            // `@memset(` on its own: fill an array or slice declared above.
            call.name == "memset" -> for (n in namesInScope(lines, row)) {
                val t = declaredType(lines, row, n)
                val element = elementType(t)
                // (The Neovim version stops with an error where the element type has no plain value.)
                if (element != null) plainValues(element).firstOrNull()?.let { out += "&$n, $it" }
                else if (t != null && t.startsWith("[]")) plainValues(t.substring(2).trim()).firstOrNull()?.let { out += "$n, $it" }
            }
            call.name == "as" && type != null -> out += "$type, "
            call.name in ONE_VALUE -> namesInScope(lines, row).filter { it != name }.forEach { out += it }
        }
        return out.map { Way(it) }
    }

    // What ZLS says -------------------------------------------------------------------------------------

    /**
     * How a value of type [have], named [name], is passed where [want] is expected: [name], `&name`, or null
     * if it doesn't fit (zig has the last word: this only picks what is worth trying).
     */
    fun fit(name: String, have: String?, want: String?): String? {
        if (have == null || want == null) return null
        val h = have.trim()
        val w = want.trim()
        if (h == w) return name
        // `std.mem.Allocator` and `Allocator` are the same type, named from two places.
        val path = Regex("""^[\w.]+$""")
        fun last(t: String) = if (path.matches(t)) Regex("""\w+$""").find(t)?.value ?: t else t
        if (last(h) == last(w) && path.matches(h) && path.matches(w)) return name
        Regex("""^\?(.+)$""").find(w)?.let { return fit(name, h, it.groupValues[1]) }
        val constSlice = Regex("""^\[](const\s+)(.+)$""").find(w)
        val konst = constSlice != null
        val element = constSlice?.groupValues?.get(2) ?: Regex("""^\[](.+)$""").find(w)?.groupValues?.get(1)
        if (element != null) {
            // A slice: from an array (`&a`), a pointer to one, or a slice of the same elements.
            if (Regex("""^\[[^\]]+]\s*(.+)$""").find(h)?.groupValues?.get(1) == element) return "&$name"
            val pointed = (Regex("""^\*const\s+\[[^\]]*]\s*(.+)$""").find(h) ?: Regex("""^\*\[[^\]]*]\s*(.+)$""").find(h))?.groupValues?.get(1)
            if (pointed == element && (konst || !h.startsWith("*const"))) return name
            val haveConst = Regex("""^\[](const\s+)(.+)$""").find(h)
            val haveElement = haveConst?.groupValues?.get(2) ?: Regex("""^\[](.+)$""").find(h)?.groupValues?.get(1)
            if (haveElement == element && (konst || haveConst == null)) return name
            return null
        }
        val pointee = (Regex("""^\*const\s+(.+)$""").find(w) ?: Regex("""^\*(.+)$""").find(w))?.groupValues?.get(1)
        if (pointee != null && pointee.trim() == h) return "&$name"
        return null
    }

    /** Element types worth trying for a `comptime T: type` parameter: those of the arrays and slices in scope. */
    private fun elementTypes(names: List<Zls.Name>): List<String> {
        val out = LinkedHashSet<String>()
        for (n in names) {
            val e = elementType(n.type) ?: Regex("""^\[]const\s+(.+)$""").find(n.type)?.groupValues?.get(1)
                ?: Regex("""^\[](.+)$""").find(n.type)?.groupValues?.get(1)
                ?: Regex("""^\*const\s+\[[^\]]*](.+)$""").find(n.type)?.groupValues?.get(1)
            if (e != null && Regex("""^[\w.]+$""").matches(e)) out += e
        }
        return out.toList()
    }

    /** How much [name] looks like the parameter [param]: the same name, one starting with the other, or the same first letter. */
    private fun likeness(name: String, param: String?): Int {
        param ?: return 0
        val b = param.lowercase()
        // Any part of a path counts: `init.arena.allocator()` is like `arena`.
        return Regex("""\w+""").findAll(name.lowercase()).maxOfOrNull { m ->
            val part = m.value
            when {
                part == b -> 3
                part.startsWith(b) || b.startsWith(part) -> 2
                part.firstOrNull() == b.firstOrNull() -> 1
                else -> 0
            }
        } ?: 0
    }

    /** The ways to fill parameter [p] (its type worked out): best first; names already passed ([used]) after the others. */
    private fun choicesFor(p: Zls.Param, names: List<Zls.Name>, target: String?, used: Set<String> = emptySet()): List<String> {
        val type = p.type ?: return emptyList()
        if (type == "type") return elementTypes(names)
        if (type == "anytype") return emptyList()
        val out = LinkedHashSet<String>()
        val own = Regex("""\w+$""").find(type)?.value
        val ranked = names.withIndex().filter { it.value.name != target }.map { (i, n) ->
            // A name ending in the type's own name (`allocator()` for an `Allocator`) is what it is for.
            val last = n.name.removeSuffix("()").let { Regex("""\w+$""").find(it)?.value ?: n.name }
            val bonus = if (own != null && last.lowercase() == own.lowercase()) 2 else 0
            Triple(n, i, likeness(n.name, p.name.ifEmpty { null }) + bonus - (if (n.name in used) 10 else 0))
        }.sortedWith(compareByDescending<Triple<Zls.Name, Int, Int>> { it.third }.thenBy { it.second })
        for ((n, _, _) in ranked) fit(n.name, n.type, type)?.let { out += it }
        for (v in plainValues(type)) if (v != ".{}" || out.isEmpty()) out += v
        return out.toList()
    }

    /** Whether values of type [t] are plain (numbers, slices, optionals, functions, types): nothing to look inside. */
    private fun plain(t: String?): Boolean = t == null || Regex("""^[iuf]\d+$|^[iu]size$""").matches(t) ||
        t == "bool" || t == "type" || t == "void" || t == "anytype" || t.startsWith("comptime_") ||
        Regex("""^[\[?]|^fn[\s(]|^\*?const \[""").containsMatchIn(t)

    /**
     * [names] plus what is inside them, when a parameter of [sig] from the cursor on has nothing in [names]
     * that fits: the fields of each value in scope (`init.gpa`), and the methods without arguments of those
     * values and fields (`init.arena.allocator()`). [members] gives an expression's members (ZLS).
     */
    fun expand(names: List<Zls.Name>, sig: Zls.Signature, members: (String) -> List<Zls.Name>, target: String?): List<Zls.Name> {
        val generic = Regex("""(?<!\w)[A-Z](?!\w)""")
        val wanted = sig.params.drop(sig.active - 1).mapNotNull { it.type }.filter { t ->
            t != "type" && t != "anytype" && !generic.containsMatchIn(t) &&
                names.none { n -> n.name != target && fit(n.name, n.type, t) != null }
        }
        if (wanted.isEmpty()) return names
        val out = names.toMutableList()
        fun fitsWanted(t: String) = wanted.any { fit("x", t, it) != null }
        fun inside(expr: String, depth: Int) {
            val fields = mutableListOf<String>()
            for (m in members(expr)) {
                if (m.kind == 5) {
                    val name = "$expr.${m.name}"
                    out += Zls.Name(name, m.type)
                    if (!plain(m.type)) fields += name
                } else {
                    // A method taking only the value itself: `fn (arena: *ArenaAllocator) Allocator`.
                    val f = Regex("""^fn\s*\(([^)]*)\)\s*(.+)$""").find(m.type) ?: continue
                    val result = f.groupValues[2]
                    if (',' !in f.groupValues[1] && fitsWanted(result)) out += Zls.Name("$expr.${m.name}()", result.trim())
                }
            }
            if (depth < 2) fields.take(EXPAND_ROOTS).forEach { inside(it, depth + 1) }
        }
        names.filter { it.name != target && !plain(it.type) }.take(EXPAND_ROOTS).forEach { inside(it.name, 1) }
        return out
    }

    /**
     * Ways to finish the call open at the cursor from its signature (ZLS): the parameters from the active one
     * on, each filled with a name in scope whose type fits or a plain value of its type; a `comptime T: type`
     * takes an element type in scope, and the later parameters' T becomes it. [typed] is what is typed of
     * the current argument.
     */
    fun fromSignature(sig: Zls.Signature, names: List<Zls.Name>, target: String?, typed: String): List<Way> {
        val params = sig.params
        val first = sig.active
        if (first < 1 || first > params.size) return emptyList()
        val passed = Regex("""^&?([A-Za-z_][\w.]*\(?\)?)""")
        fun build(pick: Map<Int, Int>): Way? {
            val args = mutableListOf<String>()
            val uses = mutableListOf<String>()
            val subst = LinkedHashMap<String, String>()
            val used = HashSet<String>()
            for (i in first..params.size) {
                var p = params[i - 1]
                for ((from, to) in subst) {
                    p = p.copy(type = p.type?.let { Regex("""(?<!\w)${Regex.escape(from)}(?!\w)""").replace(it, Regex.escapeReplacement(to)) })
                }
                var choices = choicesFor(p, names, target, used)
                if (i == first && typed.isNotEmpty()) choices = choices.filter { it.removePrefix("&").startsWith(typed) }
                val c = choices.getOrNull((pick[i] ?: 1) - 1) ?: return null
                if (p.type == "type") subst[p.name] = c
                args += c
                passed.find(c)?.groupValues?.get(1)?.let { uses += it; used += it }
            }
            return Way(args.joinToString(", "), uses)
        }
        val out = LinkedHashMap<String, Way>()
        fun add(w: Way?) { if (w != null) out.putIfAbsent(w.text, w) }
        add(build(emptyMap()))
        // Then the second and third choice for each parameter, the others left at their first.
        for (i in first..params.size) for (k in 2..3) add(build(mapOf(i to k)))
        return out.values.toList()
    }

    // Checking ------------------------------------------------------------------------------------------

    /** Errors on the line being typed that are about the statement, not about how its call is finished. */
    private val STATEMENT = listOf("ignored", "unused local", "never mutated")

    /** What zig said of a file without the line being typed, and whether zig looks at that line. */
    private class Known(val base: CheckResult, val analysed: Boolean)

    private const val MEMO_SIZE = 8
    /** By zig, file, line and text: the last few, as they don't change while a line is typed. */
    private val memo = object : LinkedHashMap<String, Known>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Known>?) = size > MEMO_SIZE
    }

    /** The line a name is declared on, at or above [row], or null. */
    private fun declaredOn(lines: List<String>, row: Int, name: String): Int? {
        val n = Regex.escape(name)
        val declaration = Regex("""(?<!\w)(?:var|const)\s+$n(?!\w)|[(,]\s*$n\s*:""")
        for (i in row downTo 1) if (declaration.containsMatchIn(noComment(lines.getOrNull(i - 1) ?: continue))) return i
        return null
    }

    /**
     * The ways to finish line [row] (from 1) of [source], the cursor after [col] characters, that [zig]
     * accepts. [ask] gives what ZLS says there (or null); [model] more ways from the hints model. [stale]
     * true stops early with nothing.
     */
    suspend fun find(
        zig: ZigCompiler,
        source: String,
        row: Int,
        col: Int,
        model: Fill?,
        stale: () -> Boolean,
        ask: ((row: Int, col: Int) -> Zls.Info?)?,
    ): List<Found> {
        val lines = source.split("\n")
        val line = lines.getOrNull(row - 1) ?: return emptyList()
        val before = line.substring(0, col.coerceIn(0, line.length))
        val after = line.substring(before.length)
        if (!unfinished(before, after)) return emptyList()
        val call = openCall(before)
        val assignment = assigned(before)
        val target = assignment?.first
        var targetType = assignment?.second
        val info = ask?.invoke(row, before.length)
        if (stale()) return emptyList()
        var names = info?.names.orEmpty()
        if (target != null && targetType == null && info != null) {
            Regex("""(?<!\w)${Regex.escape(target)}(?!\w)""").find(before)?.let { targetType = info.typeOf(row, it.range.first + 1) }
        }
        if (target != null && targetType == null) targetType = declaredType(lines, row, target)
        val types = HashMap<String, String>()
        for (n in names) types[n.name] = n.type
        var sig = info?.signature
        val doc = when {
            sig != null -> Doc(sig.label, sig.doc?.replace(Regex("""\s+"""), " ")?.trim()?.let(::firstSentence))
            call != null && call.builtin -> builtinDoc(zig.libDir, call.name)
            else -> null
        }
        val tries = mutableListOf<Found>()
        val seen = HashSet<String>()
        fun attempt(text: String, uses: List<String>, fromModel: Boolean = false) {
            val new = finishedLine(before, text)
            if (new in seen || tries.size >= MAX_CHECKS) return
            seen += new
            tries += Found(new, text, if (fromModel) null else (call?.name ?: "="), uses, doc)
        }
        // What the builtin needs, from the type the result goes to.
        for (c in candidates(before, lines, row)) attempt(c.text, listOfNotNull(Regex("""^&?([A-Za-z_]\w*)""").find(c.text)?.groupValues?.get(1)))
        val typed = Regex("""\w*$""").find(before)?.value.orEmpty()
        if (sig != null && call != null) {
            // The argument at the cursor, by the commas typed in this call (outside nested calls and strings):
            // ZLS's own activeParameter can't be relied on.
            var depth = 0
            var commas = 0
            var quote: Char? = null
            for (ch in call.args) {
                when {
                    quote != null -> if (ch == quote) quote = null
                    ch == '"' || ch == '\'' -> quote = ch
                    ch == '(' || ch == '[' || ch == '{' -> depth++
                    ch == ')' || ch == ']' || ch == '}' -> depth--
                    ch == ',' && depth == 0 -> commas++
                }
            }
            sig = sig.copy(active = commas + 1)
            // A method called on a value (`args.toSlice(`): its first parameter is that value.
            val root = call.callee?.let { Regex("""^(\w+)\.""").find(it)?.groupValues?.get(1) }
            if (root != null && types[root] != null && types[root] != "type" && sig.params.isNotEmpty()) {
                sig = sig.copy(params = sig.params.drop(1))
            }
            // Nothing in scope fits a parameter: look inside the values in scope (`init.gpa`, `init.arena.allocator()`).
            val members = info?.members
            if (members != null) {
                names = expand(names, sig, members, target)
                for (n in names) types.putIfAbsent(n.name, n.type)
                if (stale()) return emptyList()
            }
            val base = before.dropLast(typed.length)
            for (w in fromSignature(sig, names, target, typed)) {
                val new = closed(base + w.text)
                if (new !in seen && tries.size < MAX_CHECKS) {
                    seen += new
                    tries += Found(new, w.text, call.name, w.uses, doc)
                }
            }
        } else if (target != null && call == null && targetType != null) {
            // `x = `: a name in scope of x's type, or a plain value of it (no parameter name to look like).
            for (c in choicesFor(Zls.Param("", targetType), names, target)) {
                attempt(c, listOfNotNull(Regex("""^&?([A-Za-z_]\w*)$""").find(c)?.groupValues?.get(1)))
            }
        }
        if (model != null) {
            val caret = lines.take(row - 1).sumOf { it.length + 1 } + before.length
            val prefix = source.substring(maxOf(0, caret - CONTEXT_BEFORE), caret)
            val suffix = source.substring(caret, minOf(source.length, caret + CONTEXT_AFTER))
            for ((temperature, seed) in listOf(0.0 to 0, 0.7 to 1)) {
                if (stale()) return emptyList()
                var text = runCatching { model.fill(prefix, suffix, temperature, seed) }.getOrNull()
                if (text.isNullOrBlank()) continue
                // What the model wrote up to the end of the statement; the line is closed after it.
                text = text.trimEnd()
                val closing = Regex("""^[)\];\s]*""").find(after)?.value.orEmpty()
                if (closing.isNotEmpty() && text.endsWith(closing)) text = text.dropLast(closing.length)
                attempt(text, Regex("""[A-Za-z_]\w*""").findAll(text).map { it.value }.filter { it in types }.toList(), fromModel = true)
            }
        }
        if (tries.isEmpty() || stale()) return emptyList()
        // What zig says of the file without this line (errors elsewhere were there already), whether zig
        // looks at this function at all, and each way: all at once, as each is a zig of its own. The first
        // two don't change while the line is typed, so they are kept for the next pause.
        val blank = lines.toMutableList().also { it[row - 1] = "" }.joinToString("\n")
        val texts = tries.map { t ->
            // A name declared here isn't used yet, and zig would stop at that before checking the call: it is
            // used on the same line (so other lines keep their numbers) in what zig checks.
            val declaration = Regex("""^\s*(const|var)\s+(\w+)""").find(t.line)
            val declared = declaration?.groupValues?.get(2)?.takeIf { name ->
                val word = Regex("""(?<!\w)${Regex.escape(name)}(?!\w)""")
                lines.withIndex().none { (k, l) -> k != row - 1 && word.containsMatchIn(l) }
            }
            val kind = declaration?.groupValues?.get(1)
            lines.toMutableList().also {
                it[row - 1] = if (declared != null) t.line + " _ = " + (if (kind == "var") "&" else "") + declared + ";" else t.line
            }.joinToString("\n")
        }
        val key = zig.key + "\u0000" + row + "\u0000" + blank
        val remembered = synchronized(memo) { memo[key] }
        val (known, checks) = coroutineScope {
            val base = if (remembered == null) async(Dispatchers.IO) { zig.check(blank) } else null
            val analysed = if (remembered == null) async(Dispatchers.IO) { zig.analyses(texts[0], row) } else null
            val checks = texts.map { async(Dispatchers.IO) { zig.check(it) } }
            (remembered ?: Known(base!!.await(), analysed!!.await())) to checks.awaitAll()
        }
        if (stale()) return emptyList()
        if (remembered == null) synchronized(memo) { memo[key] = known }
        val found = mutableListOf<Found>()
        for ((i, t) in tries.withIndex()) {
            val result = checks[i]
            // A value or a name not used yet is zig's complaint about the statement, which is still being
            // written, not about how the call is finished.
            fun statement(e: ZigError) = e.line == row && STATEMENT.any { it in e.message }
            val onLine = result.errors.any { it.line == row && !statement(it) }
            t.unused = result.errors.any { it.line == row && "ignored" in it.message }
            val others = result.copy(errors = result.errors.filterNot(::statement))
            if (onLine || result.stage < Stage.TYPES || !zig.keepsWorking(known.base, others)) continue
            // Zig skips functions nothing calls: then it didn't look at this line at all.
            t.checked = known.analysed
            // A way only the model thought of is offered only if zig really checked it.
            if (t.checked || t.why != null) {
                // Where the values come from: the name assigned to, and the names passed.
                val from = mutableListOf<String>()
                val listed = HashSet<String>()
                fun note(n: String?, type: String?) {
                    if (n == null || type == null || n in listed) return
                    listed += n
                    val at = declaredOn(lines, row - 1, Regex("""^\w+""").find(n)?.value ?: n)
                    from += "`$n` is `$type`" + (at?.let { " (line $it)" } ?: "")
                }
                note(target, targetType)
                for (n in t.uses) note(n, types[n] ?: declaredType(lines, row, n))
                t.from = from
                found += t
            }
            if (found.size >= MAX_OFFERED) break
        }
        return found
    }

    /** How the first way is put at the cursor: what to write, what the call does, and where its values come from. */
    fun message(found: List<Found>, lib: File?): String {
        val first = found.first()
        val parts = mutableListOf("Finish it: " + first.line.trim())
        val doc = first.doc ?: first.why?.let { builtinDoc(lib, it) }
        if (doc != null) parts += doc.signature + (doc.about?.let { ": $it" } ?: "")
        if (first.from.isNotEmpty()) parts += "From: " + first.from.joinToString(", ") + "."
        if (first.unused) parts += "Its value isn't used yet: give it a name (`const x = ...`) or drop it (`_ = ...`)."
        if (!first.checked) parts += "(Nothing calls this function yet, so zig hasn't checked this line.)"
        if (found.size > 1) parts += "Or: " + found.drop(1).joinToString("  ") { it.line.trim() }
        return parts.joinToString("\n")
    }

    @org.jetbrains.annotations.TestOnly
    fun forget() = synchronized(memo) { memo.clear() }

    private const val CONTEXT_BEFORE = 3000
    private const val CONTEXT_AFTER = 1500
}
