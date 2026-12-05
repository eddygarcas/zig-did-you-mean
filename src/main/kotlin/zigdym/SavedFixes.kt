package zigdym

import com.google.gson.Gson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The shape of a broken line: names become numbered blanks, so a fix learned for
 * `var intro: [100]u8 = .{"0" ** intro.len};` also fits the same mistake with other names.
 * Literals stay as they are: a fix for "0" says nothing about what "x" should become.
 */
class Pattern private constructor(val key: String, private val names: List<String>) {

    /** [replacement] with this line's names turned into blanks, to be filled in by [render] for another line. */
    fun template(replacement: String): String = tokens(replacement.trim()).joinToString("") { token ->
        val index = names.indexOf(token)
        if (index >= 0 && isName(token)) "$BLANK${index + 1}$BLANK" else token
    }

    /** Fills [template]'s blanks with this line's names; null if it needs a name this line lacks. */
    fun render(template: String): String? {
        var missing = false
        val code = BLANK_REF.replace(template) { names.getOrNull(it.groupValues[1].toInt() - 1) ?: run { missing = true; "" } }
        return code.takeUnless { missing }
    }

    companion object {
        private const val BLANK = '\u0000'
        private val BLANK_REF = Regex("$BLANK(\\d+)$BLANK")
        private val TOKEN = Regex(
            """\s+|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|@"(?:\\.|[^"\\])*"|@?[A-Za-z_]\w*""" +
                """|0[xob]\w+|\d[\d_]*(?:\.\d[\d_]*)?(?:[eE][+-]?\d+)?|.""",
        )
        private val QUOTED = Regex("'([^']*)'")
        private val KEYWORDS = setOf(
            "addrspace", "align", "allowzero", "and", "anyframe", "anytype", "asm", "break", "callconv", "catch",
            "comptime", "const", "continue", "defer", "else", "enum", "errdefer", "error", "export", "extern", "false",
            "fn", "for", "if", "inline", "linksection", "noalias", "noinline", "nosuspend", "null", "opaque", "or",
            "orelse", "packed", "pub", "resume", "return", "struct", "suspend", "switch", "test", "threadlocal", "true",
            "try", "undefined", "union", "unreachable", "var", "volatile", "while", "_",
        )

        /** [error] is part of the key, with the line's names blanked in it too: the same shape can fail in different ways. */
        fun of(error: String, line: String): Pattern {
            val names = mutableListOf<String>()
            val shape = tokens(line.trim()).filter { it.isNotBlank() }.joinToString(" ") { token ->
                if (!isName(token)) return@joinToString token
                if (token !in names) names += token
                "$" + (names.indexOf(token) + 1)
            }
            val message = QUOTED.replace(error) { quoted ->
                "'" + tokens(quoted.groupValues[1]).joinToString("") { t ->
                    names.indexOf(t).takeIf { it >= 0 && isName(t) }?.let { "$" + (it + 1) } ?: t
                } + "'"
            }
            return Pattern("$message\n$shape", names)
        }

        private fun tokens(text: String) = TOKEN.findAll(text).map { it.value }.toList()

        private fun isName(token: String) = (token[0].isLetter() || token[0] == '_') && token !in KEYWORDS
    }
}

data class SavedFix(val template: String, val reason: String)

/**
 * Fixes the compiler accepted, kept on disk so the same mistake is fixed again without the model,
 * and fixes the user rejected, so they are never suggested again.
 */
class FixStore(private val file: File) {
    private class Data(val fixes: LinkedHashMap<String, SavedFix> = LinkedHashMap(), val rejected: MutableSet<String> = LinkedHashSet())

    private val data: Data by lazy { load() }

    @Synchronized fun find(key: String): SavedFix? = data.fixes[key]

    @Synchronized fun isRejected(key: String, template: String) = "$key\n$template" in data.rejected

    @Synchronized fun save(key: String, fix: SavedFix) {
        if (isRejected(key, fix.template)) return
        data.fixes.remove(key) // re-insert so the newest are kept when trimming
        data.fixes[key] = fix
        while (data.fixes.size > MAX) data.fixes.remove(data.fixes.keys.first())
        write()
    }

    @Synchronized fun reject(key: String, template: String) {
        if (data.fixes[key]?.template == template) data.fixes.remove(key)
        data.rejected += "$key\n$template"
        while (data.rejected.size > MAX) data.rejected.remove(data.rejected.first())
        write()
    }

    @Synchronized fun clear() {
        data.fixes.clear()
        data.rejected.clear()
        write()
    }

    @get:Synchronized val size get() = data.fixes.size

    private fun load(): Data = try {
        if (!file.isFile) Data()
        else Gson().fromJson(file.readText(), Data::class.java)?.takeIf { it.fixes != null && it.rejected != null } ?: Data()
    } catch (_: Exception) {
        Data() // unreadable: start again rather than break suggestions
    }

    private fun write() {
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeText(Gson().toJson(data))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: IOException) {
            // Saving is only a speed-up; suggestions still work without it.
        }
    }

    private companion object {
        const val MAX = 2000
    }
}
