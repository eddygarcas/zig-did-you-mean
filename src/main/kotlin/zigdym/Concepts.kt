package zigdym

/**
 * A Zig idea the learning mode explains, step by step: [hint] asks, [explain] tells, [example] shows.
 * [ruby] is the habit it replaces; [docs] a heading of the Zig language reference. See learning/concepts.md.
 */
data class Concept(
    val id: String,
    val error: Regex?,
    val code: Regex?,
    val function: Regex?,
    val title: String,
    val ruby: String,
    val hint: String,
    val explain: String,
    val docs: String?,
    val example: String,
)

object Concepts {
    val all: List<Concept> by lazy {
        parse(Concepts::class.java.getResource("/learning/concepts.md")?.readText().orEmpty())
    }

    /**
     * The idea behind [error], or null: the first whose patterns match its message and the code. That is
     * the error's line, or for an unused parameter its whole function, where whatever should use it is.
     */
    fun find(error: ZigError, lines: List<String>, concepts: List<Concept> = all): Concept? {
        val line = lines.getOrNull(error.line - 1) ?: return null
        val code = when {
            error.message == "unused function parameter" ->
                Functions.find(lines).firstOrNull { error.line in it.start..it.end }?.text ?: line
            // A syntax error often shows on the line after the mistake: `} elsif (x) {` fails at its body.
            error.message.startsWith("expected ") ->
                listOfNotNull(lines.getOrNull(error.line - 2), line).joinToString("\n") { Suggester.splitComment(it).first }
            else -> Suggester.splitComment(line).first
        }
        val function by lazy { Functions.find(lines).firstOrNull { error.line in it.start..it.end }?.text ?: line }
        return concepts.firstOrNull { c ->
            (c.error == null || c.error.containsMatchIn(error.message)) && (c.code == null || c.code.containsMatchIn(code)) &&
                (c.function == null || c.function.containsMatchIn(function))
        }
    }

    fun parse(text: String): List<Concept> =
        text.replace("\r\n", "\n").split(Regex("""^## """, RegexOption.MULTILINE)).drop(1).mapNotNull { section ->
            val id = section.substringBefore('\n').trim()
            val body = section.substringAfter('\n')
            val example = body.substringAfter("\nexample:\n", "").trimEnd()
            val fields = body.substringBefore("\nexample:\n").lines()
                .filter { ':' in it && !it.startsWith("#") }
                .associate { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            fun regex(key: String) = fields[key]?.let { Regex(it) }
            val c = Concept(
                id, regex("error"), regex("code"), regex("function"), fields["title"].orEmpty(), fields["ruby"].orEmpty(),
                fields["hint"].orEmpty(), fields["explain"].orEmpty(), fields["docs"], example,
            )
            c.takeIf { (it.error != null || it.code != null) && it.title.isNotEmpty() && it.hint.isNotEmpty() && it.explain.isNotEmpty() }
        }
}
