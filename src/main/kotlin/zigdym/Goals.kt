package zigdym

import com.google.gson.JsonParser
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.application.ApplicationManager

/**
 * The next step towards a goal: in words, the std names it uses, and the line that does it, which goes
 * after line [after] of the file (the goal comment or a line of the learner's code).
 */
data class GoalStep(val done: Boolean, val step: String, val names: List<String>, val example: String, val after: Int = 0,
                    /** The learner's line this one takes the place of, if any. */
                    val replaces: Int? = null)

/** A `// goal:` comment and the code written for it so far, in [function] (its text so far, and its [name]). */
data class Goal(val line: Int, val text: String, val lastLine: Int, val code: String, val function: String, val name: String? = null)

/** A named `test` block of the file, and its text. */
data class GoalTest(val name: String, val text: String)

/** A solution for a goal that compiles with the rest of the file: each line with what it does. */
data class Plan(val lines: List<PlanLine>)
data class PlanLine(val code: String, val explain: String)

/**
 * Line-by-line help from a `// goal:` comment: the learner writes what they want to do, and asks for the
 * next step each time, never the whole code. The model writes a solution once, hidden; it is compiled with
 * the learner's file, and the model fixes what doesn't compile. Each step is then the next line of that
 * solution the learner hasn't written. If the learner writes something else, the solution is written again
 * from their code.
 */
object Goals {
    private val GOAL = Regex("""^\s*//\s*goal:\s*(.+?)\s*$""")
    private val STD_NAME = Regex("""\bstd(?:\.[A-Za-z_][A-Za-z0-9_]*)+""")
    private val FUNCTION = Regex("""^\s*(?:pub\s+)?fn\s""")
    private val FUNCTION_NAME = Regex("""\bfn\s+([A-Za-z_][A-Za-z0-9_]*)""")
    private val TEST = Regex("""^\s*test\s+"((?:\\.|[^"\\])*)"\s*\{""")
    private const val ATTEMPTS = 6
    private const val MAX_ERRORS = 3
    private val PARAM_STD_TYPE = Regex(""":\s*(?:\*|\?|const\s+)*std\.([\w.]+)""")
    /** The latest solution for each goal, by the goal's text. */
    private val plans = ConcurrentHashMap<String, Plan>()
    /** The learner's code each plan was made for, by [key]. */
    private val madeFor = ConcurrentHashMap<String, String>()
    /** Plans being worked out, by the same key: asking again waits for the one under way. */
    private val pending = ConcurrentHashMap<String, CompletableFuture<Plan?>>()
    /** Where [plans] are kept between IDE runs, one file per zig version and model; null keeps them in memory. */
    @Volatile private var storeFile: File? = null
    private const val STORED_PLANS = 300

    /** The goals in a file. A goal's code is the lines after it, up to the next goal or the end of its block. */
    fun find(lines: List<String>): List<Goal> = lines.indices.mapNotNull { i ->
        val text = GOAL.find(lines[i])?.groupValues?.get(1) ?: return@mapNotNull null
        val indent = lines[i].indexOfFirst { !it.isWhitespace() }
        var last = i
        for (j in i + 1 until lines.size) {
            val line = lines[j]
            if (GOAL.matches(line)) break
            val lineIndent = line.indexOfFirst { !it.isWhitespace() }
            if (line.isNotBlank() && lineIndent < indent) break // the block the goal is in has closed
            last = j
        }
        while (last > i && lines[last].isBlank()) last--
        val start = (i downTo 0).firstOrNull { FUNCTION.containsMatchIn(lines[it]) } ?: i
        Goal(i + 1, text, last + 1, lines.subList(i + 1, last + 1).joinToString("\n").trimEnd(),
            lines.subList(start, last + 1).joinToString("\n"), FUNCTION_NAME.find(lines[start])?.groupValues?.get(1))
    }

    /** The named tests in [lines] that call the goal's function: what the learner says it should do. */
    fun tests(lines: List<String>, goal: Goal): List<GoalTest> {
        val name = goal.name ?: return emptyList()
        val call = Regex("""\b${Regex.escape(name)}\s*\(""")
        return lines.indices.mapNotNull { i ->
            val testName = TEST.find(lines[i])?.groupValues?.get(1) ?: return@mapNotNull null
            val indent = lines[i].takeWhile(Char::isWhitespace)
            val end = (i + 1 until lines.size).firstOrNull { lines[it].startsWith("$indent}") } ?: return@mapNotNull null
            val text = lines.subList(i, end + 1).joinToString("\n")
            GoalTest(testName, text).takeIf { call.containsMatchIn(text.substringAfter("{")) }
        }
    }

    /** A test to start from, for the goal's function: what it is given and what it should return. */
    fun testTemplate(goal: Goal): String {
        val name = goal.name ?: "yourFunction"
        val returns = goal.function.lineSequence().firstOrNull { FUNCTION.containsMatchIn(it) }?.substringAfterLast(')')?.substringBefore('{')?.trim().orEmpty()
        val expect = if (returns.endsWith("u8") && "[]" in returns) "expectEqualStrings" else "expectEqual"
        val call = if (returns.startsWith("!")) "try $name(...)" else "$name(...)"
        return "test \"$name\" {\n    try std.testing.$expect(what_you_expect, $call);\n}"
    }

    /**
     * A case the learner's tests don't try yet, as a question and a test to start from: an empty input when
     * the function takes a slice, no answer when it returns an optional, a failure when it returns an error.
     * From the function's header alone, so it needs no model. The edge cases are where code goes wrong.
     */
    fun missingTest(goal: Goal, tests: List<GoalTest>): Pair<String, String>? {
        val name = goal.name ?: return null
        val header = goal.function.lineSequence().firstOrNull { FUNCTION.containsMatchIn(it) } ?: return null
        val params = header.substringAfter('(').substringBeforeLast(')').split(',').map { it.trim() }.filter { ':' in it }
            .map { it.substringBefore(':').trim().removePrefix("comptime ").trim() to it.substringAfter(':').trim() }
        val returns = header.substringAfterLast(')').substringBefore('{').trim()
        val text = tests.joinToString("\n") { it.text.substringAfter("{") }
        val method = params.firstOrNull()?.first == "self"
        val args = params.drop(if (method) 1 else 0)
        fun call(empty: Boolean): String {
            val values = args.map { (_, type) ->
                when {
                    type.endsWith("Allocator") -> "std.testing.allocator"
                    empty && type.matches(Regex("""\[\](const\s+)?u8""")) -> "\"\""
                    empty && type.startsWith("[]") -> "&.{}"
                    else -> "..."
                }
            }
            return (if (method) "value." else "") + "$name(${values.joinToString(", ")})"
        }
        val unwrap = if (returns.startsWith("!")) "try " else ""
        val slice = args.firstOrNull { (_, type) -> type.startsWith("[]") }
        return when {
            slice != null && "\"\"" !in text && "&.{}" !in text && "&[_]" !in text ->
                "Your tests don't try an empty ${slice.first} yet. What should <code>$name</code> give for one?" to
                    "    try std.testing.expectEqual(what_you_expect, $unwrap${call(true)});"
            returns.removePrefix("!").startsWith("?") && "null" !in text ->
                "<code>$name</code> can give <code>null</code>, but no test checks when. Which input has no answer?" to
                    "    try std.testing.expect($unwrap${call(false)} == null);"
            returns.startsWith("!") && "expectError" !in text && "isError" !in text ->
                "<code>$name</code> can fail, but no test checks when. Which input should give an error?" to
                    "    try std.testing.expectError(error.WhatGoesWrong, ${call(false)});"
            else -> null
        }
    }

    /** The goal whose comment or code is on [line], if any. */
    fun at(lines: List<String>, line: Int) = find(lines).lastOrNull { line in it.line..it.lastLine }

    /** Who asks again for the same goal and code gets the same step. */
    fun key(goal: Goal) = goal.text + "\n" + goal.code.lines().joinToString("\n") { it.trim() }

    private fun same(a: String, b: String) = a.filterNot { it.isWhitespace() } == b.filterNot { it.isWhitespace() }

    /**
     * The next step of [plan] for the learner's code, or null if the learner wrote something the plan
     * doesn't have. The learner's lines must be the plan's, in order, with lines of the plan missing.
     */
    fun step(goal: Goal, plan: Plan): GoalStep? {
        val written = goal.code.lines().withIndex().filter { it.value.isNotBlank() && !it.value.trim().startsWith("//") }
        var at = 0
        var after = goal.line
        for (line in plan.lines) {
            if (at < written.size && same(written[at].value, line.code)) {
                after = goal.line + 1 + written[at].index
                at++
                continue
            }
            if (at < written.size && plan.lines.none { same(it.code, written[at].value) }) return null
            return GoalStep(false, line.explain, STD_NAME.findAll(line.code).map { it.value }.distinct().toList(), line.code, after)
        }
        if (at < written.size) return null
        return GoalStep(true, "Your code has every line of a solution that passes your tests.", emptyList(), "", after)
    }

    /** The next step if the plan made for an earlier version of this code still fits. */
    fun cached(goal: Goal, tests: List<GoalTest>): GoalStep? = plans[planKey(goal, tests)]?.let { step(goal, it) }

    internal fun planKey(goal: Goal, tests: List<GoalTest>) = goal.text + "\n" + tests.joinToString("\n") { it.text }

    /**
     * The next step: from the goal's plan if the learner's code still follows it, otherwise from a new plan
     * written from the learner's code and compiled with [source] (the file's lines) by [zig].
     */
    fun next(goal: Goal, source: List<String>, ollama: Ollama, zig: ZigCompiler, version: String): GoalStep? {
        val tests = tests(source, goal)
        require(tests.isNotEmpty()) { "a goal needs a test first" }
        cached(goal, tests)?.let { return it }
        val key = planKey(goal, tests)
        // The plan was made for this very code and changes one of its lines: that again, without the model.
        plans[key]?.takeIf { madeFor[key] == key(goal) }?.let { plan -> rework(goal, plan)?.let { return it } }
        // A plan under way, started ahead or by an earlier Alt+Enter: it may fit this code.
        pending[key]?.let { running -> runCatching { running.get() }; cached(goal, tests)?.let { return it } }
        val plan = planOnce(key) { plan(goal, source, tests, ollama, zig, version) } ?: return null
        madeFor[key] = key(goal)
        return step(goal, plan) ?: rework(goal, plan)
    }

    /**
     * A fresh plan that doesn't keep a line the learner wrote, as after a new test that line fails: which
     * line has to change, and what the plan has in its place.
     */
    internal fun rework(goal: Goal, plan: Plan): GoalStep? {
        val written = goal.code.lines().withIndex().filter { it.value.isNotBlank() && !it.value.trim().startsWith("//") }
        val (position, wrong) = written.withIndex().firstOrNull { (_, w) -> plan.lines.none { same(it.code, w.value) } }
            ?.let { it.index to it.value } ?: return null
        val instead = plan.lines.getOrNull(position) ?: return null
        val number = goal.line + 1 + wrong.index
        return GoalStep(false, "To pass all your tests, line $number has to change: " + instead.explain,
            STD_NAME.findAll(instead.code).map { it.value }.distinct().toList(), instead.code, number, replaces = number)
    }

    /**
     * Starts working out the plan for [goal] in the background, so that Alt+Enter finds it ready: when the
     * goal has tests, no plan yet, and no other plan is being worked out (one at a time, as the model is).
     */
    fun prefetch(goal: Goal, source: List<String>, ollama: () -> Ollama, zig: () -> ZigCompiler, version: String) {
        val tests = tests(source, goal)
        // Not for a test still being written: it must check something.
        if (tests.none { "expect" in it.text } || pending.isNotEmpty()) return
        val key = planKey(goal, tests)
        if (plans.containsKey(key)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { planOnce(key) { plan(goal, source, tests, ollama(), zig(), version) } }
        }
    }

    /** [make]'s plan for [key], unless one is under way already: then that one's. */
    private fun planOnce(key: String, make: () -> Plan?): Plan? {
        val mine = CompletableFuture<Plan?>()
        pending.putIfAbsent(key, mine)?.let { return it.get() }
        try {
            val plan = make()
            if (plan != null) remember(key, plan)
            mine.complete(plan)
            return plan
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            pending.remove(key)
        }
    }

    /**
     * Keeps plans in [dir] between IDE runs. A plan is only right for the zig and the model it was made
     * with, so each pair has its own file; switching to another pair loads that one's plans.
     */
    fun useStore(dir: File, version: String, model: String) {
        val file = File(dir, "plans-" + Integer.toHexString("$version\n$model".hashCode()) + ".json")
        synchronized(this) {
            if (file == storeFile) return
            storeFile = file
            plans.clear()
            runCatching {
                val type = object : TypeToken<Map<String, Plan>>() {}.type
                Gson().fromJson<Map<String, Plan>>(file.readText(), type)
                    ?.filterValues { p -> p.lines.isNotEmpty() && p.lines.all { it.code != null && it.explain != null } }
            }.getOrNull()?.let { plans.putAll(it) }
        }
    }

    internal fun remember(key: String, plan: Plan) {
        plans[key] = plan
        val file = storeFile ?: return
        synchronized(this) {
            while (plans.size > STORED_PLANS) plans.keys.firstOrNull { it != key }?.let { plans.remove(it) } ?: break
            runCatching {
                file.parentFile.mkdirs()
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeText(Gson().toJson(HashMap(plans)))
                java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
        }
    }

    /** The file with the goal's code replaced by [code]. */
    fun withCode(goal: Goal, source: List<String>, code: List<String>) =
        source.subList(0, goal.line) + code + source.subList(goal.lastLine, source.size)

    /**
     * A plan that compiles with the file and passes the learner's tests. The model writes it; each time it
     * doesn't compile, the model gets zig's errors with what this Zig's std really has (the signatures of the
     * names it got wrong), and each time the tests fail, their output; it then writes the plan again.
     * The model fixes its own plan rather than a line fixer, which keeps what the plan meant to do.
     */
    private fun plan(goal: Goal, source: List<String>, tests: List<GoalTest>, ollama: Ollama, zig: ZigCompiler, version: String): Plan? {
        val messages = mutableListOf(
            mapOf("role" to "system", "content" to SYSTEM.replace("VERSION", version) + (zig.stdApi?.let { "\n\n" + stdNames(it) } ?: "")),
            mapOf("role" to "user", "content" to "Goal: ${goal.text}\n\n" +
                (zig.stdApi?.let { goalFunctions(it, goal.text) }?.let { "$it\n\n" } ?: "") +
                "The function so far (the goal is the `// goal:` comment):\n${goal.function}" +
                "\n\nThe learner's tests, which the code must pass:\n" + tests.joinToString("\n\n") { it.text }),
        )
        // Errors the file has anyway, outside this function: a plan may leave those, and nothing else.
        val functionStart = goal.lastLine - goal.function.split("\n").size + 1
        val existing = zig.check(source.joinToString("\n")).errors
            .filter { it.line < functionStart || it.line > goal.lastLine }.map { it.message }.toSet()
        // The types the function receives, like the allocator: where alloc and dupe are.
        val header = (goal.line - 1 downTo 0).firstOrNull { FUNCTION.containsMatchIn(source[it]) }?.let { source[it] }.orEmpty()
        val paramTypes = PARAM_STD_TYPE.findAll(header).map { it.groupValues[1] }.toList()
        val base = source[goal.line - 1].takeWhile(Char::isWhitespace)
        var lastFailures: String? = null
        repeat(ATTEMPTS) { attempt ->
            val answer = ollama.chat(messages, if (lastFailures != null) SCHEMA_WITH_WORK else SCHEMA, temperature = if (attempt == 0) 0.0 else 0.3, maxTokens = 2000)
            messages += mapOf("role" to "assistant", "content" to answer)
            // A `var` that is never changed is made `const`, as zig asks: it means the same, and zig stops at
            // this kind of error before it looks at types, so the errors behind it come out now.
            val (plan, file, errors) = settled(goal, source, parse(answer)?.let { indented(it, base) } ?: return null, zig, existing)
            val work = runCatching { JsonParser.parseString(answer).asJsonObject["work"].asString }.getOrDefault("")
            log?.invoke("attempt ${attempt + 1}:\nwork: $work\n" + plan.lines.joinToString("\n") { it.code } +
                "\n" + errors.joinToString("\n") { e -> "!! ${e.line}: ${e.message}" })
            if (errors.isEmpty()) {
                // It compiles: does it do what the learner's tests say?
                val run = zig.runTests(file.joinToString("\n"), tests.map { it.name })
                log?.invoke("tests: " + if (run.passed) "pass" else run.failures)
                if (run.passed) return plan
                // The same failure again: tweaking that plan isn't working.
                val again = run.failures == lastFailures
                lastFailures = run.failures
                messages += mapOf("role" to "user", "content" to "That compiles, but the learner's tests fail:\n" + run.failures +
                    (stringDifference(run.failures)?.let { "\n$it" } ?: "") +
                    (if (again) "\nYour last two plans failed the same way: write it a different way, for example with a function from the standard library list." else "") +
                    "\nFirst, in \"work\", take each check in turn: what the goal asks the function to give for that input and why, " +
                    "and what your code does instead. Then give all the lines again, fixed. " +
                    "Answer as JSON: {\"work\": \"...\", \"lines\": [{\"code\": \"...\", \"explain\": \"...\"}]}.")
                return@repeat
            }
            val told = mutableSetOf<String>()
            val feedback = errors.take(MAX_ERRORS).joinToString("\n\n") { e ->
                val line = file.getOrNull(e.line - 1)?.trim().orEmpty()
                val facts = runCatching { zig.stdApi?.facts(e.message, line, e.hints, paramTypes) }.getOrNull()
                    ?.takeIf(told::add)?.let { "\nWhat this Zig's standard library has:\n$it" } ?: ""
                // The language rule behind it, as the learner would be taught it.
                val idea = Concepts.find(e, file)?.let { "\nWhy: ${it.explain}" } ?: ""
                "line \"$line\": ${e.message}${unusedParameter(e, file)}$idea$facts${currentWay(e, file, zig, existing)}"
            }
            log?.invoke("feedback:\n$feedback")
            messages += mapOf("role" to "user", "content" to "That doesn't compile:\n$feedback\n" +
                "Use only names and signatures shown here or in the list of functions. Give all the lines again, fixed.")
        }
        return null // a plan that isn't checked isn't taught
    }

    /**
     * The functions std has now, for the parts a beginner's goal mostly needs, read from this Zig's std:
     * the model's memory of std is of older versions.
     */
    /** The plan with every `var` zig says is never changed made `const`, the file with it, and its errors. */
    private fun settled(goal: Goal, source: List<String>, plan: Plan, zig: ZigCompiler, existing: Set<String>): Triple<Plan, List<String>, List<ZigError>> {
        var lines = plan.lines
        repeat(MAX_SETTLE) {
            val file = withCode(goal, source, lines.map { it.code })
            // Anything new counts, also an error zig reports inside std for a call in the plan.
            val errors = zig.check(file.joinToString("\n")).errors.filter { it.message !in existing }
            val fixes = errors.filter { it.message == NEVER_MUTATED }.map { it.line - goal.line - 1 }
                .filter { it in lines.indices && VAR.containsMatchIn(lines[it].code) }.toSet()
            if (fixes.isEmpty()) return Triple(Plan(lines), file, errors)
            lines = lines.mapIndexed { i, l -> if (i in fixes) l.copy(code = VAR.replaceFirst(l.code, "$1const ")) else l }
        }
        val file = withCode(goal, source, lines.map { it.code })
        return Triple(Plan(lines), file, zig.check(file.joinToString("\n")).errors.filter { it.message !in existing })
    }

    /** "unused function parameter" names no parameter: which one, read at zig's column. */
    internal fun unusedParameter(e: ZigError, file: List<String>): String {
        if (e.message != "unused function parameter" || e.column <= 0) return ""
        val name = Regex("""^[A-Za-z_]\w*""").find(file.getOrNull(e.line - 1).orEmpty().drop(e.column - 1))?.value ?: return ""
        return "\nThe parameter `$name` isn't used: your lines must use it, as the function's header stays as it is."
    }

    /**
     * The line written the way this Zig writes it, when a mechanical update of old code (a cast that took
     * the type first, a renamed std function) makes the error go: the model remembers older Zig. It is
     * told, not changed for it, so the line keeps what it meant.
     */
    private fun currentWay(e: ZigError, file: List<String>, zig: ZigCompiler, existing: Set<String>): String {
        val line = file.getOrNull(e.line - 1) ?: return ""
        val fixed = Migrations.line(line).take(MIGRATION_TRIES).firstOrNull { candidate ->
            val changed = file.toMutableList().also { it[e.line - 1] = candidate }
            zig.check(changed.joinToString("\n")).errors.filter { it.message !in existing }.none { it.line == e.line }
        } ?: return ""
        return "\nThis Zig writes it: `${fixed.trim()}`"
    }

    private const val NEVER_MUTATED = "local variable is never mutated"
    private val VAR = Regex("""^(\s*)var\s+""")
    private const val MAX_SETTLE = 4
    private const val MIGRATION_TRIES = 3

    /**
     * Where the string a test expected and the one the code made differ, in words: a model reads past a
     * trailing comma in two strings shown one above the other.
     */
    internal fun stringDifference(failures: String): String? {
        val lines = failures.lines()
        val expectedAt = lines.indexOfFirst { "expected this output" in it }.takeIf { it >= 0 } ?: return null
        val foundAt = lines.indexOfFirst { "instead found this" in it }.takeIf { it > expectedAt } ?: return null
        val expected = lines.subList(expectedAt + 1, foundAt).joinToString("\n")
        val found = lines.drop(foundAt + 1).takeWhile { !it.startsWith("FAIL") && !it.startsWith("at: ") }.joinToString("\n")
        fun shown(text: String) = "\"" + text.replace("\n", "\\n") + "\""
        return "The string your code made is ${shown(found)} (${found.length} characters); the test expects ${shown(expected)} (${expected.length}). " + when {
            found.startsWith(expected) -> "Yours has ${shown(found.substring(expected.length))} too many at the end."
            expected.startsWith(found) -> "Yours is missing ${shown(expected.substring(found.length))} at the end."
            else -> {
                val at = expected.indices.firstOrNull { it >= found.length || expected[it] != found[it] } ?: expected.length
                "They first differ at character ${at + 1}: the test has ${shown(expected.substring(at).take(10))}, yours has ${shown(found.substring(minOf(at, found.length)).take(10))}."
            }
        }
    }

    /**
     * [plan] indented from [base] by its braces, whatever indentation the model gave it: the goal's code
     * is found by its indentation, so a line the learner types at the model's column 0 would be outside it.
     */
    fun indented(plan: Plan, base: String): Plan {
        var depth = 0
        // A "}" that closes nothing the plan opened is the function's own, already in the file.
        return Plan(plan.lines.mapNotNull { line ->
            val code = line.code.trim()
            val bare = code.replace(Regex(""""(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|//.*"""), "")
            if (bare == "}" && depth == 0) return@mapNotNull null
            val opens = bare.count { it == '{' }
            val closes = bare.count { it == '}' }
            if (bare.startsWith("}")) depth = maxOf(0, depth - 1)
            val indent = base + "    ".repeat(depth)
            depth = maxOf(0, depth + opens - closes + if (bare.startsWith("}")) 1 else 0)
            line.copy(code = indent + code)
        })
    }

    internal fun stdNames(std: StdApi): String = STD_OWNERS.mapNotNull { owner ->
        val names = std.currentMembers(owner)?.first?.filter { it.second.trimStart().let { s -> s.startsWith("pub fn") || s.startsWith("fn") } }
            ?.map { it.first }?.distinct()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        "std.$owner: " + names.joinToString(", ")
    }.joinToString("\n", prefix = "The functions this Zig's standard library has (use these names, not older ones):\n")

    /**
     * The std functions named by a method call in the goal, with their signatures: "like words.join(", ")" is
     * `std.mem.join`, whatever language the call comes from. A small model writes the loop by hand when it only has the name in a long list.
     */
    internal fun goalFunctions(std: StdApi, goal: String): String? {
        // Only a method the goal shows called, like words.join(", "): a word like "count" in the goal's own
        // words would offer std.mem.count to a goal that counts vowels.
        val words = Regex("""\.([A-Za-z_][A-Za-z0-9_]*)\(""").findAll(goal).map { it.groupValues[1].lowercase() }.toSet()
        val found = STD_OWNERS.flatMap { owner ->
            std.currentMembers(owner)?.first.orEmpty()
                .filter { (name, sig) -> name.lowercase() in words && sig.trimStart().startsWith("pub fn") }
                .map { "std.$owner: ${it.second.trim()}" }
        }.distinct()
        return found.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "Standard library functions named in the goal:\n")
    }

    private val STD_OWNERS = listOf("mem", "ascii", "fmt", "mem.Allocator")

    /**
     * [code] split at its newlines, except those inside a '...' or "..." literal: there it is the model's
     * '\n' that JSON decoded, and it goes back to '\n'.
     */
    internal fun codeLines(code: String): List<String> {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < code.length) {
            val c = code[i]
            when {
                c == '\n' && quote != null -> line.append("\\n")
                c == '\n' -> { lines += line.toString(); line.clear() }
                quote != null && c == '\\' && i + 1 < code.length -> { line.append(c).append(code[i + 1]); i++ }
                quote != null && c == quote -> { quote = null; line.append(c) }
                quote == null && (c == '"' || c == '\'') && !line.trimStart().startsWith("//") -> { quote = c; line.append(c) }
                else -> line.append(c)
            }
            i++
        }
        lines += line.toString()
        return lines
    }

    private fun parse(answer: String): Plan? = runCatching {
        val lines = JsonParser.parseString(answer).asJsonObject["lines"].asJsonArray.flatMap {
            val o = it.asJsonObject
            val explain = o["explain"].asString.trim()
            // The model sometimes gives a whole block as one line: each of its lines is a step of its own.
            codeLines(o["code"].asString).filter { l -> l.isNotBlank() }.map { l ->
                PlanLine(l.trimEnd(), if (l.trim() == "}") "Close the block." else explain)
            }
        }
        Plan(lines).takeIf { lines.isNotEmpty() }
    }.getOrNull()

    private val versions = ConcurrentHashMap<String, String>()

    /** `zig version`, once per zig. */
    fun version(zig: String): String = versions.computeIfAbsent(zig) { runCatching { ZigCompiler(it).version() }.getOrDefault("") }

    @org.jetbrains.annotations.TestOnly
    fun forget() {
        plans.clear()
        madeFor.clear()
        storeFile = null
    }

    /** For the live test: each attempt at a plan, with its errors. */
    @Volatile var log: ((String) -> Unit)? = null

    private val SCHEMA = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "lines" to mapOf("type" to "array", "items" to mapOf(
                "type" to "object",
                "properties" to mapOf("code" to mapOf("type" to "string"), "explain" to mapOf("type" to "string")),
                "required" to listOf("code", "explain"),
            )),
        ),
        "required" to listOf("lines"),
    )

    /**
     * After the tests fail: "work" comes first, so the model works out each test's answer before it writes
     * the code again. Asked for from the start, it changed first answers that were right without it.
     */
    private val SCHEMA_WITH_WORK = mapOf(
        "type" to "object",
        "properties" to mapOf("work" to mapOf("type" to "string")) + (SCHEMA["properties"] as Map<*, *>),
        "required" to listOf("work", "lines"),
    )

    private val SYSTEM = """
        Someone is learning Zig VERSION. They wrote a goal as a `// goal:` comment in a function,
        and tests that say what the function should do, and will type the code for it themselves, one line at a
        time; you write the solution they will be guided through, which must pass their tests. Write every line that goes under the `// goal:` comment, through the last line of the
        function before its closing brace: keep the lines they already wrote, unchanged and in order, and add
        what is missing. Use Zig VERSION's standard library as it is now, not older versions. Don't declare a
        name the function or file already has.
        For each line give "code": the line, indented as in the function; and "explain": what the line does,
        in one plain sentence without code.
        Answer as JSON: {"lines": [{"code": "...", "explain": "..."}]}.
    """.trimIndent()
}

/** Before any step: what the function should do, as a test, which is also what each step is checked against. */
internal fun testFirst(goal: Goal): String =
    "First say what <code>${Learning.html(goal.name ?: "the function")}</code> should do, with an example or two: a test " +
        "that checks results with <code>std.testing.expectEqual</code>. Put it below the function:" +
        "<pre>${StringUtil.escapeXmlEntities(Goals.testTemplate(goal))}</pre>" +
        "<small>Then <code>zig test</code> your file to see it fail, and Alt+Enter here for the first step. " +
        "The steps I give are checked against your tests.</small>"

/**
 * Alt+Enter on a goal or its code: the next step, a little at a time like the mistakes: the step in words,
 * then the std names it uses, then the line. The learner types it; the next Alt+Enter asks about the code
 * as it is then, as the step's key is the goal and its code.
 */
class GoalHelp(private val goal: Goal, private val tests: List<GoalTest>, private val zig: String, private val file: java.io.File?) : IntentionAction {
    private val key = "goal\n" + Goals.key(goal)
    private val level get() = Learning.level(key)

    override fun getText(): String {
        if (tests.isEmpty()) return "Goal: what should it do? Write a test first"
        val step = Goals.cached(goal, tests)
        return when {
            step == null || step.done || level == 0 -> "Goal: what's my next step?"
            level == 1 && step.names.isNotEmpty() -> "Goal: which part of std does it use?"
            else -> "Goal: show me the line"
        }
    }

    override fun getFamilyName() = "Zig: goal"
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        editor ?: return
        if (tests.isEmpty()) return show(editor, testFirst())
        val step = Goals.cached(goal, tests)
        when {
            step == null -> ask(project, editor, editor.document.text.split("\n"))
            step.done || level == 0 -> show(editor, first(step))
            level == 1 && step.names.isNotEmpty() -> {
                Learning.advance(key)
                show(editor, names(step))
            }
            else -> {
                Learning.setLevel(key, 2)
                show(editor, line(step))
            }
        }
    }

    /** The model takes seconds: it runs in the background, and the popup opens when it has answered. */
    private fun ask(project: Project, editor: Editor, source: List<String>) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Thinking about the next step", true) {
            private var result: GoalStep? = null
            private var failure: String? = null

            override fun run(indicator: ProgressIndicator) {
                val compiler = ZigCompiler(zig, file)
                result = runCatching { Goals.next(goal, source, DidYouMeanSettings.get().ollama(), compiler, Goals.version(zig)) }
                    .onFailure { failure = it.message ?: it.javaClass.simpleName }.getOrNull()
            }

            override fun onFinished() {
                if (editor.isDisposed) return
                val result = result
                show(editor, if (result != null) first(result) else "The model didn't answer" + (failure?.let { ": ${Learning.html(it)}" } ?: "."))
            }
        })
    }

    private fun testFirst(): String = testFirst(goal)

    private fun first(step: GoalStep): String {
        if (step.done) {
            val more = Goals.missingTest(goal, tests)?.let { (question, test) ->
                "<br><br>$question<pre>${StringUtil.escapeXmlEntities(test)}</pre>" +
                    "<small>Add it to a test, then Alt+Enter here: the steps are checked against it too.</small>"
            } ?: "<br><br><small>Run <code>zig test</code> to see them pass.</small>"
            return "<b>Done.</b> ${Learning.html(step.step)}$more"
        }
        Learning.setLevel(key, 1)
        val next = if (step.names.isNotEmpty()) "which part of std it uses" else "the line"
        return "${Learning.html(step.step)}<br><br><small>Alt+Enter again: $next</small>"
    }

    private fun names(step: GoalStep) =
        "You'll need " + step.names.joinToString(", ") { "<code>${Learning.html(it)}</code>" } + ".<br><br><small>Alt+Enter again: the line</small>"

    private fun line(step: GoalStep): String =
        if (step.example.isBlank()) "I couldn't find a line for this that I'm sure exists in this Zig's standard library."
        else (if (step.replaces != null) "In place of line ${step.replaces}:" else "After line ${step.after}:") + "<pre>${StringUtil.escapeXmlEntities(step.example.trim())}</pre>" +
            "<small>Type it yourself (or your own version), then Alt+Enter for the next step.</small>"

    private fun show(editor: Editor, html: String) = Learning.showHint(editor, html)
}
