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
class OutdatedStd(private val zig: String, private val home: File, private val onFailure: (String) -> Unit = {}) {

    /**
     * The patched lib folder for the zig that runs in [workDir] (version managers pick it per project),
     * built on first use; null if its lib can't be found or copied.
     */
    @Synchronized fun lib(workDir: File? = null): File? {
        ready(workDir)?.let { return it }
        val env = env(workDir) ?: return null
        val target = target(env)
        if (target.path in failed) return null
        return try {
            build(env, target)
            File(target.parentFile, "ready").writeText(env.lib.path)
            target
        } catch (e: Exception) {
            // Don't try again in this session; everything else still works without it.
            failed += target.path
            onFailure("Couldn't prepare the outdated-code check for ${env.lib}: $e")
            null
        }
    }

    /** The patched lib folder if it is already built. */
    fun ready(workDir: File? = null): File? {
        val target = target(env(workDir) ?: return null)
        return target.takeIf { File(it.parentFile, "ready").isFile }
    }

    /** Puts back the original text of [line] (1-based) in [file], a file inside [lib]. */
    @Synchronized fun restore(lib: File, file: File, line: Int) {
        val original = File(lib.parentFile, "ready").takeIf { it.isFile }?.readText()?.let(::File) ?: return
        val relative = file.absoluteFile.relativeTo(lib.absoluteFile)
        val source = File(original, relative.path).takeIf { it.isFile } ?: return
        val lines = file.readText().split("\n").toMutableList()
        val originalLines = source.readText().split("\n")
        if (line - 1 !in lines.indices || line - 1 !in originalLines.indices) return
        lines[line - 1] = originalLines[line - 1]
        file.writeText(lines.joinToString("\n"))
    }

    /** The zig binary and lib folder used in a directory, as `zig env` reports them there. */
    private class Env(val exe: String, val lib: File)

    private val envs = java.util.concurrent.ConcurrentHashMap<String, Env>()
    private val failed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun env(workDir: File?): Env? {
        val dir = (workDir ?: File("")).absoluteFile
        envs[dir.path]?.let { return it }
        val output = run(dir, zig, "", "env") ?: return null
        // zig prints paths below its working directory as relative paths.
        fun absolute(path: String) = File(path.replace("\\\\", "\\")).let { if (it.isAbsolute) it else File(dir, it.path) }
            .toPath().normalize().toFile()
        val lib = LIB_DIR.find(output)?.groupValues?.get(1)?.let(::absolute) ?: return null
        if (!File(lib, "std/std.zig").isFile) return null
        // The real binary, not a version manager's shim: much faster for the many checks while building.
        val exe = ZIG_EXE.find(output)?.groupValues?.get(1)?.let(::absolute)?.takeIf { it.canExecute() }?.path ?: zig
        return Env(exe, lib).also { envs[dir.path] = it }
    }

    private fun target(env: Env) = File(home, digest(env.lib.path)).resolve("lib")

    private fun build(env: Env, target: File) {
        val original = env.lib
        val temp = Files.createTempDirectory(home.apply { mkdirs() }.toPath(), "building")
        try {
            val lib = temp.resolve("lib")
            Files.createDirectories(lib)
            original.listFiles().orEmpty().filter { it.name != "std" }.forEach {
                Files.createSymbolicLink(lib.resolve(it.name), it.toPath())
            }
            copy(original.toPath().resolve("std"), lib.resolve("std"))
            Files.walk(lib.resolve("std")).use { paths ->
                paths.filter { it.toString().endsWith(".zig") }.forEach { patch(it, env.exe) }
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
    private fun patch(path: Path, exe: String) {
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
                if (ok && run(null, exe, trial.joinToString("\n"), "ast-check") == "") {
                    lines = trial
                    changed = true
                }
            }
            i = j + 1
        }
        if (changed) Files.write(path, lines)
    }

    /** Output on stderr, "" if the command succeeded, null if it couldn't run. */
    private fun run(dir: File?, exe: String, stdin: String, vararg args: String): String? = try {
        val process = ProcessBuilder(exe, *args).directory(dir).redirectErrorStream(true).start()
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
        private val ZIG_EXE = Regex("""\.zig_exe = "((?:\\.|[^"\\])*)"""")

        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
    }
}
