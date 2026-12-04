package zigdym

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** [line] is 1-based, as printed by zig. [hints] are the compiler's notes, e.g. "consider using 'const'". */
data class ZigError(val line: Int, val message: String, val hints: List<String> = emptyList())

/** The compiler stops at the first stage that fails, so errors of a later stage are hidden until then. */
enum class Stage { PARSE, AST, TYPES, CLEAN }

data class CheckResult(val stage: Stage, val errors: List<ZigError>)

/** [file] is where the checked source lives on disk, if anywhere; its own content there is ignored. */
class ZigCompiler(private val zig: String, private val file: File? = null) {

    fun version(): String = run("", "version", capture = ProcessBuilder::redirectOutput).trim()

    fun check(source: String): CheckResult {
        errors(run(source, "fmt", "--stdin")).ifNotEmpty { return CheckResult(Stage.PARSE, it) }
        errors(run(source, "ast-check")).ifNotEmpty { return CheckResult(Stage.AST, it) }
        errors(typeCheck(source)).ifNotEmpty { return CheckResult(Stage.TYPES, it) }
        return CheckResult(Stage.CLEAN, emptyList())
    }

    /**
     * True if replacing [line] (which read [original]) turned [before] into [after] without breaking anything.
     * Errors elsewhere are fine if they were already there, or were hidden by the old error and
     * don't mention a name from the replaced line (that would mean the fix renamed or dropped it).
     */
    fun isFixed(before: CheckResult, after: CheckResult, line: Int, original: String): Boolean {
        if (after.stage < before.stage || after.errors.any { it.line == line }) return false
        val names = Regex("""[A-Za-z_]\w*""").findAll(original).map { "'${it.value}'" }.toSet()
        return (after.errors - before.errors.toSet()).all { error ->
            after.stage > before.stage && names.none { it in error.message }
        }
    }

    /**
     * Type-checks the unsaved [source] among its project's other files: a temp folder mirrors the project
     * with symlinks, except for this one file. Nothing is written to the project itself.
     */
    private fun typeCheck(source: String): String {
        val root = file?.let { f -> generateSequence(f.parentFile) { it.parentFile }.firstOrNull { File(it, "build.zig").exists() } ?: f.parentFile }
        val path = if (root == null) "check.zig" else file.relativeTo(root).invariantSeparatorsPath
        val temp = Files.createTempDirectory("zigdym")
        try {
            val target = temp.resolve("p/$path")
            Files.createDirectories(target.parent)
            if (root != null) mirror(root.toPath(), temp.resolve("p"), path.split("/"))
            Files.writeString(target, source)
            // Zig only analyses code that is referenced, so reference every public declaration.
            val main = temp.resolve("root.zig")
            Files.writeString(main, "test { @import(\"std\").testing.refAllDecls(@import(\"p/$path\")); }\n")
            val output = run(
                "", "test", "-fno-emit-bin", "--test-no-exec", "-freference-trace=10",
                "--cache-dir", temp.resolve("cache").toString(), main.toString(),
            )
            // Packages from build.zig.zon aren't known here, so errors could be false alarms.
            if (UNRESOLVED.containsMatchIn(output)) return ""
            return output.replace('\\', '/').replace("${temp.fileName}/p/$path:", "$OWN:")
        } catch (_: IOException) {
            return "" // e.g. Windows without permission to create symlinks: syntax checks still work
        } finally {
            deleteWithoutFollowingLinks(temp)
        }
    }

    /** Links every entry next to the folders and file on [path], which are left out. */
    private fun mirror(from: Path, to: Path, path: List<String>) {
        Files.createDirectories(to)
        Files.list(from).use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (name != path.first()) Files.createSymbolicLink(to.resolve(name), entry)
            }
        }
        if (path.size > 1) mirror(from.resolve(path.first()), to.resolve(path.first()), path.drop(1))
    }

    /** Files.walk does not follow links, unlike File.deleteRecursively, which would delete the user's project. */
    private fun deleteWithoutFollowingLinks(dir: Path) {
        Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private fun run(
        stdin: String,
        vararg args: String,
        capture: ProcessBuilder.(File) -> ProcessBuilder = ProcessBuilder::redirectError,
    ): String {
        val output = File.createTempFile("zigdym", ".out")
        try {
            val process = ProcessBuilder(zig, *args)
                .directory(file?.parentFile) // version managers pick the project's zig
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .capture(output)
                .start()
            // zig may exit before reading everything; that is not an error for us.
            runCatching { process.outputStream.use { it.write(stdin.toByteArray()) } }
            if (!process.waitFor(20, TimeUnit.SECONDS)) process.destroyForcibly()
            return output.readText()
        } finally {
            output.delete()
        }
    }

    /** Errors reported inside std (e.g. bad print arguments) are traced back to the line that caused them. */
    private fun errors(output: String): List<ZigError> {
        val found = mutableListOf<ZigError>()
        var elsewhere: String? = null
        for (text in output.lineSequence()) {
            val ownLine = OWN_LINE.find(text)?.groupValues?.get(1)?.toInt()
            val message = text.substringAfter(": error: ", "")
            val hint = text.substringAfter(": note: ", "")
            if (message.isNotEmpty()) {
                elsewhere = message.takeIf { ownLine == null && "/std/" in text.substringBefore(": error: ") }
                if (ownLine != null) found += ZigError(ownLine, message)
            } else if (hint.isNotEmpty()) {
                if (elsewhere == null && found.isNotEmpty()) found[found.lastIndex] = found.last().let { it.copy(hints = it.hints + hint) }
            } else if (ownLine != null && elsewhere != null) {
                found += ZigError(ownLine, elsewhere)
                elsewhere = null
            }
        }
        return found
    }

    private inline fun <T> List<T>.ifNotEmpty(block: (List<T>) -> Unit) {
        if (isNotEmpty()) block(this)
    }

    private companion object {
        const val OWN = "<stdin>"
        val OWN_LINE = Regex("""<stdin>:(\d+):\d+""")
        val UNRESOLVED = Regex("no module named|unable to load|outside module path")
    }
}
