package zigdym

import com.google.gson.Gson
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Uses the real zig compiler and a scripted stand-in for Ollama. */
class DidYouMeanTest : BasePlatformTestCase() {
    private val broken = """
        pub fn main() void {
            var intro: [100]u8 = .{"0" ** intro.len};
            _ = &intro;
        }
    """.trimIndent()
    private val fixed = broken.replace(""".{"0" ** intro.len}""", "@splat('0')")

    private lateinit var ollama: HttpServer
    private val requests = AtomicInteger()
    private var replies = listOf<String>()
    /** The idea the fake model picks for a mistake no pattern explains, and whether it then says it fits. */
    private var pick = "none"
    private var fits = false
    /** What the model answers when asked to review a function. */
    private var review = """{"changes": []}"""
    private val reviews = AtomicInteger()
    /** What the model answers when asked to rewrite a whole function. */
    private var functionReply = ""

    private val bodies = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Map<*, *>>>())

    override fun setUp() {
        super.setUp()
        ollama = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        ollama.createContext("/api/generate") { exchange ->
            bodies += "generate" to Gson().fromJson(exchange.requestBody.reader().readText(), Map::class.java)
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        ollama.createContext("/api/chat") { exchange ->
            val request = Gson().fromJson(exchange.requestBody.reader().readText(), Map::class.java)
            bodies += "chat" to request
            val content = if ("pick the\none idea" in request["messages"].toString()) {
                Gson().toJson(mapOf("idea" to pick))
            } else if ("Would doing what the explanation says" in request["messages"].toString()) {
                Gson().toJson(mapOf("fits" to fits))
            } else if ("You review" in request["messages"].toString()) {
                reviews.incrementAndGet()
                review
            } else if ("Return the whole function" in request["messages"].toString()) {
                Gson().toJson(mapOf("function" to functionReply, "reason" to "ArrayList takes the allocator in each call."))
            } else {
                val reply = replies[minOf(requests.getAndIncrement(), replies.lastIndex)]
                Gson().toJson(mapOf("replacement" to reply, "reason" to "because"))
            }
            val body = Gson().toJson(mapOf("message" to mapOf("content" to content))).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        ollama.createContext("/api/show") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        ollama.start()
        DidYouMeanSettings.get().loadState(DidYouMeanSettings.Values().apply {
            ollamaUrl = "http://127.0.0.1:${ollama.address.port}"
        })
        DidYouMeanService.store.clear()
        LearningProgress.get().reset()
        Learning.forget()
        project.service<DidYouMeanService>().forgetAnswers() // the light test project is shared between tests
    }

    override fun tearDown() {
        try {
            ollama.stop(0)
            DidYouMeanSettings.get().loadState(DidYouMeanSettings.Values())
            DidYouMeanService.store.clear()
            LearningProgress.get().reset()
        } finally {
            super.tearDown()
        }
    }

    private fun zig() = ZigCompiler(DidYouMeanSettings.get().findZig()!!)

    fun testStages() {
        assertEquals(Stage.PARSE, zig().check(broken).stage)
        assertEquals(Stage.AST, zig().check(broken.replace(""".{"0" ** intro.len}""", "@splat(intro.len)")).stage)
        assertEquals(Stage.TYPES, zig().check("pub fn f(a: ?u32) u32 {\n    return a;\n}\n").stage)
        assertEquals(Stage.CLEAN, zig().check(fixed).stage)
    }

    fun testErrorInsideStdIsTracedToCaller() {
        val source = "const std = @import(\"std\");\npub fn f(x: u32) void {\n    std.debug.print(\"{d}\", x);\n}\n"
        assertEquals(3, zig().check(source).errors.first().line)
    }

    fun testFixThatBreaksAnotherLineIsRejected() {
        val source = "pub fn f() u32 {\n    let x: u32 = 5;\n    return x;\n}\n"
        val before = zig().check(source)
        val bad = zig().check(source.replace("let x: u32 = 5;", "const y: u32 = 5;"))
        val good = zig().check(source.replace("let x", "const x"))
        assertTrue(zig().isFixed(before, good, 2, "    let x: u32 = 5;"))
        assertFalse(zig().isFixed(before, bad, 2, "    let x: u32 = 5;"))
    }

    /** A one-line fix that leaves its own construct broken below isn't a fix: the old arms were still there. */
    fun testSyntaxErrorTheFixLeftInItsFunctionIsNotHidden() {
        val source = "pub fn grade(n: u8) u8 {\n    return match n {\n        1 => 10,\n        _ => 0,\n    };\n}\n"
        val before = zig().check(source)
        val half = source.replace("    return match n {", "    return if (n == 1) 10 else 0;")
        assertFalse(zig().isFixed(before, zig().check(half), 2, "    return match n {", half))
        // A second, unrelated syntax error in another function was only hidden.
        val two = "pub fn a() void {\n    let x = 1;\n    _ = x;\n}\n\npub fn b() void {\n    let y = 2;\n    _ = y;\n}\n"
        val oneFixed = two.replaceFirst("let x", "const x")
        assertTrue(zig().isFixed(zig().check(two), zig().check(oneFixed), 2, "    let x = 1;", oneFixed))
    }

    fun testSuggestionAppearsAndApplies() {
        // First answer is stale Zig that no longer compiles, so it must be retried and never shown.
        replies = listOf("var intro: [100]u8 = [_]u8{'0'} ** 100;", "var intro: [100]u8 = @splat('0');")
        assertSuggested(broken, "intro.len", "var intro: [100]u8 = @splat('0');", fixed)
        assertEquals(2, requests.get())
    }

    /** With a Zig language plugin installed this is a syntax error, where IDEs skip external checks by default. */
    fun testSuggestionAppearsDespiteSyntaxErrors() {
        replies = listOf("const x: u32 = 5;")
        val source = "pub fn f() u32 {\n    let x: u32 = 5;\n    return x;\n}\n"
        assertSuggested(source, "let", "const x: u32 = 5;", source.replace("let", "const"))
    }

    fun testSavedFixIsReusedForOtherNamesWithoutTheModel() {
        replies = listOf("var intro: [100]u8 = @splat('0');")
        assertSuggested(broken, "intro.len", "var intro: [100]u8 = @splat('0');", fixed)
        assertEquals(1, requests.get())

        val renamed = broken.replace("intro", "init")
        assertSuggested(renamed, "init.len", "var init: [100]u8 = @splat('0');", fixed.replace("intro", "init"), "other.zig")
        assertEquals("the saved fix was used", 1, requests.get())
    }

    fun testRejectedFixIsNotSuggestedAgain() {
        val source = "pub fn f() u32 {\n    let x: u32 = 5;\n    return x;\n}\n"
        replies = listOf("const x: u32 = 5;")
        highlightAndWait(source)
        myFixture.editor.caretModel.moveToOffset(source.indexOf("let"))
        myFixture.launchAction(myFixture.findSingleIntention("Don't suggest this again"))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertFalse(suggested("Did you mean: const x"))

        // The model keeps proposing it for the same mistake elsewhere, but it stays hidden.
        highlightAndWait(source.replace("x", "y"), "other.zig")
        assertFalse(suggested("Did you mean: const y"))
        assertTrue("the model was asked again", requests.get() > 1)
    }

    /** Learning mode marks the line at once, then Alt+Enter gives a hint, the idea, and only then the fix. */
    fun testLearningModeStepsFromAHintToTheFix() {
        DidYouMeanSettings.get().state.learningMode = true
        replies = listOf("    return items.len;")
        val source = "pub fn count(items: []const i32) usize {\n    return items.length;\n}\n"
        myFixture.configureByText("main.zig", source)
        // Marked before the model has answered.
        assertTrue(myFixture.doHighlighting().any { it.description?.startsWith("no member named 'length'") == true })
        highlightAndWait()
        myFixture.editor.caretModel.moveToOffset(source.indexOf("length"))
        assertTrue("no fix before the hints", myFixture.availableIntentions.none { it.text.startsWith("Did you mean") })
        myFixture.launchAction(myFixture.findSingleIntention("Give me a hint"))
        myFixture.launchAction(myFixture.findSingleIntention("Explain the idea behind this"))
        myFixture.launchAction(myFixture.findSingleIntention("Did you mean: return items.len;"))
        assertEquals(source.replace("items.length", "items.len"), myFixture.editor.document.text)
    }

    /** Without a fix, the mistake is still marked and explained, and the last step is an example. */
    fun testLearningModeExplainsWhatTheModelCantFix() {
        DidYouMeanSettings.get().state.learningMode = true
        replies = listOf("nonsense")
        val source = "pub fn isAdmin(role: []const u8) bool {\n    return role == \"admin\";\n}\n"
        highlightAndWait(source)
        assertTrue(myFixture.doHighlighting().any { it.description?.startsWith("cannot compare strings with ==") == true })
        myFixture.editor.caretModel.moveToOffset(source.indexOf("role =="))
        myFixture.launchAction(myFixture.findSingleIntention("Give me a hint"))
        myFixture.launchAction(myFixture.findSingleIntention("Explain the idea behind this"))
        myFixture.launchAction(myFixture.findSingleIntention("Show an example"))
        assertEquals("nothing was changed", source, myFixture.editor.document.text)
    }

    /** Each mistake fixed alone takes some help away: first the fix, then the hints, until "I'm stuck". */
    fun testLearningHelpFadesAsTheLearnerFixesMistakesAlone() {
        DidYouMeanSettings.get().state.learningMode = true
        replies = listOf("    return items.len;")
        val broken = "pub fn count(items: []const i32) usize {\n    return items.length;\n}\n"
        val fixed = broken.replace("items.length", "items.len")
        fun mark() = myFixture.doHighlighting().single { it.description?.startsWith("no member named 'length'") == true }.description!!
        fun type(text: String) {
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.setText(text) }
            com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
            highlightAndWait()
        }

        highlightAndWait(broken)
        assertTrue(mark().endsWith("Alt+Enter: a hint"))
        type(fixed)
        assertEquals(1, LearningProgress.get().fixedAlone("slice-len"))

        // Once: the hints, but an example where the fix was.
        type(broken.replace("items", "list"))
        assertTrue(mark().contains("You fixed this once before"))
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("length"))
        myFixture.launchAction(myFixture.findSingleIntention("Give me a hint"))
        myFixture.launchAction(myFixture.findSingleIntention("Explain the idea behind this"))
        assertTrue(myFixture.availableIntentions.none { it.text.startsWith("Did you mean") })
        myFixture.launchAction(myFixture.findSingleIntention("Show an example"))
        type(fixed.replace("items", "list"))
        assertEquals(2, LearningProgress.get().fixedAlone("slice-len"))

        // Twice: only the mark, until the learner is stuck.
        type(broken.replace("items", "xs"))
        assertTrue(mark().contains("You fixed this 2 times before"))
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("length"))
        myFixture.launchAction(myFixture.findSingleIntention("I'm stuck: give me a hint"))
        assertEquals(Help.NO_FIX, LearningProgress.get().help("slice-len"))
        myFixture.findSingleIntention("Explain the idea behind this")
    }

    /** The plugin's fix isn't the learner's: the help stays. */
    fun testApplyingThePluginsFixDoesNotCountAsLearned() {
        DidYouMeanSettings.get().state.learningMode = true
        replies = listOf("    return items.len;")
        val source = "pub fn total(items: []const i32) usize {\n    return items.length;\n}\n"
        highlightAndWait(source)
        myFixture.editor.caretModel.moveToOffset(source.indexOf("length"))
        myFixture.launchAction(myFixture.findSingleIntention("Give me a hint"))
        myFixture.launchAction(myFixture.findSingleIntention("Explain the idea behind this"))
        myFixture.launchAction(myFixture.findSingleIntention("Did you mean: return items.len;"))
        highlightAndWait()
        assertEquals(0, LearningProgress.get().fixedAlone("slice-len"))
    }

    /** No pattern knows C's NULL: the model picks the idea, and the learner is told the model chose it. */
    fun testLearningModeAsksTheModelForAnIdeaNoPatternFound() {
        DidYouMeanSettings.get().state.learningMode = true
        replies = listOf("    return null;")
        pick = "nil"
        fits = true
        val source = "pub fn find() ?u32 {\n    return NULL;\n}\n"
        highlightAndWait(source)
        val mark = myFixture.doHighlighting().single { it.description?.startsWith("use of undeclared identifier 'NULL'") == true }
        assertTrue(mark.description!!.endsWith("Alt+Enter: a hint"))
        myFixture.editor.caretModel.moveToOffset(source.indexOf("NULL"))
        myFixture.launchAction(myFixture.findSingleIntention("Give me a hint"))
        val step = myFixture.findSingleIntention("Explain the idea behind this")
        assertTrue(Learning.explanation(Concepts.all.single { it.id == "nil" }, null, true, pickedByModel = true).contains("The model chose this idea"))
        myFixture.launchAction(step)
    }

    /** The model picked an idea but then said it doesn't fit: only the compiler's message, no lesson. */
    fun testAnIdeaTheModelDoubtsIsNotTaught() {
        DidYouMeanSettings.get().state.learningMode = true
        replies = listOf("    return null;")
        pick = "nil"
        fits = false
        val source = "pub fn find() ?u32 {\n    return NULL;\n}\n"
        highlightAndWait(source)
        val mark = myFixture.doHighlighting().single { it.description?.startsWith("use of undeclared identifier 'NULL'") == true }
        assertFalse(mark.description!!.contains("Alt+Enter"))
        myFixture.editor.caretModel.moveToOffset(source.indexOf("NULL"))
        assertTrue(myFixture.availableIntentions.none { it.text == "Give me a hint" })
    }

    private fun highlightAndWait(source: String, name: String = "main.zig") {
        myFixture.configureByText(name, source)
        highlightAndWait()
    }

    /** Highlights the open file and waits for the model's answers and the compiler's checks. */
    private fun highlightAndWait() {
        myFixture.doHighlighting()
        val service = project.service<DidYouMeanService>()
        PlatformTestUtil.waitWithEventsDispatching("model request never finished", {
            !service.isBusy(myFixture.file.virtualFile)
        }, 20)
    }

    private fun suggested(title: String) = myFixture.doHighlighting().any { it.description?.startsWith(title) == true }

    private fun assertSuggested(source: String, caretAt: String, line: String, expected: String, name: String = "main.zig") {
        val title = "Did you mean: $line"
        highlightAndWait(source, name)
        assertTrue(suggested(title))

        myFixture.editor.caretModel.moveToOffset(source.indexOf(caretAt))
        myFixture.checkPreviewAndLaunchAction(myFixture.findSingleIntention(title))
        myFixture.checkResult(expected)
    }

    fun testModelIsLoadedWhenEditingZigWithTheSameOptions() {
        replies = listOf("var intro: [100]u8 = @splat('0');")
        highlightAndWait(broken)
        val load = bodies.first { it.first == "generate" }.second
        val chat = bodies.first { it.first == "chat" }.second
        assertEquals("30m", load["keep_alive"])
        assertEquals(load["keep_alive"], chat["keep_alive"])
        // A different context size would make Ollama load the model a second time.
        assertEquals((load["options"] as Map<*, *>)["num_ctx"], (chat["options"] as Map<*, *>)["num_ctx"])
    }

    fun testModelIsUnloadedOnExitOnlyWhenKeptUntilThen() {
        highlightAndWait("pub fn f() void {}\n")
        PlatformTestUtil.waitWithEventsDispatching("model never loaded", { DidYouMeanService.loaded != null }, 10)
        UnloadModel().appWillBeClosed(false)
        assertTrue(bodies.none { it.second["keep_alive"] == 0.0 })

        DidYouMeanSettings.get().state.keepLoadedMinutes = -1
        UnloadModel().appWillBeClosed(false)
        assertEquals(0.0, bodies.last().second["keep_alive"])
    }

    fun testOutdatedCodeIsPointedOutAndFixed() {
        val source = "const std = @import(\"std\");\npub fn f(b: []u8) ![]u8 {\n    return std.fmt.bufPrint(b, \"{d}\", .{1});\n}\n"
        replies = listOf("return std.mem.print(b, \"{d}\", .{1});")
        val service = project.service<DidYouMeanService>()
        myFixture.configureByText("main.zig", source)
        myFixture.doHighlighting() // starts building the std copy
        PlatformTestUtil.waitWithEventsDispatching("std copy never built", { !service.isBuildingOutdatedStd() }, 120)
        highlightAndWait(source)

        val mark = myFixture.doHighlighting().single { it.description?.contains("Outdated: ") == true }
        assertEquals(com.intellij.lang.annotation.HighlightSeverity.WEAK_WARNING, mark.severity)
        assertTrue(mark.description, mark.description.contains("Deprecated in favor of `mem.print`."))
        assertTrue(mark.description, mark.description.startsWith("Did you mean: return std.mem.print("))

        myFixture.editor.caretModel.moveToOffset(source.indexOf("bufPrint"))
        myFixture.launchAction(myFixture.findSingleIntention("Did you mean: return std.mem.print(b, \"{d}\", .{1});"))
        myFixture.checkResult(source.replace("std.fmt.bufPrint(", "std.mem.print("))
    }

    /** As written in a real project: the model drops the field's ',' and comment. */
    fun testStructFieldFixKeepsItsCommaAndComment() {
        val source = "const S = struct {\n    _pad: [3]u8 = [_]u8{0} ** 3, // zero padding\n};\npub fn f() S {\n    return .{};\n}\n"
        replies = listOf("_pad: [3]u8 = @splat(0)")
        assertSuggested(source, "_pad", "_pad: [3]u8 = @splat(0), // zero padding", source.replace("[_]u8{0} ** 3", "@splat(0)"))
    }

    fun testWorkingCodeGetsTheCurrentWayWithoutTheModel() {
        val source = "pub fn f() [4]u8 {\n    var buf: [4]u8 = undefined;\n    for (&buf) |*b| b.* = 0; // clear\n    return buf;\n}\n"
        val service = project.service<DidYouMeanService>()
        myFixture.configureByText("main.zig", source)
        myFixture.doHighlighting() // starts building the std copy, if needed
        PlatformTestUtil.waitWithEventsDispatching("std copy never built", { !service.isBuildingOutdatedStd() }, 120)
        highlightAndWait(source)

        val mark = myFixture.doHighlighting().single { it.description?.startsWith("Did you mean: @memset") == true }
        assertEquals(com.intellij.lang.annotation.HighlightSeverity.WEAK_WARNING, mark.severity)
        assertTrue(mark.description, mark.description.contains("instead of a loop"))
        assertEquals("no model needed", 0, requests.get())

        myFixture.editor.caretModel.moveToOffset(source.indexOf("for ("))
        myFixture.launchAction(myFixture.findSingleIntention("Did you mean: @memset(&buf, 0); // clear"))
        myFixture.checkResult(source.replace("for (&buf) |*b| b.* = 0;", "@memset(&buf, 0);"))
    }

    fun testEditedFunctionIsReviewedAndTheRewriteLearned() {
        val source = "pub fn biggest(a: u32, b: u32) u32 {\n    _ = b;\n    return a;\n}\n"
        val edited = "pub fn biggest(a: u32, b: u32) u32 {\n    return if (a > b) a else b; // larger\n}\n"
        review = Gson().toJson(mapOf("changes" to listOf(
            // Wrong ones, which must not be shown: another value, and a builtin that doesn't exist.
            mapOf("line" to 2, "original" to "return if (a > b) a else b;", "replacement" to "return @max(a, 1);", "reason" to "x"),
            mapOf("line" to 2, "original" to "return if (a > b) a else b;", "replacement" to "return @maximum(a, b);", "reason" to "x"),
            mapOf("line" to 9, "original" to "return if (a > b) a else b;", "replacement" to "return @max(a, b)", "reason" to "`@max` returns the larger of `a` and `b`."),
        )))
        val service = project.service<DidYouMeanService>()
        myFixture.configureByText("main.zig", source)
        myFixture.doHighlighting() // the file as opened isn't reviewed, and the std copy starts building
        PlatformTestUtil.waitWithEventsDispatching("std copy never built", { !service.isBuildingOutdatedStd() }, 120)
        highlightAndWait()
        assertEquals("unedited code isn't reviewed", 0, reviews.get())

        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.setText(edited) }
        highlightAndWait()
        assertEquals(1, reviews.get())
        val title = "Did you mean: return @max(a, b); // larger"
        val mark = myFixture.doHighlighting().single { it.description?.startsWith("Did you mean") == true }
        assertEquals(com.intellij.lang.annotation.HighlightSeverity.WEAK_WARNING, mark.severity)
        assertEquals("$title\n${DidYouMeanService.REVIEW_NOTE}\n`@max` returns the larger of `a` and `b`.", mark.description)
        myFixture.editor.caretModel.moveToOffset(edited.indexOf("return"))
        myFixture.launchAction(myFixture.findSingleIntention(title))
        myFixture.checkResult(edited.replace("if (a > b) a else b", "@max(a, b)"))

        // The same line in another file, not even edited, is rewritten without the model.
        val other = "pub fn most(x: u8, y: u8) u8 {\n    return if (x > y) x else y;\n}\n"
        myFixture.configureByText("other.zig", other)
        highlightAndWait()
        assertTrue(suggested("Did you mean: return @max(x, y);\n${DidYouMeanService.REVIEW_NOTE}\n`@max` returns the larger of `x` and `y`."))
        assertEquals(1, reviews.get())
    }

    /** As a programmer used to older Zig writes it: no one line can be fixed on its own, and no model is needed. */
    fun testContainerThatKeptItsAllocatorIsUpdatedWithoutTheModel() {
        val source = """
            const std = @import("std");
            const Row = struct { n: u32 };
            pub fn count(allocator: std.mem.Allocator) !usize {
                var rows = try std.ArrayList(Row).init(allocator);
                defer rows.deinit();
                try rows.append(.{ .n = 1 });
                return rows.items.len;
            }

        """.trimIndent()
        val fixed = source.replace("var rows = try std.ArrayList(Row).init(allocator)", "var rows: std.ArrayList(Row) = .empty")
            .replace("rows.deinit()", "rows.deinit(allocator)").replace("rows.append(.{", "rows.append(allocator, .{")
        assertSuggested(source, "init(", "rewrite count the current way (3 lines change)", fixed)
        assertEquals("no model needed", 0, requests.get())
    }

    /** Through an alias the rules don't follow: one-line fixes fail, so the model rewrites the function. */
    fun testWholeFunctionIsRewrittenWhenNoOneLineFixWorks() {
        val source = """
            const std = @import("std");
            const Row = struct { n: u32 };
            const Rows = std.ArrayList(Row);
            pub fn count(allocator: std.mem.Allocator) !usize {
                var rows = try Rows.init(allocator);
                defer rows.deinit();
                try rows.append(.{ .n = 1 });
                return rows.items.len;
            }

        """.trimIndent()
        val fixed = source.replace("var rows = try Rows.init(allocator)", "var rows: Rows = .empty")
            .replace("rows.deinit()", "rows.deinit(allocator)").replace("rows.append(.{", "rows.append(allocator, .{")
        replies = listOf("var rows: Rows = .empty;") // leaves allocator unused, so it's rejected
        // The model leaves out the indentation; zig fmt puts it back.
        functionReply = listOf(
            "pub fn count(allocator: std.mem.Allocator) !usize {",
            "var rows: Rows = .empty;",
            "defer rows.deinit(allocator);",
            "try rows.append(allocator, .{ .n = 1 });",
            "return rows.items.len;",
            "}",
        ).joinToString("\n")
        assertSuggested(source, "init(", "rewrite count the current way (3 lines change)", fixed)
        assertTrue("one-line fixes were tried first", requests.get() >= 3)
    }

    fun testOtherFilesAreIgnored() {
        replies = listOf("x")
        myFixture.configureByText("notes.txt", broken)
        myFixture.doHighlighting()
        Thread.sleep(1000)
        assertEquals(0, requests.get())
        assertTrue("the model isn't loaded for other files", bodies.isEmpty())
    }
}
