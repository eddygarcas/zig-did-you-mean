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

    /**
     * The idea a model picks for [error] when no pattern found one: only an id from [concepts], or null for
     * none. A wrong idea teaches something wrong, so the model is told to answer none when in doubt.
     */
    fun pick(error: ZigError, lines: List<String>, ollama: Ollama, concepts: List<Concept> = all): Concept? {
        if (!canPick(error)) return null
        val ideas = concepts.distinctBy { it.title }
        val list = ideas.joinToString("\n") { "- ${it.id}: ${it.title}. ${it.explain.take(140)}" }
        val messages = listOf(
            mapOf("role" to "system", "content" to PICK_SYSTEM),
            mapOf("role" to "user", "content" to "Compiler error:\n" + (listOf(error.message) + error.hints).joinToString("\n") +
                "\n\nCode (the line with the error is marked >>):\n" + Suggester.excerpt(lines, error.line) + "\n\nIdeas:\n" + list),
        )
        val schema = mapOf(
            "type" to "object",
            "properties" to mapOf("idea" to mapOf("type" to "string", "enum" to ideas.map { it.id } + NONE)),
            "required" to listOf("idea"),
        )
        val answer = ollama.chat(messages, schema, temperature = 0.0, maxTokens = 40)
        val id = runCatching { com.google.gson.JsonParser.parseString(answer).asJsonObject["idea"].asString }.getOrNull()
        val chosen = ideas.firstOrNull { it.id == id } ?: return null
        return chosen.takeIf { fits(error, lines, it, ollama) }
    }

    /** A second, narrower question: would following [concept]'s explanation fix this exact mistake? */
    private fun fits(error: ZigError, lines: List<String>, concept: Concept, ollama: Ollama): Boolean {
        val messages = listOf(
            mapOf("role" to "system", "content" to FITS_SYSTEM),
            mapOf("role" to "user", "content" to "Compiler error:\n" + error.message +
                "\n\nCode (the line with the error is marked >>):\n" + Suggester.excerpt(lines, error.line) +
                "\n\nExplanation:\n" + concept.title + ". " + concept.explain),
        )
        val schema = mapOf("type" to "object", "properties" to mapOf("fits" to mapOf("type" to "boolean")), "required" to listOf("fits"))
        val answer = ollama.chat(messages, schema, temperature = 0.0, maxTokens = 20)
        return runCatching { com.google.gson.JsonParser.parseString(answer).asJsonObject["fits"].asBoolean }.getOrDefault(false)
    }

    /**
     * An unused parameter is only a symptom: the code that should use it is elsewhere in the function, and
     * the model tends to answer with the idea of unused names, which doesn't help there.
     */
    fun canPick(error: ZigError) = error.message != "unused function parameter"

    private const val NONE = "none"
    private val PICK_SYSTEM = """
        You help someone who knows Ruby and is learning Zig. Given a Zig compile error and the code, pick the
        one idea from the list that explains this exact mistake, so the learner can be taught it. Answer
        "none" if no idea in the list explains it: an idea that doesn't fit teaches the learner something
        wrong, so when in doubt, answer "none". Names the standard library renamed or removed (an error that
        it has no member of that name) aren't in the list: answer "none" for those. Answer as JSON:
        {"idea": "<id or none>"}.
    """.trimIndent()
    private val FITS_SYSTEM = """
        Someone learning Zig made the mistake below. Would doing what the explanation says fix this exact
        error on the marked line? Answer true only if the explanation is about this mistake and following it
        fixes it; answer false if it is about something else, or only partly related. Answer as JSON:
        {"fits": true or false}.
    """.trimIndent()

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
