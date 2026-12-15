package zigdym

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** [line] is 1-based, as printed by zig. [hints] are the compiler's notes, e.g. "consider using 'const'". */
data class ZigError(val line: Int, val message: String, val hints: List<String> = emptyList()) {
    /** Where on the line zig points, from 1; 0 if unknown. Not part of equality: an edit moves it. */
    var column: Int = 0
}

/**
 * The compiler stops at the first stage that fails, so errors of a later stage are hidden until then.
 * OUTDATED code compiles, but uses std declarations documented as deprecated.
 */
enum class Stage { PARSE, AST, TYPES, OUTDATED, CLEAN }

data class CheckResult(val stage: Stage, val errors: List<ZigError>)

data class TestRun(val passed: Boolean, val failures: String)

private const val STRING_DIFF_LINES = 16
private val CHECK_CALL = linkedMapOf(
    "expectEqualStrings" to "zdymEqualStrings",
    "expectEqual" to "zdymEqual",
    "expect" to "zdymExpect",
)
private val TESTING_ALIAS = Regex("""\bconst\s+([A-Za-z_]\w*)\s*=\s*(?:std|@import\("std"\))\.testing\s*;""")
private val CHECK_RESULT = Regex("""(?m)^(?:.*?)zdym (\d+) (ok|got) (.*)$""")
private val CHECK_HELPERS = """

fn zdymEqual(src: @import("std").builtin.SourceLocation, expected: anytype, actual: anytype) !void {
    const ok = @import("std").meta.eql(@as(@TypeOf(actual), expected), actual);
    @import("std").debug.print("zdym {d} {s} {any}\n", .{ src.line, if (ok) "ok" else "got", actual });
}
fn zdymEqualStrings(src: @import("std").builtin.SourceLocation, expected: []const u8, actual: []const u8) !void {
    const ok = @import("std").mem.eql(u8, expected, actual);
    @import("std").debug.print("zdym {d} {s} \"{f}\"\n", .{ src.line, if (ok) "ok" else "got", @import("std").zig.fmtString(actual) });
}
fn zdymExpect(src: @import("std").builtin.SourceLocation, ok: bool) !void {
    @import("std").debug.print("zdym {d} {s} false\n", .{ src.line, if (ok) "ok" else "got" });
}
"""
private val ALL_PASSED = Regex("""All (\d+) tests passed""")
private val FAILURE_LINE = listOf("...FAIL", "...expected", "expected ", "error:", "panic:", "leaked", "FAIL (")

/**
 * [file] is where the checked source lives on disk, if anywhere; its own content there is ignored.
 * With [outdated], code that compiles is also checked for deprecated std declarations.
 */
class ZigCompiler(private val zig: String, private val file: File? = null, private val outdated: OutdatedStd? = null) {

    fun version(): String = run("", "version", capture = ProcessBuilder::redirectOutput).trim()

    /** The standard library of the zig that runs here (version managers pick it per project). */
    val stdApi: StdApi? by lazy { libDir?.let { File(it, "std") }?.takeIf { it.isDirectory }?.let(::StdApi) }

    /** Who this compiler is, for remembering what it said: the zig and the file it checks. */
    val key: String get() = zig + "\u0000" + file?.path.orEmpty()

    /** zig's lib folder (the language reference is in its sibling doc folder). */
    internal val libDir: File? by lazy {
        val dir = file?.parentFile ?: File("").absoluteFile
        val output = run("", "env", capture = ProcessBuilder::redirectOutput)
        Regex("""\.lib_dir = "((?:\\.|[^"\\])*)"""").find(output)?.groupValues?.get(1)?.replace("\\\\", "\\")
            ?.let { File(it).let { f -> if (f.isAbsolute) f else File(dir, f.path) } }
    }

    /**
     * The Zig language reference for this zig: the copy that comes with it, else the website's for its
     * version. Remembered per zig, as asking zig takes a moment.
     */
    val langref: String? get() = LANGREF.computeIfAbsent(zig + "\n" + file?.parentFile) {
        val local = libDir?.parentFile?.let { File(it, "doc/langref.html") }?.takeIf { it.isFile }
        java.util.Optional.ofNullable(local?.toURI()?.toString()
            ?: runCatching { version() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { "https://ziglang.org/documentation/$it/" })
    }.orElse(null)

    /** [code] as `zig fmt` lays it out, or null if it doesn't parse. */
    fun format(code: String): String? = run(code, "fmt", "--stdin", capture = ProcessBuilder::redirectOutput).ifBlank { null }

    fun check(source: String): CheckResult {
        errors(run(source, "fmt", "--stdin")).ifNotEmpty { return CheckResult(Stage.PARSE, it) }
        errors(run(source, "ast-check")).ifNotEmpty { return CheckResult(Stage.AST, it) }
        val lib = outdated?.lib(file?.parentFile)
        if (lib != null) {
            val (old, types) = errors(typeCheck(source, lib)).partition { it.message.startsWith(OutdatedStd.MARK) }
            // Type errors are confirmed with the real std, in case the copy caused them.
            if (types.isEmpty()) {
                if (old.isEmpty()) return CheckResult(Stage.CLEAN, emptyList())
                return CheckResult(Stage.OUTDATED, old.map { it.copy(message = it.message.removePrefix(OutdatedStd.MARK)) })
            }
        }
        errors(typeCheck(source)).ifNotEmpty { return CheckResult(Stage.TYPES, it) }
        return CheckResult(Stage.CLEAN, emptyList())
    }

    /**
     * True if replacing [line] (which read [original]) turned [before] into [after] without breaking anything.
     * Errors elsewhere are fine if they were already there, or were hidden by the old error, unless they
     * are the kind a fix causes by renaming or dropping a name from the replaced line, such as
     * "use of undeclared identifier 'x'". A hidden mistake that merely mentions the name, like a
     * variable shadowing a parameter of the same name, doesn't count against the fix.
     */
    fun isFixed(before: CheckResult, after: CheckResult, line: Int, original: String, fixed: String? = null): Boolean {
        if (after.stage < before.stage || after.errors.any { it.line == line }) return false
        val names = Regex("""[A-Za-z_]\w*""").findAll(original).map { "'${it.value}'" }.toSet()
        // The function or block the line is in: a syntax error there is the fix's own leftover
        // (`return match n {` made an `if`, with the old arms still below).
        val scope = fixed?.let { scope(it.split("\n"), line) }
        return (after.errors - before.errors.toSet()).all { error ->
            // zig fmt reports only the first syntax error, so syntax errors further down were hidden too.
            val wasHidden = after.stage > before.stage ||
                (after.stage == Stage.PARSE && error.line > line && (scope == null || error.line !in scope))
            wasHidden && (names.none { it in error.message } || !CAUSED_BY_FIX.containsMatchIn(error.message))
        }
    }

    /** Lines (1-based) of the function holding [line], and of a block that opens on it. */
    private fun scope(lines: List<String>, line: Int): IntRange? {
        val function = Functions.find(lines).firstOrNull { line in it.start..it.end }?.let { it.start..it.end }
        val block = Functions.bodyEnd(lines, line - 1)?.let { line..(it + 1) }
        val ranges = listOfNotNull(function, block)
        return if (ranges.isEmpty()) null else ranges.minOf { it.first }..ranges.maxOf { it.last }
    }

    /**
     * True if rewriting the function on lines [start]..[oldEnd] (now [start]..[newEnd]) fixed [before]:
     * no error is left in it, and no error appears elsewhere that wasn't there before, unless it was
     * hidden by a stage that now passes.
     */
    fun isFunctionFixed(before: CheckResult, after: CheckResult, start: Int, oldEnd: Int, newEnd: Int): Boolean {
        if (after.stage < before.stage || after.errors.any { it.line in start..newEnd }) return false
        if (after.stage > before.stage) return true
        val shift = newEnd - oldEnd
        val old = before.errors.filter { it.line !in start..oldEnd }.map { if (it.line > oldEnd) it.copy(line = it.line + shift) else it }
        return after.errors.all { it in old }
    }

    /**
     * True if zig analyses [line] (1-based) of [source]: zig skips code nothing uses, and a rewrite there
     * would "compile" without being checked at all. A statement that fails to compile is put right before
     * the line; it only fails if that spot is analysed (and is a statement, inside a function body).
     */
    fun analyses(source: String, line: Int): Boolean {
        val lines = source.split("\n").toMutableList()
        lines.add(line - 1, lines[line - 1].takeWhile { it.isWhitespace() } + "if (true) @compileError(\"$PROBE\");")
        return check(lines.joinToString("\n")).errors.any { it.message == PROBE }
    }

    /**
     * False only if zig surely skips [line] of [source], whose check is [base]: the probe went in and
     * nothing reacted. Where a statement can't go (a switch arm, before @branchHint) it can't tell: true.
     */
    fun mayAnalyse(source: String, line: Int, base: CheckResult): Boolean {
        val lines = source.split("\n").toMutableList()
        lines.add(line - 1, lines[line - 1].takeWhile { it.isWhitespace() } + "if (true) @compileError(\"$PROBE\");")
        val probed = check(lines.joinToString("\n"))
        return probed.errors.any { it.message == PROBE } || probed.stage < base.stage
    }

    /** True if a rewrite of working code left it working: no new errors (or outdated uses) appeared. */
    fun keepsWorking(before: CheckResult, after: CheckResult): Boolean =
        after.stage >= before.stage && after.errors.all { it in before.errors }

    /**
     * Type-checks the unsaved [source] among its project's other files: a temp folder mirrors the project
     * with symlinks, except for this one file. Nothing is written to the project itself.
     */
    private fun typeCheck(source: String, lib: File? = null): String {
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
            val args = listOf("test", "-fno-emit-bin", "--test-no-exec", "--cache-dir", temp.resolve("cache").toString())
            repeat(RESTORE_ROUNDS) {
                val output = if (lib == null) {
                    run("", *(args + listOf("-freference-trace=10", main.toString())).toTypedArray())
                } else {
                    // A long trace shows whether a deprecated use inside std lies on the path from the user's code.
                    run("", *(args + listOf("-freference-trace=40", "--zig-lib-dir", lib.path, main.toString())).toTypedArray())
                }
                // Packages from build.zig.zon aren't known here, so errors could be false alarms.
                if (UNRESOLVED.containsMatchIn(output)) return ""
                val own = output.replace('\\', '/').replace("${temp.fileName}/p/$path:", "$OWN:")
                if (lib == null) return own
                val (kept, restored) = deprecations(own, lib.absoluteFile, temp.resolve("p"))
                if (!restored) return kept
            }
            return "" // std kept needing repairs: report nothing rather than something wrong
        } catch (_: IOException) {
            return "" // e.g. Windows without permission to create symlinks: syntax checks still work
        } finally {
            deleteWithoutFollowingLinks(temp)
        }
    }

    /**
     * Runs the tests named [names] of [source] (this file's text, maybe not saved), with the project's other
     * files beside it. Passed only if at least one test ran and all passed; otherwise what zig printed
     * about the failures. A test that doesn't finish in time fails.
     */
    fun runTests(source: String, names: List<String>): TestRun {
        val root = file?.let { f -> generateSequence(f.parentFile) { it.parentFile }.firstOrNull { File(it, "build.zig").exists() } ?: f.parentFile }
        val path = if (root == null) "check.zig" else file.relativeTo(root).invariantSeparatorsPath
        val temp = Files.createTempDirectory("zigdym")
        try {
            val target = temp.resolve("p/$path")
            Files.createDirectories(target.parent)
            if (root != null) mirror(root.toPath(), temp.resolve("p"), path.split("/"))
            Files.writeString(target, source)
            val cache = File(System.getProperty("java.io.tmpdir"), "zigdym-test-cache").path // std's test runner, built once
            val output = run("", "test", target.toString(), "--cache-dir", cache, *names.flatMap { listOf("--test-filter", it) }.toTypedArray())
            val passed = ALL_PASSED.find(output)?.groupValues?.get(1)?.toInt()?.let { it > 0 } ?: false
            // What failed, and where in this file: zig's trace shows the failing line of the test.
            val lines = output.lines()
            // expectEqualStrings prints the expected and the found string, each over its own lines.
            val strings = lines.indices.filter { "expected this output" in lines[it] }.flatMap { start ->
                lines.drop(start).takeWhile { !it.startsWith("FAIL (") && !it.matches(Regex("=+")) }.take(STRING_DIFF_LINES)
            }.toSet()
            val failures = lines.mapIndexedNotNull { i, line ->
                when {
                    line.startsWith("error: the following test command") -> null
                    line in strings -> line.replace("\u2403", "").trimEnd().takeIf { it.isNotBlank() }
                    FAILURE_LINE.any { it in line } -> line.trim()
                    target.toString() in line && " in " in line -> lines.getOrNull(i + 1)?.trim()?.let { "at: $it" }
                    else -> null
                }
            }.distinct().take(12 + STRING_DIFF_LINES).joinToString("\n")
            if (passed) return TestRun(true, "")
            val checks = runCatching { eachCheck(source, target, cache, names) }.getOrNull()
            return TestRun(false, failures.ifBlank { "The tests didn't finish (an endless loop?)." } + (checks?.let { "\n$it" } ?: ""))
        } catch (_: IOException) {
            return TestRun(false, "The tests couldn't be run.")
        } finally {
            deleteWithoutFollowingLinks(temp)
        }
    }

    /**
     * Every check of the tests with what the code gave, not only the first that failed: zig's run stops
     * there, and a model fixing that one case breaks another it never saw. The checks are run again with
     * std.testing's expect functions replaced by ones that print and go on.
     */
    private fun eachCheck(source: String, target: Path, cache: String, names: List<String>): String? {
        // std.testing by any name: `const t = std.testing;` makes `t.expectEqual(` a check too.
        val prefixes = listOf("std.testing.", "@import(\"std\").testing.") +
            TESTING_ALIAS.findAll(source).map { it.groupValues[1] + "." }.distinct()
        val calls = prefixes.flatMap { prefix -> CHECK_CALL.map { (name, helper) -> Regex("""(?<![\w.])${Regex.escape(prefix + name)}\(""") to helper } }
        if (calls.none { it.first.containsMatchIn(source) }) return null
        var instrumented = source
        for ((call, helper) in calls) instrumented = call.replace(instrumented, "$helper(@src(), ")
        Files.writeString(target, instrumented + CHECK_HELPERS)
        val output = run("", "test", target.toString(), "--cache-dir", cache, *names.flatMap { listOf("--test-filter", it) }.toTypedArray())
        val lines = source.lines()
        val rows = CHECK_RESULT.findAll(output).map { m ->
            val code = lines.getOrNull(m.groupValues[1].toInt() - 1)?.trim().orEmpty()
            if (m.groupValues[2] == "ok") "  passes: $code" else "  FAILS:  $code  -> your code gave ${m.groupValues[3]}"
        }.toList()
        return rows.takeIf { r -> r.size > 1 && r.any { "FAILS" in it } }?.joinToString("\n", prefix = "Each check, with what your code gave:\n")
    }

    /**
     * The errors zig finds compiling the tests named [names] of [source] (with the project's other files
     * beside it), without running them: whether the tests are right for what they call.
     */
    fun compileTest(source: String, names: List<String>): List<ZigError> {
        val root = file?.let { f -> generateSequence(f.parentFile) { it.parentFile }.firstOrNull { File(it, "build.zig").exists() } ?: f.parentFile }
        val path = if (root == null) "check.zig" else file.relativeTo(root).invariantSeparatorsPath
        val temp = Files.createTempDirectory("zigdym")
        try {
            val target = temp.resolve("p/$path")
            Files.createDirectories(target.parent)
            if (root != null) mirror(root.toPath(), temp.resolve("p"), path.split("/"))
            Files.writeString(target, source)
            val output = run("", "test", target.toString(), "-fno-emit-bin", "--test-no-exec", "--cache-dir", temp.resolve("cache").toString(),
                *names.flatMap { listOf("--test-filter", it) }.toTypedArray())
            return errors(ownPath(output, temp, path))
        } catch (_: IOException) {
            return emptyList()
        } finally {
            deleteWithoutFollowingLinks(temp)
        }
    }

    /**
     * Sorts the deprecation errors in [output]: a use in the user's own file is kept (its trace starts there);
     * a use inside std that gets in the way is pointed at the declaration's unmarked twin in the copy, after which the caller runs again
     * ("restored"); any other use (inside std, or in other project files) is dropped.
     */
    private fun deprecations(output: String, libDir: File, mirrorDir: Path): Pair<String, Boolean> {
        // zig prints paths below its working directory as relative paths.
        val workDir = file?.parentFile ?: File("").absoluteFile
        fun absolute(path: String) = File(path).let { if (it.isAbsolute) it else File(workDir, path) }.toPath().normalize()
        val lib = libDir.toPath().normalize()
        val mirror = mirrorDir.normalize()
        val kept = StringBuilder()
        var restored = false
        val blocks = output.lines().fold(mutableListOf<MutableList<String>>()) { blocks, line ->
            if (ERROR_LINE.containsMatchIn(line) || blocks.isEmpty()) blocks += mutableListOf(line) else blocks.last() += line
            blocks
        }
        for (block in blocks) {
            val error = DEPRECATION.find(block.first())
            if (error == null) { block.forEach { kept.append(it).append('\n') }; continue }
            val frames = block.mapNotNull { FRAME.find(it)?.groupValues?.get(1) }
            val first = frames.firstOrNull() ?: continue
            fun inLib(frame: String) = OWN !in frame && absolute(frame.substringBeforeLast(':').substringBeforeLast(':')).startsWith(lib)
            fun isUser(frame: String) = OWN in frame || absolute(frame).startsWith(mirror)
            when {
                OWN in first -> block.forEach { kept.append(it).append('\n') }
                // A failing constant breaks whatever depends on it (std.Options, say), even off the user's
                // path; a failing function body only fails that function, so it is kept unless on the path.
                inLib(first) && (block.none { FUNCTION_MARK in it } || frames.any(::isUser)) -> {
                    // Where std uses it: a comptime call's note, else the first reference.
                    val uses = (block.mapNotNull { NOTE.find(it)?.groupValues?.get(1) } + frames).mapNotNull { place ->
                        val (path, line, column) = PLACE.find(place)?.destructured ?: return@mapNotNull null
                        OutdatedStd.Place(absolute(path).toFile(), line.toInt(), column.toInt())
                    }
                    outdated?.redirect(lib.toFile(), OutdatedStd.Place(absolute(error.groupValues[1]).toFile(), error.groupValues[2].toInt(), 1), uses)
                    restored = true
                }
            }
        }
        return kept.toString() to restored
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
            val own = OWN_LINE.find(text)
            val ownLine = own?.groupValues?.get(1)?.toInt()
            val ownColumn = own?.groupValues?.get(2)?.toInt() ?: 0
            val message = text.substringAfter(": error: ", "")
            // A note pointing into std (where a function is declared) keeps that place, for StdApi.
            val hint = text.substringAfter(": note: ", "").let { note ->
                val place = Regex("""/std/(\S+\.zig):(\d+):\d+$""").find(text.substringBefore(": note: "))
                if (note.isEmpty() || place == null) note else "$note [std/${place.groupValues[1]}:${place.groupValues[2]}]"
            }
            if (message.isNotEmpty()) {
                elsewhere = message.takeIf { ownLine == null && "/std/" in text.substringBefore(": error: ") }
                if (ownLine != null) found += ZigError(ownLine, message).also { it.column = ownColumn }
            } else if (hint.isNotEmpty()) {
                if (elsewhere == null && found.isNotEmpty()) found[found.lastIndex] = found.last().let { it.copy(hints = it.hints + hint) }
            } else if (ownLine != null && elsewhere != null) {
                found += ZigError(ownLine, elsewhere)
                elsewhere = null
            }
        }
        return found
    }

    /**
     * [output] with the checked file's path, which ends in `<temp>/p/<path>`, as [OWN]: zig names it from its
     * working folder or in full, so only that tail can be relied on.
     */
    private fun ownPath(output: String, temp: Path, path: String): String =
        Regex("""[^\s:]*""" + Regex.escape("${temp.fileName}/p/$path:")).replace(output.replace('\\', '/'), Regex.escapeReplacement("$OWN:"))

    private inline fun <T> List<T>.ifNotEmpty(block: (List<T>) -> Unit) {
        if (isNotEmpty()) block(this)
    }

    private companion object {
        val LANGREF = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<String>>()
        const val OWN = "<stdin>"
        val OWN_LINE = Regex("""<stdin>:(\d+):(\d+)""")
        val UNRESOLVED = Regex("no module named|unable to load|outside module path")
        const val RESTORE_ROUNDS = 40
        const val PROBE = "zigdym-probe"
        val CAUSED_BY_FIX = Regex("undeclared identifier|unused|never mutated")
        const val FUNCTION_MARK = "if (true) @compileError(\"${OutdatedStd.MARK}"
        val ERROR_LINE = Regex("""^\S.*:\d+:\d+: error: """)
        val DEPRECATION = Regex("""^(.*):(\d+):\d+: error: ${OutdatedStd.MARK}""")
        val NOTE = Regex("""^(\S.*:\d+:\d+): note: """)
        val PLACE = Regex("""^(.*):(\d+):(\d+)$""")
        val FRAME = Regex("""^\s+\S.*?: (\S.*:\d+:\d+)$""")
    }
}
