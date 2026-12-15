package zigdym

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import java.io.File

/**
 * A test suggested for a goal: goal help needs a test to aim at, and writing the first one is the hard part.
 * From the goal, the function's header, and the places the function is called (how it is used says what it
 * gets), the model writes a test with a few examples; zig compiles it against the function's real signature
 * (its body stubbed, as it isn't written yet) before it is offered, and the learner checks the expected
 * values, which are what the steps will aim for.
 */
object SuggestedTests {
    /** A test zig compiled: its [code], the [name] of its first block, the [examples] in words. */
    data class Suggested(val code: String, val name: String, val examples: String, val needsStd: Boolean)

    /** Rounds the model gets: each one after the first is told what zig said of the last test. */
    const val ROUNDS = 3
    /** At most this many places the function is called, with a few lines around each. */
    const val SITES = 4
    const val AROUND = 3

    private val FUNCTION = Regex("""^\s*(?:pub\s+)?(?:inline\s+)?fn\s""")
    private val TEST_NAME = Regex("""^\s*test\s+"((?:\\.|[^"\\])*)"\s*\{""")
    private val HAS_STD = Regex("""^\s*const\s+std\s*=\s*@import\("std"\)""")

    const val TITLE = "Goal: suggest a test from the goal and where it's called"

    /** Why a goal in `main` gets no test, said before anything is asked. */
    const val IN_MAIN = "a test can't call `main`, which gets its arguments from the system. Put the goal in a function " +
        "that `main` calls with what it needs, such as the arguments, and ask on that goal: the call shows the " +
        "test what the function gets."

    /** The function holding [goal]: the lines (from 1) of its header and of its closing brace. */
    fun functionRange(lines: List<String>, goal: Goal): Pair<Int, Int>? {
        val start = (goal.line downTo 1).firstOrNull { FUNCTION.containsMatchIn(lines.getOrNull(it - 1) ?: "") } ?: return null
        val stop = Functions.bodyEnd(lines, start - 1) ?: return null
        return start to stop + 1
    }

    /** The parameter names of a function [header] (`fn f(a: u8, comptime T: type) ...`). */
    fun parameters(header: String): List<String> {
        val open = header.indexOf('(').takeIf { it >= 0 } ?: return emptyList()
        var depth = 0
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in header.substring(open + 1)) {
            if (ch == '(' || ch == '[' || ch == '{') depth++
            else if (ch == ')' || ch == ']' || ch == '}') {
                if (depth == 0) break
                depth--
            }
            if (ch == ',' && depth == 0) { parts += current.toString(); current.clear() } else current.append(ch)
        }
        parts += current.toString()
        return parts.mapNotNull { p ->
            val bare = p.trim().replace(Regex("""^comptime\s+"""), "").replace(Regex("""^noalias\s+"""), "")
            val name = Regex("""^([A-Za-z_]\w*)\s*:""").find(bare)?.groupValues?.get(1)
            name?.takeIf { it != "_" }
        }
    }

    /**
     * [lines] with the body of the function from line [start] to [stop] replaced by a stub that compiles
     * whatever it returns, so a test of it can be compiled before the function is written.
     */
    fun stubbed(lines: List<String>, start: Int, stop: Int): List<String> {
        val out = lines.subList(0, start - 1).toMutableList()
        // The header may go on over more lines: up to the one that opens the body.
        val open = (start..stop).firstOrNull { Regex("""\{\s*$""").containsMatchIn(lines[it - 1]) } ?: start
        out += lines.subList(start - 1, open)
        val indent = lines[start - 1].takeWhile { it.isWhitespace() }
        for (p in parameters(lines.subList(start - 1, open).joinToString(" "))) out += "$indent    _ = $p;"
        out += "$indent    @panic(\"zig-did-you-mean: not written yet\");"
        out += "$indent}"
        out += lines.subList(stop, lines.size)
        return out
    }

    /**
     * The places [name] is called: in [lines] (the file, outside [skipFrom]..[skipTo], the function itself),
     * and at [refs] (from ZLS, in other files), each with a few lines around it.
     */
    fun callSites(name: String, lines: List<String>, skipFrom: Int, skipTo: Int, refs: List<Zls.Reference>?, thisFile: File?): List<String> {
        val sites = mutableListOf<String>()
        val call = Regex("""(?<!\w)${Regex.escape(name)}\s*\(""")
        fun around(source: List<String>, line: Int, label: String) {
            val from = maxOf(1, line - AROUND)
            val to = minOf(source.size, line + 1)
            sites += label + ":\n" + source.subList(from - 1, to).joinToString("\n")
        }
        for ((index, l) in lines.withIndex()) {
            if (sites.size >= SITES) break
            val i = index + 1
            if ((i < skipFrom || i > skipTo) && call.containsMatchIn(l) && !Regex("""^\s*//""").containsMatchIn(l)) {
                around(lines, i, "In this file, line $i")
            }
        }
        for (r in refs.orEmpty()) {
            if (sites.size >= SITES) break
            if (thisFile != null && r.file.absoluteFile == thisFile.absoluteFile) continue
            val text = runCatching { r.file.readText() }.getOrNull() ?: continue
            around(text.split("\n"), r.line, "In ${r.file.name}, line ${r.line}")
        }
        return sites
    }

    private val SYSTEM = listOf(
        "Someone is learning Zig VERSION. They wrote a goal as a `// goal:` comment in a function they haven't",
        "written yet. Write the test that says what the function should do: two or three checks with concrete",
        "values, each one an example of the goal, calling the function exactly as its header declares it.",
        "Where the function is called in their code, use values like the ones it gets there.",
        "Use std.testing.expectEqual for numbers, bools, enums and optionals (the expected value first, with",
        "@as(T, ...) when it is a literal), std.testing.expectEqualStrings for strings, and",
        "std.testing.expectEqualSlices for other slices; `try` each one. If the function returns an error",
        "union, call it with `try`. If it takes an allocator, pass std.testing.allocator and free what it",
        "returns with defer. Write only the test block, starting with `test \"`, using `std.` for the standard",
        "library. Use Zig VERSION's standard library as it is now. String literals already end in a 0 byte, so",
        "\"prog\" is a [:0]const u8 as it is; a slice of them is &[_][:0]const u8{ \"prog\", \"a\" }.",
        "Answer as JSON: {\"code\": \"the whole test block\", \"examples\": \"each example in plain words, one per line\"}.",
    ).joinToString("\n")

    private val SCHEMA = mapOf(
        "type" to "object",
        "properties" to mapOf("code" to mapOf("type" to "string"), "examples" to mapOf("type" to "string")),
        "required" to listOf("code", "examples"),
    )

    /**
     * A test for [goal] that [zig] compiles against the function's header, or null and why not. [sites] come
     * from [callSites]; [version] is zig's.
     */
    fun suggest(goal: Goal, lines: List<String>, ollama: Ollama, zig: ZigCompiler, version: String, sites: List<String>): Pair<Suggested?, String> {
        val (start, stop) = functionRange(lines, goal) ?: return null to "the goal isn't inside a function."
        if (goal.name == "main") return null to IN_MAIN
        val stub = stubbed(lines, start, stop)
        val hasStd = lines.any { HAS_STD.containsMatchIn(it) }
        val prompt = mutableListOf("The goal: ${goal.text}", "", "The function:", "```zig", lines[start - 1], "    // goal: ${goal.text}", "}", "```")
        if (sites.isNotEmpty()) {
            prompt += listOf("", "Where it is called:")
            for (s in sites) prompt += listOf("```zig", s, "```")
        }
        val messages = mutableListOf(
            mapOf("role" to "system", "content" to SYSTEM.replace("VERSION", version)),
            mapOf("role" to "user", "content" to prompt.joinToString("\n")),
        )
        var lastError: String? = null
        for (round in 1..ROUNDS) {
            val answer = try {
                ollama.chat(messages, SCHEMA, if (round == 1) 0.0 else 0.3, 1500)
            } catch (e: Exception) {
                return null to (e.message ?: e.javaClass.simpleName)
            }
            val decoded = runCatching { JsonParser.parseString(answer).asJsonObject }.getOrNull()
            val code = decoded?.get("code")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
            val first = code?.let { TEST_NAME.find(it.lineSequence().first()) }
            if (code == null || first == null) {
                messages += mapOf("role" to "user", "content" to "The code must be one test block starting with `test \"`. Write it again.")
                continue
            }
            val source = stub.toMutableList()
            if (!hasStd) source.add(0, "const std = @import(\"std\");")
            source += listOf("", code, "")
            // Every test block the model wrote is checked, not only the first.
            val names = code.lines().mapNotNull { TEST_NAME.find(it)?.groupValues?.get(1) }
            val errors = zig.compileTest(source.joinToString("\n"), names)
            if (errors.isEmpty()) {
                val examples = decoded["examples"]?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                return Suggested(code, first.groupValues[1], examples, needsStd = !hasStd) to ""
            }
            val said = errors.take(6).joinToString("\n") { e ->
                "line ${e.line}: ${e.message}" + (if (e.hints.isNotEmpty()) " (${e.hints.joinToString("; ")})" else "")
            }
            lastError = said
            messages += mapOf("role" to "assistant", "content" to decoded.toString())
            messages += mapOf("role" to "user", "content" to "zig doesn't compile that test:\n$said\n" +
                "Write the test again so it compiles, with the same examples where they were right.")
        }
        return null to (lastError?.let { "zig didn't compile the tests the model wrote:\n$it" } ?: "the model didn't write a test")
    }

    /** Where the test goes: after the function's closing brace, line [Pair.first] (from 1), with a blank line between; and the text put there. */
    fun insertion(lines: List<String>, goal: Goal, test: Suggested): Pair<Int, String>? {
        val (_, stop) = functionRange(lines, goal) ?: return null
        return stop to "\n\n" + test.code
    }

    /** What the learner is told once the test is in: each check, as the code says it, to confirm. */
    fun message(goal: Goal, test: Suggested): String {
        val checks = test.code.lines().filter { "std.testing.expect" in it }.map { "<li><code>${Learning.html(it.trim())}</code></li>" }
        val items = checks.ifEmpty {
            test.examples.lines().filter { it.isNotBlank() }.map { "<li>${Learning.html(it.trim().replace(Regex("""^[-*]\s*"""), ""))}</li>" }
        }
        return "<b>I added a test below <code>${Learning.html(goal.name ?: "the function")}</code>.</b> Check what it expects: " +
            "it says what the function should do, and the steps will aim for it." +
            (if (items.isNotEmpty()) "<ul>${items.joinToString("")}</ul>" else "<br><br>") +
            "<i>Change any example that isn't what you meant, then Alt+Enter on the goal for the first step.</i>"
    }
}

/**
 * Alt+Enter on a goal whose function has no test yet: the model writes one from the goal, the header and
 * where the function is called, zig compiles it, and it goes below the function for the learner to check.
 */
class SuggestGoalTest(private val goal: Goal, private val zig: String, private val file: File?) : IntentionAction {
    override fun getText() = SuggestedTests.TITLE
    override fun getFamilyName() = "Zig: goal"
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        editor ?: return
        val psi = file ?: return
        // Nothing to ask the model: say why at once.
        if (goal.name == "main") return couldnt(editor, SuggestedTests.IN_MAIN)
        val document = editor.document
        val stamp = document.modificationStamp
        val text = document.text
        val lines = text.split("\n")
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Writing a test for ${goal.name} (checked by zig)", true) {
            private var test: SuggestedTests.Suggested? = null
            private var why = ""

            override fun run(indicator: ProgressIndicator) {
                val range = SuggestedTests.functionRange(lines, goal)
                val refs = range?.let { (start, _) ->
                    val onDisk = this@SuggestGoalTest.file ?: return@let null
                    val col = Regex("""(?<!\w)${Regex.escape(goal.name ?: return@let null)}(?!\w)""").find(lines[start - 1])?.range?.first ?: 0
                    runCatching { project.service<ZlsService>().references(onDisk, text, start, col) }.getOrNull()
                }
                val sites = SuggestedTests.callSites(goal.name ?: "", lines, range?.first ?: goal.line, range?.second ?: goal.line, refs, this@SuggestGoalTest.file)
                val result = runCatching {
                    SuggestedTests.suggest(goal, lines, DidYouMeanSettings.get().ollama(), ZigCompiler(zig, this@SuggestGoalTest.file), Goals.version(zig), sites)
                }.getOrElse { null to (it.message ?: it.javaClass.simpleName) }
                test = result.first
                why = result.second
            }

            override fun onFinished() {
                if (editor.isDisposed) return
                val test = test ?: return couldnt(editor, why.ifBlank { "no reason given" })
                val (at, insert) = SuggestedTests.insertion(lines, goal, test) ?: return
                // Later, on its own: not inside the intention that started this, which may still be running.
                ApplicationManager.getApplication().invokeLater {
                    if (editor.isDisposed) return@invokeLater
                    if (document.modificationStamp != stamp) return@invokeLater Learning.showHint(editor, "The file changed while the test was written: ask again.")
                    WriteCommandAction.runWriteCommandAction(project, "Add a Test for ${goal.name}", null, {
                        document.insertString(document.getLineEndOffset(at - 1), insert)
                        if (test.needsStd) document.insertString(0, "const std = @import(\"std\");\n")
                    }, psi)
                    Learning.showHint(editor, SuggestedTests.message(goal, test))
                }
            }
        })
    }

    private fun couldnt(editor: Editor, reason: String) =
        Learning.showHint(editor, "I couldn't write a test zig compiles for this goal: ${Learning.html(reason).replace("\n", "<br>")}<br><br>" + testFirst(goal))
}
