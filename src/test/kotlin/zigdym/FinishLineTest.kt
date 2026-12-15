package zigdym

import com.google.gson.Gson
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * In the IDE, with the real zig and a stand-in model: a pause on an unfinished line finds the ways zig
 * accepts, offered in completion and as "Finish: ..." intentions; and "Goal: suggest a test" adds a test
 * zig compiled.
 */
class FinishLineTest : BasePlatformTestCase() {
    private lateinit var model: StubServer
    private var answers = listOf<String>()

    private val array = """
        const std = @import("std");

        pub fn main() void {
            var intern: [100]u8 = undefined;
            intern = @splat(<caret>
            std.debug.print("{d}\n", .{intern[0]});
        }

    """.trimIndent()

    override fun setUp() {
        super.setUp()
        var chats = 0
        model = StubServer { path, _ ->
            if (path != "/api/chat") return@StubServer 200 to "{}"
            val content = answers.getOrElse(chats++) { answers.lastOrNull() ?: "{}" }
            200 to Gson().toJson(mapOf("message" to mapOf("content" to content)))
        }
        DidYouMeanSettings.get().loadState(DidYouMeanSettings.Values().apply {
            ollamaUrl = this@FinishLineTest.model.url
            typingDelayMs = 100
            checkOutdated = false
            suggestCurrentWay = false
            reviewEdited = false
            planGoalsAhead = false
            zlsPath = "/nonexistent/zls" // the rules alone, as without ZLS
        })
        Finish.forget()
        project.service<TypingHintService>().setFinished(null)
    }

    override fun tearDown() {
        try {
            model.close()
            DidYouMeanSettings.get().loadState(DidYouMeanSettings.Values())
            Learning.forget()
        } finally {
            super.tearDown()
        }
    }

    private fun pause() {
        val service = project.service<TypingHintService>()
        service.typed(myFixture.editor)
        PlatformTestUtil.waitWithEventsDispatching("no way to finish the line was found", { service.finishedFor(myFixture.editor) != null }, 60)
    }

    fun testAPauseFindsTheWaysAndAltEnterPutsOneIn() {
        myFixture.configureByText("main.zig", array)
        pause()
        val finished = project.service<TypingHintService>().finishedFor(myFixture.editor)!!
        assertEquals("    intern = @splat(0);", finished.found.first().line)
        myFixture.launchAction(myFixture.findSingleIntention("Finish: intern = @splat(0);"))
        assertEquals(array.replace("@splat(<caret>", "@splat(0);"), myFixture.editor.document.text)
    }

    fun testTheHintPutsInTheFirstWay() {
        myFixture.configureByText("main.zig", array)
        pause()
        val finished = project.service<TypingHintService>().finishedFor(myFixture.editor)!!
        // What Alt+Enter does while the hint shows.
        assertTrue(TypingHintService.replaceLine(project, myFixture.editor, finished.line, finished.text, finished.found.first().line))
        assertEquals(array.replace("@splat(<caret>", "@splat(0);"), myFixture.editor.document.text)
        assertFalse("not once the line has changed", TypingHintService.replaceLine(project, myFixture.editor, finished.line, finished.text, "x"))
    }

    fun testTheWaysComeFirstInCompletion() {
        myFixture.configureByText("main.zig", array.replace("@splat(<caret>", "@splat(<caret>)"))
        pause()
        val items = myFixture.completeBasic()
        val first = items?.first()
        if (first != null) {
            assertEquals("0);", first.lookupString)
            myFixture.lookup.currentItem = first
            myFixture.finishLookup('\n')
        }
        // The parenthesis the editor closed is part of the finished line, not left after it.
        assertTrue(myFixture.editor.document.text, "    intern = @splat(0);\n" in myFixture.editor.document.text)
    }

    fun testTypingOnDropsTheWays() {
        myFixture.configureByText("main.zig", array)
        pause()
        myFixture.type("7")
        assertNull(project.service<TypingHintService>().finishedFor(myFixture.editor))
        assertTrue(myFixture.availableIntentions.none { it.text.startsWith("Finish:") })
    }

    private val goalSource = """
        const std = @import("std");

        fn countArgs(args: []const [:0]const u8) usize {
            // goal: count the arguments<caret> after the program name
        }

        pub fn main(init: std.process.Init) !void {
            const args = try init.minimal.args.toSlice(init.arena.allocator());
            const n = countArgs(args);
            std.debug.print("{d}\n", .{n});
        }

    """.trimIndent()

    fun testAGoalWithoutATestGetsOneZigCompiled() {
        DidYouMeanSettings.get().state.learningMode = true
        val good = "test \"countArgs\" {\n    try std.testing.expectEqual(@as(usize, 2), countArgs(&[_][:0]const u8{ \"prog\", \"a\", \"b\" }));\n}"
        val wrong = "test \"countArgs\" {\n    try std.testing.expectEqual(@as(usize, 2), countArgs(\"prog a b\"));\n}"
        answers = listOf(Gson().toJson(mapOf("code" to wrong, "examples" to "")), Gson().toJson(mapOf("code" to good, "examples" to "")))
        myFixture.configureByText("main.zig", goalSource)
        myFixture.launchAction(myFixture.findSingleIntention(SuggestedTests.TITLE))
        PlatformTestUtil.waitWithEventsDispatching("no test was added", { good in myFixture.editor.document.text }, 60)
        assertTrue(myFixture.editor.document.text, "}\n\n$good\n\npub fn main" in myFixture.editor.document.text)
        // With a test, the suggestion is no longer offered.
        assertTrue(myFixture.availableIntentions.none { it.text == SuggestedTests.TITLE })
    }
}
