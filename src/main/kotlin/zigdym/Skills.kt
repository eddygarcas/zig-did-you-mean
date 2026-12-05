package zigdym

import java.io.File

/**
 * A short guide for the model about one kind of mistake, added to a prompt only when [trigger] matches
 * the error or the code: the model's context is small, so guides that don't apply are left out.
 *
 * A skill is a Markdown file:
 * ```
 * ---
 * when: has no member named 'min'|std\.math\.min
 * ---
 * std.math.min was replaced by the builtin @min(a, b). ...
 * ```
 */
class Skill(val name: String, val trigger: Regex, val body: String)

object Skills {
    /** Where a project keeps its own skills, which come before the plugin's. */
    const val PROJECT_FOLDER = ".zig-did-you-mean/skills"
    private const val MAX_SKILLS = 3
    private const val MAX_CHARS = 1600

    /** The skills that come with the plugin, listed in /skills/index.txt. */
    val builtIn: List<Skill> by lazy {
        val index = Skills::class.java.getResource("/skills/index.txt")?.readText().orEmpty()
        index.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { name ->
            Skills::class.java.getResource("/skills/$name.md")?.readText()?.let { parse(name, it) }
        }
    }

    /** Skills the user wrote: every `.md` file in [dir]. Read each time, so edits apply at once. */
    fun fromFolder(dir: File?): List<Skill> =
        dir?.listFiles { f -> f.isFile && f.extension == "md" }.orEmpty().sortedBy { it.name }
            .mapNotNull { file -> runCatching { parse(file.nameWithoutExtension, file.readText()) }.getOrNull() }

    /** null if [text] has no `when:` line, or its pattern isn't a valid regular expression. */
    fun parse(name: String, text: String): Skill? {
        val match = FRONT.find(text.replace("\r\n", "\n")) ?: return null
        val header = match.groupValues[1]
        val pattern = header.lines().firstOrNull { it.trim().startsWith("when:") }?.substringAfter("when:")?.trim() ?: return null
        val trigger = runCatching { Regex(pattern) }.getOrNull() ?: return null
        val body = text.replace("\r\n", "\n").substring(match.range.last + 1).trim()
        return if (body.isEmpty()) null else Skill(name, trigger, body)
    }

    /**
     * The skills for a problem described by [text] (the error, its notes and the code), the user's first:
     * those that match most often lead, within a size the model's context can take.
     */
    fun select(skills: List<Skill>, text: String): List<Skill> {
        val chosen = mutableListOf<Skill>()
        var size = 0
        for (skill in skills.map { it to it.trigger.findAll(text).count() }.filter { it.second > 0 }
            .sortedByDescending { it.second }.map { it.first }) {
            if (chosen.size == MAX_SKILLS || size + skill.body.length > MAX_CHARS) continue
            chosen += skill
            size += skill.body.length
        }
        return chosen
    }

    /** The prompt text for [skills], or "" for none. */
    fun prompt(skills: List<Skill>): String =
        if (skills.isEmpty()) "" else "\n\nNotes for this kind of mistake:\n" + skills.joinToString("\n\n") { it.body }

    private val FRONT = Regex("""\A---\n(.*?)\n---\n""", RegexOption.DOT_MATCHES_ALL)
}
