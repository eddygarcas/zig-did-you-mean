package zigdym

import kotlin.math.max

/**
 * "Did you mean" after `std.mem.` (or a start of a name after it): the members std really has, in the
 * order a small model's guesses point to. Models invent names (`alignUp`) and remember old ones
 * (`indexOf`); each guess is only a pointer to the closest real, current member. Nothing invented
 * is ever shown.
 */
object MemberHints {
    /**
     * The cursor follows [owner] (as the code spells it, `std.mem` or `mem`) and a dot, then [typed],
     * the part of the member name typed so far, which starts at column [start].
     */
    data class Target(val owner: String, val path: String, val typed: String, val start: Int)

    data class Option(val name: String, val signature: String, val was: String? = null) {
        /** How the list of options shows it. */
        override fun toString() = signature.ifBlank { name }
    }

    fun target(before: String, source: String): Target? {
        val (code, comment) = Suggester.splitComment(before)
        if (comment != null) return null
        val m = TARGET.find(code) ?: return null
        val owner = m.groupValues[1]
        val first = owner.substringBefore('.')
        val path = when {
            first == "std" && owner != "std" -> owner.removePrefix("std.")
            first != "std" && Regex("""\bconst\s+$first\s*=\s*std\.$first\s*;""").containsMatchIn(source) -> owner
            else -> return null
        }
        return Target(owner, path, m.groupValues[2], m.groups[2]!!.range.first)
    }

    /**
     * Up to [max] members of [members] (current ones) the [guesses] point to: the guess itself if it is
     * one, its replacement if it is deprecated (from [deprecated]), else the members sharing most words
     * with it, then the closest spelled. Only members starting with [typed] count, if anything is typed.
     */
    fun rank(guesses: List<String>, members: List<Pair<String, String>>, deprecated: Map<String, String?>, typed: String, max: Int = 4): List<Option> {
        val pool = members.filter { it.first.startsWith(typed, ignoreCase = true) && !it.first.startsWith("test") }
            .ifEmpty { return emptyList() }
        val byName = members.toMap()
        val out = linkedMapOf<String, Option>()
        for (guess in guesses.map { NAME.find(it)?.value.orEmpty() }.filter { it.isNotEmpty() }.distinct()) {
            val exact = byName[guess]?.takeIf { guess.startsWith(typed, ignoreCase = true) }
            if (exact != null) { out.putIfAbsent(guess, Option(guess, exact)); continue }
            val replacement = deprecated[guess]
            if (replacement != null && byName[replacement] != null) {
                out.putIfAbsent(replacement, Option(replacement, byName.getValue(replacement), was = guess)); continue
            }
            val words = words(guess)
            val scored = pool.map { (name, sig) -> Triple(name, sig, (words intersect words(name)).size) }
            val best = scored.maxOf { it.third }
            // A guess sharing no word with any member says nothing about which one is meant.
            if (best == 0 && typed.isEmpty()) continue
            scored.filter { it.third == best }.sortedByDescending { similarity(guess, it.first) }.take(2)
                .forEach { (name, sig) -> out.putIfAbsent(name, Option(name, sig)) }
        }
        return out.values.take(max)
    }

    private fun words(name: String): Set<String> =
        name.split(Regex("""(?<=[a-z0-9])(?=[A-Z])|_""")).map { it.lowercase() }.filter { it.length >= 3 }.toSet()

    /** 1 for the same name, toward 0 the more edits apart. */
    private fun similarity(a: String, b: String): Double {
        val x = a.lowercase()
        val y = b.lowercase()
        val d = IntArray(y.length + 1) { it }
        for (i in 1..x.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..y.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (x[i - 1] == y[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return 1.0 - d[y.length].toDouble() / max(1, max(x.length, y.length))
    }

    private val NAME = Regex("""^[A-Za-z_]\w*""")
    /** `std.mem.` or `std.mem.fi` at the cursor. */
    private val TARGET = Regex("""(?<![\w.@])([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)\.(\w*)$""")
}
