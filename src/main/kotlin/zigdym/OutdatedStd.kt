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
 * std still uses some deprecated declarations itself. Each one has an unmarked twin in the copy
 * (`zigdym_orig_<name>`), and when such a use lies on the path from the user's code, [redirect] points
 * that use in std at the twin. The user's own uses stay marked, in every project that shares the copy.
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

    /** A place in a file: 1-based [line] and [column], as zig prints them. */
    data class Place(val file: File, val line: Int, val column: Int)

    /**
     * std itself uses the deprecated declaration marked at [declaration] (a file inside [lib], the copy): the
     * first of [uses] that names it is pointed at the declaration's twin instead. Only if none does
     * (the name isn't on the line zig shows) is the declaration unmarked, for every project.
     */
    @Synchronized fun redirect(lib: File, declaration: Place, uses: List<Place>) {
        // Only the copied std is ours to change: other folders of the copy link to zig's own, and other
        // places zig reports may be the user's files (linked from the project mirror).
        val std = runCatching { File(lib, "std").toPath().toRealPath() }.getOrNull() ?: return
        fun ours(file: File) = file.isFile && !Files.isSymbolicLink(file.toPath()) &&
            runCatching { file.toPath().toRealPath().startsWith(std) && file.toPath().toAbsolutePath().normalize().startsWith(lib.toPath().toAbsolutePath().normalize()) }.getOrDefault(false)
        if (!ours(declaration.file)) return
        val declLines = declaration.file.readText().split("\n").toMutableList()
        if (declaration.line - 1 !in declLines.indices) return
        val name = (declaration.line - 1 downTo 0).firstNotNullOfOrNull { NAMED.find(declLines[it])?.groupValues?.get(1) }
        val hasTwin = name != null && Regex("""\b(fn|const)\s+$TWIN${Regex.escape(name)}\b""").containsMatchIn(declLines.joinToString("\n"))
        if (hasTwin) {
            for (use in uses) {
                if (!ours(use.file)) continue
                val lines = use.file.readText().split("\n").toMutableList()
                if (use.line - 1 !in lines.indices) continue
                val line = lines[use.line - 1]
                val match = Regex("""(?<![\w@])${Regex.escape(name!!)}\b""").findAll(line)
                    .minByOrNull { Math.abs(it.range.first - (use.column - 1)) } ?: continue
                lines[use.line - 1] = line.replaceRange(match.range, TWIN + name)
                use.file.writeText(lines.joinToString("\n"))
                return
            }
        }
        // Unmark it: the function's check goes, the constant gets its twin's value.
        val line = declLines[declaration.line - 1]
        declLines[declaration.line - 1] = line.replace(Regex(""" if \(true\) ${MARKER.pattern};"""), "")
            .replace(MARKER) { TWIN + name } // only a constant's value is still marked here
        if (name == null || declLines[declaration.line - 1] == line) return
        declaration.file.writeText(declLines.joinToString("\n"))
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

    private fun target(env: Env) = File(home, FORMAT).resolve(digest(env.lib.path)).resolve("lib")

    private fun build(env: Env, target: File) {
        // Copies in an older format would be used no more; they hold no links outside themselves to follow.
        home.listFiles().orEmpty().filter { it.name != FORMAT }.forEach { old ->
            Files.walk(old.toPath()).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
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

    /**
     * Makes each deprecated `pub const` or `pub fn` in [path] fail when used, unless that would break the file,
     * and adds an unmarked twin right after it for std's own uses ([redirect]).
     */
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
                val name = NAMED.find(lines[j])?.groupValues?.get(1)
                var next = j + 1
                if (constant != null && name != null) {
                    trial[j] = constant.groupValues[1] + "$error;"
                    trial.add(j + 1, twin(lines[j], name))
                    next = j + 2
                } else if (FN.containsMatchIn(lines[j]) && name != null) {
                    // `if (true)` keeps the rest of the body from being "unreachable code".
                    val open = (j until lines.size).firstOrNull { lines[it].trimEnd().endsWith("{") }
                    val end = Functions.bodyEnd(lines, j)
                    if (open != null && end != null && end >= open) {
                        trial[open] = lines[open] + " if (true) $error;"
                        val copy = lines.subList(j, end + 1).toMutableList().also { it[0] = twin(it[0], name) }
                        trial.addAll(end + 1, copy)
                        next = end + 1 + copy.size
                    }
                }
                if (next > j + 1 && run(null, exe, trial.joinToString("\n"), "ast-check") == "") {
                    lines = trial
                    changed = true
                    i = next
                    continue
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

    /** [line] declaring [name], declaring its twin instead. */
    private fun twin(line: String, name: String) = line.replaceFirst(Regex("""\b(fn|const)\s+${Regex.escape(name)}\b"""), "$1 $TWIN$name")

    companion object {
        const val MARK = "zigdym-deprecated: "
        /** The prefix of an unmarked twin's name. */
        const val TWIN = "zigdym_orig_"
        /** Bumped when copies are made differently, so older ones are rebuilt. */
        private const val FORMAT = "v2"
        private val MARKER = Regex("""@compileError\("${Regex.escape(MARK)}(?:\\.|[^"\\])*"\)""")
        private val NAMED = Regex("""^\s*pub\s+(?:inline\s+)?(?:fn|const)\s+(\w+)""")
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
