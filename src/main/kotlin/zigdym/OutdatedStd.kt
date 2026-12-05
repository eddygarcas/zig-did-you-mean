package zigdym

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * A copy of zig's lib folder in which every std declaration documented as "Deprecated" fails to
 * compile with its own doc comment as the message (prefixed with [MARK]). Type-checking against it
 * shows exactly where code uses something outdated, with the compiler resolving the names, so a
 * deprecated `DoublyLinkedList.pop` is found while `ArrayList.pop` is not.
 *
 * std still uses some deprecated declarations itself. When such a use lies on the path from the
 * user's code, [restore] puts the original line back, so the copy improves with each project it sees.
 */
class OutdatedStd(private val zig: String, private val home: File) {

    /** The patched lib folder, built on first use; null if this zig's lib can't be found or copied. */
    @Synchronized fun lib(): File? {
        val original = libDir() ?: return null
        val target = File(home, digest(zig + "\n" + original.path)).resolve("lib")
        if (File(target.parentFile, "ready").isFile) return target
        return try {
            build(original, target)
            File(target.parentFile, "ready").writeText(original.path)
            target
        } catch (_: IOException) {
            null // e.g. no permission to create links: everything else still works
        }
    }

    /** True once [lib] can return without building. */
    fun isReady(): Boolean {
        val original = libDir() ?: return false
        return File(File(home, digest(zig + "\n" + original.path)), "ready").isFile
    }

    /** Puts back the original text of [line] (1-based) in [file], a file inside [lib]. */
    @Synchronized fun restore(lib: File, file: File, line: Int) {
        val original = libDir() ?: return
        val relative = file.absoluteFile.relativeTo(lib.absoluteFile)
        val source = File(original, relative.path).takeIf { it.isFile } ?: return
        val lines = file.readText().split("\n").toMutableList()
        val originalLines = source.readText().split("\n")
        if (line - 1 !in lines.indices || line - 1 !in originalLines.indices) return
        lines[line - 1] = originalLines[line - 1]
        file.writeText(lines.joinToString("\n"))
    }

    @Volatile private var cachedLibDir: File? = null

    private fun libDir(): File? {
        cachedLibDir?.let { return it }
        val env = run("", "env") ?: return null
        val path = LIB_DIR.find(env)?.groupValues?.get(1)?.replace("\\\\", "\\") ?: return null
        return File(path).takeIf { File(it, "std/std.zig").isFile }?.also { cachedLibDir = it }
    }

    private fun build(original: File, target: File) {
        val temp = Files.createTempDirectory(home.apply { mkdirs() }.toPath(), "building")
        try {
            val lib = temp.resolve("lib")
            Files.createDirectories(lib)
            original.listFiles().orEmpty().filter { it.name != "std" }.forEach {
                Files.createSymbolicLink(lib.resolve(it.name), it.toPath())
            }
            copy(original.toPath().resolve("std"), lib.resolve("std"))
            Files.walk(lib.resolve("std")).use { paths ->
                paths.filter { it.toString().endsWith(".zig") }.forEach(::patch)
            }
            target.parentFile.mkdirs()
            Files.move(lib, target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.walk(temp).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun copy(from: Path, to: Path) {
        Files.walk(from).use { paths ->
            paths.forEach { Files.copy(it, to.resolve(from.relativize(it).toString())) }
        }
    }

    /** Makes each deprecated `pub const` or `pub fn` in [path] fail when used, unless that would break the file. */
    private fun patch(path: Path) {
        var lines = Files.readAllLines(path)
        var changed = false
        var i = 0
        while (i < lines.size) {
            if (!DOC.matches(lines[i])) { i++; continue }
            var j = i
            while (j < lines.size && DOC.matches(lines[j])) j++
            val doc = lines.subList(i, j).joinToString(" ") { it.trim().removePrefix("///").trim() }.trim()
            if (j < lines.size && DEPRECATED.containsMatchIn(doc)) {
                val error = "@compileError(\"$MARK${doc.replace("\\", "\\\\").replace("\"", "\\\"")}\")"
                val trial = lines.toMutableList()
                val constant = CONST.find(lines[j])
                var ok = false
                if (constant != null) {
                    trial[j] = constant.groupValues[1] + "$error;"
                    ok = true
                } else if (FN.containsMatchIn(lines[j])) {
                    // `if (true)` keeps the rest of the body from being "unreachable code".
                    val open = (j until lines.size).firstOrNull { lines[it].trimEnd().endsWith("{") }
                    if (open != null) {
                        trial[open] = lines[open] + " if (true) $error;"
                        ok = true
                    }
                }
                if (ok && run(trial.joinToString("\n"), "ast-check") == "") {
                    lines = trial
                    changed = true
                }
            }
            i = j + 1
        }
        if (changed) Files.write(path, lines)
    }

    /** Output on stderr, "" if the command succeeded, null if it couldn't run. */
    private fun run(stdin: String, vararg args: String): String? = try {
        val process = ProcessBuilder(zig, *args).redirectErrorStream(true).start()
        runCatching { process.outputStream.use { it.write(stdin.toByteArray()) } }
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(20, TimeUnit.SECONDS)) process.destroyForcibly()
        if (args.first() == "env") output else if (process.exitValue() == 0) "" else output
    } catch (_: Exception) {
        null
    }

    companion object {
        const val MARK = "zigdym-deprecated: "
        private val DOC = Regex("""\s*///.*""")
        private val DEPRECATED = Regex("""(?i)(^|[.;]\s)deprecated\b""")
        private val CONST = Regex("""^(\s*pub const \w+(?:\s*:[^=]+)?\s*=\s*).*;\s*$""")
        private val FN = Regex("""^\s*pub (?:inline )?fn \w+\(""")
        private val LIB_DIR = Regex("""\.lib_dir = "((?:\\.|[^"\\])*)"""")

        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
    }
}
