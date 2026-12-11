package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Test
import java.io.File

class GoalsTest {
    private val source = """
        pub fn f(text: []const u8) usize {
            // goal: count the lines
            var n: usize = 0;
            for (text) |c| {
                if (c == '\n') n += 1;
            }

            // goal: done
            return n;
        }
    """.trimIndent().lines()

    @Test
    fun aGoalsCodeRunsToTheNextGoalOrTheEndOfItsBlock() {
        val (first, second) = Goals.find(source)
        assertEquals("count the lines", first.text)
        assertEquals(2, first.line)
        assertEquals(6, first.lastLine)
        assertEquals("done", second.text)
        assertEquals(9, second.lastLine)
        assertEquals(source.subList(0, 6).joinToString("\n"), first.function)
        assertEquals(first, Goals.at(source, 4))
        assertEquals(null, Goals.at(source, 1))
    }

    @Test
    fun theStepsKeyIgnoresIndentation() {
        val goal = Goals.find(source).first()
        assertEquals(Goals.key(goal), Goals.key(goal.copy(code = goal.code.lines().joinToString("\n") { "  " + it.trim() })))
    }

    @Test
    fun theNextStepIsThePlansFirstLineNotWritten() {
        val goal = Goals.find(source).first()
        val plan = Plan(listOf(
            PlanLine("    var n: usize = 0;", "a counter"),
            PlanLine("    for (text) |c| {", "each byte"),
            PlanLine("        if (c == '\\n') n += 1;", "count newlines"),
            PlanLine("    }", "end"),
            PlanLine("    if (text.len > 0 and text[text.len - 1] != '\\n') n += 1;", "a last line"),
        ))
        val step = Goals.step(goal, plan)!!
        assertEquals("a last line", step.step)
        assertEquals(6, step.after)
        // Something the plan doesn't have: a new plan is needed.
        assertEquals(null, Goals.step(goal.copy(code = "    var count: u32 = 0;"), plan))
        // Every line written: done.
        val all = goal.copy(code = plan.lines.joinToString("\n") { it.code })
        assertEquals(true, Goals.step(all, plan)!!.done)
    }

    @Test
    fun aPlanIsIndentedByItsBraces() {
        val flat = Plan(listOf("var total: i64 = 0;", "for (xs) |x| {", "total += x;", "if (x == '{') {", "n += 1;", "}", "}", "} else {", "return total;")
            .map { PlanLine(it, "") })
        assertEquals(listOf("    var total: i64 = 0;", "    for (xs) |x| {", "        total += x;", "        if (x == '{') {",
            "            n += 1;", "        }", "    }", "    } else {", "        return total;"),
            Goals.indented(flat, "    ").lines.map { it.code })
        // The function's own closing brace, given again by the model, is left out.
        val withEnd = Plan(listOf("var n: usize = 0;", "for (xs) |x| {", "n += x;", "}", "return n;", "}").map { PlanLine(it, "") })
        assertEquals(listOf("    var n: usize = 0;", "    for (xs) |x| {", "        n += x;", "    }", "    return n;"),
            Goals.indented(withEnd, "    ").lines.map { it.code })
    }

    @Test
    fun aGoalsTestsAreTheNamedTestsThatCallItsFunction() {
        val file = """
            const std = @import("std");
            pub fn countLines(text: []const u8) usize {
                // goal: count the lines
            }
            pub fn other() void {}
            test "countLines" {
                try std.testing.expectEqual(2, countLines("a\nb"));
            }
            test "other" {
                other();
            }
        """.trimIndent().lines()
        val goal = Goals.find(file).single()
        assertEquals("countLines", goal.name)
        val tests = Goals.tests(file, goal)
        assertEquals(listOf("countLines"), tests.map { it.name })
        assertEquals(3, tests.single().text.lines().size)
        assertEquals("test \"countLines\" {\n    try std.testing.expectEqual(what_you_expect, countLines(...));\n}", Goals.testTemplate(goal))
    }

    @Test
    fun testsRunAndTheirFailuresAreReported() {
        val zig = ZigCompiler("zig")
        val source = "const std = @import(\"std\");\nfn f(x: u32) u32 { return x + 1; }\n" +
            "test \"f adds\" { try std.testing.expectEqual(2, f(1)); }\ntest \"f wrong\" { try std.testing.expectEqual(5, f(1)); }\n"
        assertEquals(true, zig.runTests(source, listOf("f adds")).passed)
        val failed = zig.runTests(source, listOf("f wrong"))
        assertEquals(false, failed.passed)
        org.junit.Assert.assertTrue(failed.failures, "expected 5, found 2" in failed.failures)
        // Which check failed, so the model knows the input that went wrong.
        org.junit.Assert.assertTrue(failed.failures, "at: test \"f wrong\" { try std.testing.expectEqual(5, f(1)); }" in failed.failures)
        org.junit.Assert.assertFalse(failed.failures, "the following test command" in failed.failures)
        assertEquals("no test ran", false, zig.runTests(source, listOf("nothing")).passed)
        // Every check with what the code gave, not only the first that failed.
        val lines = zig.runTests("const std = @import(\"std\");\npub fn countLines(text: []const u8) usize {\n" +
            "    var n: usize = 0;\n    for (text) |c| { if (c == '\\n') n += 1; }\n    return n + 1;\n}\n" +
            "test \"countLines\" {\n    try std.testing.expectEqual(3, countLines(\"a\\nb\\nc\"));\n" +
            "    try std.testing.expectEqual(2, countLines(\"a\\nb\\n\"));\n    try std.testing.expectEqual(0, countLines(\"\"));\n}\n",
            listOf("countLines")).failures
        org.junit.Assert.assertTrue(lines, "passes: try std.testing.expectEqual(3, countLines(\"a\\nb\\nc\"));" in lines &&
            "FAILS:  try std.testing.expectEqual(0, countLines(\"\"));  -> your code gave 1" in lines)
        // The same through an alias of std.testing.
        val aliased = zig.runTests("const std = @import(\"std\");\nconst t = std.testing;\nfn half(n: u32) u32 {\n    return n / 2 + 1;\n}\n" +
            "test \"half\" {\n    try t.expectEqual(2, half(4));\n    try t.expect(half(0) == 0);\n}\n", listOf("half")).failures
        org.junit.Assert.assertTrue(aliased, "FAILS:  try t.expectEqual(2, half(4));  -> your code gave 3" in aliased &&
            "FAILS:  try t.expect(half(0) == 0);" in aliased)
        // A string that differs: both strings, so the model sees what its code made.
        val strings = zig.runTests("const std = @import(\"std\");\nfn j() []const u8 { return \"a,b, c\"; }\n" +
            "test \"j\" { try std.testing.expectEqualStrings(\"a, b, c\", j()); }\n", listOf("j"))
        org.junit.Assert.assertTrue(strings.failures, "expected this output" in strings.failures &&
            "\na, b, c\n" in strings.failures && "instead found this" in strings.failures && "\na,b, c" in strings.failures)
    }

    /** The std names in the plan prompt: current ones only, and few enough for a small context. */
    @Test
    fun thePlanPromptListsStdsCurrentFunctions() {
        val names = Goals.stdNames(ZigCompiler("zig").stdApi!!)
        File("build/std-names.txt").writeText(names)
        org.junit.Assert.assertTrue(names, "splitScalar" in names && "allocUpperString" in names && "dupe" in names)
        org.junit.Assert.assertFalse("deprecated split is not offered", Regex("""\bsplit\b""").containsMatchIn(names))
        org.junit.Assert.assertTrue("${names.length} characters", names.length < 6000)
    }

    /** A case the tests don't try yet, from the function's header: empty input, no answer, a failure. */
    @Test
    fun aMissingTestIsSuggested() {
        fun suggestion(file: String): Pair<String, String>? {
            val lines = file.lines()
            val goal = Goals.find(lines).single()
            return Goals.missingTest(goal, Goals.tests(lines, goal))
        }
        val count = "const std = @import(\"std\");\npub fn countLines(text: []const u8) usize {\n    // goal: count lines\n}\n" +
            "test \"countLines\" {\n    try std.testing.expectEqual(3, countLines(\"a\\nb\\nc\"));\n}\n"
        val empty = suggestion(count)!!
        org.junit.Assert.assertTrue(empty.first, "empty text" in empty.first)
        assertEquals("    try std.testing.expectEqual(what_you_expect, countLines(\"\"));", empty.second)
        assertEquals(null, suggestion(count.removeSuffix("}\n") + "    try std.testing.expectEqual(0, countLines(\"\"));\n}\n"))
        val largest = "const std = @import(\"std\");\npub fn largest(numbers: []const i32) ?i32 {\n    // goal: the largest\n}\n" +
            "test \"largest\" {\n    try std.testing.expectEqual(@as(?i32, 9), largest(&.{ 3, 9 }));\n}\n"
        assertEquals("    try std.testing.expectEqual(what_you_expect, largest(&.{}));", suggestion(largest)!!.second)
        val withEmpty = largest.replace("largest(&.{ 3, 9 }));", "largest(&.{ 3, 9 }));\n    try std.testing.expectEqual(@as(?i32, 7), largest(&.{}));")
        assertEquals("    try std.testing.expect(largest(...) == null);", suggestion(withEmpty)!!.second)
        val age = "const std = @import(\"std\");\npub fn parseAge(gpa: std.mem.Allocator, n: u32) !u8 {\n    // goal: the age\n}\n" +
            "test \"parseAge\" {\n    try std.testing.expectEqual(42, try parseAge(std.testing.allocator, 42));\n}\n"
        assertEquals("    try std.testing.expectError(error.WhatGoesWrong, parseAge(std.testing.allocator, ...));", suggestion(age)!!.second)
        val point = "const std = @import(\"std\");\nconst P = struct {\n    x: i32,\n    pub fn far(self: P, xs: []const i32) bool {\n" +
            "        // goal: far\n    }\n};\ntest \"far\" {\n    try std.testing.expect((P{ .x = 1 }).far(&.{ 1 }));\n}\n"
        assertEquals("    try std.testing.expectEqual(what_you_expect, value.far(&.{}));", suggestion(point)!!.second)
    }

    /** A new plan that changes a line the learner wrote says which line, and what goes there. */
    @Test
    fun aLineThatMustChangeIsPointedAt() {
        val lines = "pub fn f(text: []const u8) usize {\n    // goal: count\n    var n: usize = 1;\n    return n;\n}".lines()
        val goal = Goals.find(lines).single()
        val plan = Plan(listOf(PlanLine("    var n: usize = 0;", "Start at zero."), PlanLine("    return n;", "Give it back.")))
        assertEquals(null, Goals.step(goal, plan))
        val step = Goals.rework(goal, plan)!!
        assertEquals(3, step.replaces)
        assertEquals("    var n: usize = 0;", step.example)
        org.junit.Assert.assertTrue(step.step, step.step.startsWith("To pass all your tests, line 3 has to change"))
    }

    /** Plans are kept on disk between IDE runs, one file per zig version and model. */
    @Test
    fun plansAreKeptOnDisk() {
        val dir = java.nio.file.Files.createTempDirectory("zigdym-plans").toFile()
        try {
            val lines = "pub fn f() u8 {\n    // goal: one\n}\ntest \"f\" {\n    try @import(\"std\").testing.expectEqual(1, f());\n}".lines()
            val goal = Goals.find(lines).single()
            val tests = Goals.tests(lines, goal)
            Goals.forget()
            Goals.useStore(dir, "0.17.1", "qwen3:14b")
            Goals.remember(Goals.planKey(goal, tests), Plan(listOf(PlanLine("    return 1;", "Give back one."))))
            Goals.forget()
            assertEquals(null, Goals.cached(goal, tests))
            Goals.useStore(dir, "0.17.1", "qwen3:14b")
            assertEquals("    return 1;", Goals.cached(goal, tests)!!.example)
            Goals.useStore(dir, "0.17.1", "another-model")
            assertEquals(null, Goals.cached(goal, tests))
        } finally {
            Goals.forget()
            dir.deleteRecursively()
        }
    }

    /** "unused function parameter" is told with the parameter's name, read at zig's column. */
    @Test
    fun anUnusedParameterIsNamed() {
        val zig = ZigCompiler("zig")
        val source = "const std = @import(\"std\");\npub fn cap(gpa: std.mem.Allocator, text: []const u8) usize {\n    return text.len;\n}\n" +
            "test { _ = cap(std.testing.allocator, \"a\"); }\n"
        val error = zig.check(source).errors.single { it.message == "unused function parameter" }
        assertEquals("\nThe parameter `gpa` isn't used: your lines must use it, as the function's header stays as it is.",
            Goals.unusedParameter(error, source.split("\n")))
    }

    /** A block given as one line is split into its lines; a '\n' inside a literal stays one line. */
    @Test
    fun aBlockGivenAsOneLineIsSplit() {
        assertEquals(listOf("for (numbers) |num| {", "    total += num;", "}"), Goals.codeLines("for (numbers) |num| {\n    total += num;\n}"))
        assertEquals(listOf("var it = std.mem.splitScalar(u8, text, '\\n');"), Goals.codeLines("var it = std.mem.splitScalar(u8, text, '\n');"))
        assertEquals(listOf("const s = \"a\\n\\\"b\";", "x;"), Goals.codeLines("const s = \"a\n\\\"b\";\nx;"))
    }

    /** A std function the goal names is offered with its signature. */
    @Test
    fun aStdFunctionTheGoalNamesIsOffered() {
        val std = ZigCompiler("zig").stdApi!!
        val join = Goals.goalFunctions(std, "join the words with \", \" between them, like Ruby's words.join(\", \")")!!
        org.junit.Assert.assertTrue(join, "std.mem: pub fn join(allocator: Allocator, separator: []const u8" in join)
        // Any call the goal shows, in whatever language, without naming one.
        for (goal in listOf("join the words with \", \" between them, as words.join(\", \") does", "join the words with \", \", like \", \".join(words)")) {
            org.junit.Assert.assertTrue(goal, "pub fn join(" in Goals.goalFunctions(std, goal).orEmpty())
        }
        assertEquals(null, Goals.goalFunctions(std, "join the words with \", \" between them"))
        assertEquals(null, Goals.goalFunctions(std, "count the vowels (a, e, i, o, u) in the word"))
    }

    /** A string a test didn't get, said in words: what is extra, missing or different. */
    @Test
    fun aDifferentStringIsSaidInWords() {
        val failures = "1/1 check.test.joinWords...\n====== expected this output: =========\na, b, c\n======== instead found this: =========\n" +
            "a, b, c,\nFAIL (TestExpectedEqual)\nat: try std.testing.expectEqualStrings(\"a, b, c\", s);"
        assertEquals("The string your code made is \"a, b, c,\" (8 characters); the test expects \"a, b, c\" (7). " +
            "Yours has \",\" too many at the end.", Goals.stringDifference(failures))
        val differs = Goals.stringDifference("====== expected this output: =========\na, b\n======== instead found this: =========\na,b\nFAIL (x)")!!
        org.junit.Assert.assertTrue(differs, "first differ at character 3" in differs)
        assertEquals(null, Goals.stringDifference("expected 5, found 2"))
    }

    /** What a plan that doesn't compile is told: the real names near the one it got wrong. */
    @Test
    fun aWrongStdNameIsAnsweredWithTheRealSignatures() {
        val std = ZigCompiler("zig").stdApi!!
        val split = std.facts("root source file struct 'mem' has no member named 'split'", "var parts = std.mem.split(u8, text, \",\");")!!
        org.junit.Assert.assertTrue(split, "pub fn splitScalar(" in split)
        // The allocator the function receives is where alloc and dupe are.
        val alloc = std.facts("root source file struct 'mem' has no member named 'allocate'", "const out = try std.mem.allocate(u8, n);",
            paramTypes = listOf("mem.Allocator"))!!
        org.junit.Assert.assertTrue(alloc, "pub fn alloc(" in alloc)
        val dupe = std.facts("root source file struct 'mem' has no member named 'dupe'", "const out = try std.mem.dupe(u8, text);",
            paramTypes = listOf("mem.Allocator"))!!
        org.junit.Assert.assertTrue(dupe, "pub fn dupe(" in dupe)
    }

    /**
     * ZIGDYM_GOALS=<model>: a learner who types each step's line where it goes, from an empty function to
     * "done", for every case in testData/goals; then the case's test must pass. Written to build/live-goals.txt.
     */
    @Test
    fun liveGoals() {
        val model = System.getenv("ZIGDYM_GOALS")
        Assume.assumeTrue(model != null)
        val ollama = Ollama(System.getenv("ZIGDYM_OLLAMA") ?: "http://localhost:11434", model!!)
        val zig = ZigCompiler("zig")
        val version = zig.version()
        val report = StringBuilder()
        var passed = 0
        // ZIGDYM_GOAL_DIR=goals-new: goals written after the tuning, never tuned on.
        val cases = File("src/test/testData/" + (System.getenv("ZIGDYM_GOAL_DIR") ?: "goals")).listFiles()!!.sorted()
            .filter { c -> System.getenv("ZIGDYM_GOAL")?.let { it == c.nameWithoutExtension } ?: true }
        Goals.log = { report.append(it.lines().joinToString("\n") { l -> "     ~ $l" } + "\n") }
        for (case in cases) {
            Goals.forget()
            val (code, test) = case.readText().split("// ---- hidden from the model\n")
            var lines = code.trimEnd().lines()
            var steps = 0
            var slowest = 0L
            var done = false
            report.append("== ${case.nameWithoutExtension}\n")
            while (steps < MAX_STEPS) {
                val goal = Goals.find(lines).single()
                val start = System.nanoTime()
                val step = Goals.next(goal, lines, ollama, zig, version)
                val ms = (System.nanoTime() - start) / 1_000_000
                slowest = maxOf(slowest, ms)
                if (step == null) {
                    report.append("  no plan that compiles ($ms ms)\n")
                    break
                }
                if (step.done) {
                    done = true
                    break
                }
                steps++
                report.append("  $steps ($ms ms) ${step.step}\n      > ${step.example.trim()}\n")
                lines = lines.subList(0, step.after) + step.example + lines.subList(step.after, lines.size)
            }
            val file = File.createTempFile("goal", ".zig")
            file.writeText(lines.joinToString("\n") + "\n" + test)
            val run = ProcessBuilder("zig", "test", file.path).redirectErrorStream(true).start()
            val output = run.inputStream.bufferedReader().readText()
            val ok = run.waitFor() == 0
            file.delete()
            if (ok) passed++
            report.append("  -> ${if (ok) "PASS" else "FAIL"} after $steps steps${if (done) "" else " (not done)"}; slowest $slowest ms\n")
            report.append(lines.joinToString("\n") { "     | $it" } + "\n")
            if (!ok) report.append(output.lines().filter { "error" in it || "expected" in it }.take(3).joinToString("\n") { "     ! $it" } + "\n")
        }
        report.append("# passed $passed of ${cases.size}\n")
        File("build/live-goals.txt").writeText(report.toString())
        println("passed $passed of ${cases.size}")
    }

    private companion object {
        const val MAX_STEPS = 25
    }
}
