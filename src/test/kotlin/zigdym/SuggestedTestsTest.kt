package zigdym

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * A test suggested for a goal: from the goal, the function's header and where it's called; compiled by
 * the zig on PATH against the header (the body stubbed) before it is offered. The model is a stand-in.
 */
class SuggestedTestsTest {
    private val source = """
        const std = @import("std");

        fn countArgs(args: []const [:0]const u8) usize {
            // goal: count the arguments after the program name
        }

        pub fn main(init: std.process.Init) !void {
            const args = try init.minimal.args.toSlice(init.arena.allocator());
            const n = countArgs(args);
            std.debug.print("{d}\n", .{n});
        }

    """.trimIndent()
    private val lines = source.split("\n")
    private val goal = Goals.at(lines, 4)!!

    private val good = "test \"countArgs\" {\n    const args = &[_][:0]const u8{ \"prog\", \"a\", \"b\" };\n" +
        "    try std.testing.expectEqual(@as(usize, 2), countArgs(args));\n" +
        "    try std.testing.expectEqual(@as(usize, 0), countArgs(&[_][:0]const u8{\"prog\"}));\n}"
    /** Passes a string where the header wants a slice of strings: zig says no. */
    private val wrong = "test \"countArgs\" {\n    try std.testing.expectEqual(@as(usize, 2), countArgs(\"prog a b\"));\n}"

    /** A file in a folder of its own, as zig's working folder is the file's. */
    private fun zig(): ZigCompiler {
        val dir = Files.createTempDirectory("zigdym-goaltest").toFile().apply { deleteOnExit() }
        return ZigCompiler("zig", File(dir, "main.zig").apply { writeText(source); deleteOnExit() })
    }

    /** A model that answers each chat with the next of [answers] (code and examples). */
    private fun model(vararg answers: Pair<String, String>) = StubServer { path, body ->
        if (path != "/api/chat") return@StubServer 200 to "{}"
        @Suppress("UNCHECKED_CAST")
        val asked = (body["messages"] as List<Map<String, String>>).count { it["role"] == "user" }
        val (code, examples) = answers[minOf(asked - 1, answers.lastIndex)]
        200 to Gson().toJson(mapOf("message" to mapOf("content" to Gson().toJson(mapOf("code" to code, "examples" to examples)))))
    }

    @Test
    fun parametersOfAHeader() {
        assertEquals(listOf("args"), SuggestedTests.parameters("fn countArgs(args: []const [:0]const u8) usize {"))
        assertEquals(listOf("T", "a", "b"), SuggestedTests.parameters("pub fn eql(comptime T: type, a: []const T, b: fn (x: u8) void) bool {"))
        assertEquals(emptyList<String>(), SuggestedTests.parameters("fn f() void {"))
        assertEquals(listOf("p"), SuggestedTests.parameters("fn f(_: u8, noalias p: *u8) void {"))
    }

    @Test
    fun theBodyIsStubbedSoATestCompiles() {
        val (start, stop) = SuggestedTests.functionRange(lines, goal)!!
        assertEquals(3 to 5, start to stop)
        val stub = SuggestedTests.stubbed(lines, start, stop)
        assertEquals("    _ = args;", stub[3])
        assertTrue(stub[4], "@panic(" in stub[4])
        assertEquals("}", stub[5])
        assertEquals("pub fn main(init: std.process.Init) !void {", stub[7])
    }

    @Test
    fun callSitesComeWithTheLinesAroundThem() {
        val sites = SuggestedTests.callSites("countArgs", lines, 3, 5, emptyList(), null)
        assertEquals(1, sites.size)
        assertTrue(sites[0], sites[0].startsWith("In this file, line 9:"))
        assertTrue(sites[0], "const args = try init.minimal.args.toSlice(init.arena.allocator());" in sites[0])
        // ZLS's references in other files, with their lines around them.
        val other = Files.createTempFile("zigdym-caller", ".zig").toFile().apply { writeText("a\nb\nconst n = countArgs(x);\nc\n"); deleteOnExit() }
        val more = SuggestedTests.callSites("countArgs", lines, 3, 5, listOf(Zls.Reference(other, 3)), null)
        assertEquals("In ${other.name}, line 3:\na\nb\nconst n = countArgs(x);\nc", more[1])
    }

    @Test
    fun zigsErrorsAreFoundWhereverItNamesTheFile() {
        // zig names the file from its working folder or in full: either way, its errors are this file's.
        val stub = SuggestedTests.stubbed(lines, 3, 5).joinToString("\n") + "\n" + wrong + "\n"
        val errors = zig().compileTest(stub, listOf("countArgs"))
        val line = stub.split("\n").indexOfFirst { "prog a b" in it } + 1
        assertTrue(errors.toString(), errors.any { it.line == line && "expected type" in it.message })
        assertEquals(emptyList<ZigError>(), zig().compileTest(SuggestedTests.stubbed(lines, 3, 5).joinToString("\n") + "\n" + good + "\n", listOf("countArgs")))
    }

    @Test
    fun aGoalInMainSaysWhyItGetsNoTest() {
        val inMain = source.replace("    const n = countArgs(args);", "    // goal: return the method whose name is the argument\n    const n = countArgs(args);").split("\n")
        model("" to "").use { server ->
            val (test, why) = SuggestedTests.suggest(Goals.at(inMain, 9)!!, inMain, Ollama(server.url, "m"), zig(), "0.17.1", emptyList())
            assertNull(test)
            assertTrue(why, "a test can't call `main`" in why)
            assertEquals("no model asked", 0, server.seen.size)
        }
    }

    @Test
    fun aSuggestedTestIsCompiledByZigBeforeItIsOffered() {
        // The first answer doesn't compile against the header; the model is told so, and the second does.
        model(wrong to "", good to "two after the name").use { server ->
            val sites = SuggestedTests.callSites("countArgs", lines, 3, 5, null, null)
            val (test, why) = SuggestedTests.suggest(goal, lines, Ollama(server.url, "m"), zig(), "0.17.1", sites)
            assertEquals(why, good, test?.code)
            assertEquals("countArgs", test!!.name)
            assertFalse(test.needsStd)
            val chats = server.seen.filter { it.first == "/api/chat" }
            assertEquals(2, chats.size)
            @Suppress("UNCHECKED_CAST")
            val first = (chats[0].second["messages"] as List<Map<String, String>>)[1]["content"]!!
            // The model saw the goal, the header and where the function is called.
            assertTrue(first, "The goal: count the arguments after the program name" in first)
            assertTrue(first, "fn countArgs(args: []const [:0]const u8) usize {" in first)
            assertTrue(first, "const n = countArgs(args);" in first)
            @Suppress("UNCHECKED_CAST")
            val retry = (chats[1].second["messages"] as List<Map<String, String>>).last()["content"]!!
            assertTrue(retry, retry.startsWith("zig doesn't compile that test:\nline "))
            // Below the function, with a blank line between, and each check to confirm.
            val (at, insert) = SuggestedTests.insertion(lines, goal, test)!!
            val added = lines.toMutableList().also { it[at - 1] += insert }.joinToString("\n")
            assertTrue(added, "}\n\n$good\n\npub fn main" in added)
            val message = SuggestedTests.message(goal, test)
            assertTrue(message, "I added a test below <code>countArgs</code>" in message)
            assertTrue(message, "<li><code>try std.testing.expectEqual(@as(usize, 2), countArgs(args));</code></li>" in message)
            // With a test, goal help works as before.
            val after = added.split("\n")
            assertEquals(1, Goals.tests(after, Goals.at(after, 4)!!).size)
        }
    }

    @Test
    fun everyTestBlockIsCompiled() {
        // The first block compiles; the second passes a string where a slice of strings goes.
        val two = good + "\n\n" + wrong.replace("test \"countArgs\"", "test \"countArgs wrong\"")
        model(two to "", good to "").use { server ->
            val (test, _) = SuggestedTests.suggest(goal, lines, Ollama(server.url, "m"), zig(), "0.17.1", emptyList())
            assertEquals("the wrong second block was caught", 2, server.seen.count { it.first == "/api/chat" })
            assertEquals(good, test?.code)
        }
    }

    @Test
    fun theReasonIsGivenWhenNoTestCompiles() {
        model(wrong to "").use { server ->
            val (test, why) = SuggestedTests.suggest(goal, lines, Ollama(server.url, "m"), zig(), "0.17.1", emptyList())
            assertNull(test)
            assertEquals(SuggestedTests.ROUNDS, server.seen.count { it.first == "/api/chat" })
            assertTrue(why, why.startsWith("zig didn't compile the tests the model wrote:\nline "))
        }
    }
}
