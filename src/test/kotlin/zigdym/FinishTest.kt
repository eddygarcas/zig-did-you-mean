package zigdym

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Finishing the line being typed, with the zig on PATH: what an unfinished call needs, from the types the
 * file declares, ZLS (the tests that need it are skipped without `zls` on PATH) and the hints model,
 * offered only once zig accepts it.
 */
class FinishTest {
    private val array = """
        const std = @import("std");

        pub fn main() void {
            var intern: [100]u8 = undefined;
            intern[0] = 1;
            std.debug.print("{d}\n", .{intern[0]});
        }

    """.trimIndent()

    @Before
    fun forget() = Finish.forget()

    /** A file in a folder of its own, as an editor would have it on disk. */
    private fun file(source: String): File {
        val dir = Files.createTempDirectory("zigdym-finish").toFile().apply { deleteOnExit() }
        return File(dir, "main.zig").apply { writeText(source); deleteOnExit() }
    }

    /** Line [row] of [source] becomes [text], as typed, with the cursor after [col] characters (default: its end). */
    private fun type(source: String, row: Int, text: String, col: Int = text.length) =
        source.split("\n").toMutableList().also { it[row - 1] = text }.joinToString("\n") to col

    private fun find(
        source: String,
        row: Int,
        text: String,
        col: Int = text.length,
        model: Finish.Fill? = null,
        zls: ZlsClients? = null,
    ): Pair<List<Finish.Found>, String?> {
        val (typed, at) = type(source, row, text, col)
        val path = file(typed)
        val zig = ZigCompiler("zig", path)
        val found = runBlocking {
            Finish.find(zig, typed, row, at, model, { false }, zls?.let { z -> { r, k -> z.ask(path, typed, r, k) } })
        }
        return found to found.takeIf { it.isNotEmpty() }?.let { Finish.message(it, zig.libDir) }
    }

    private fun zls(): ZlsClients {
        val path = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "zls") }.firstOrNull { it.canExecute() }
        assumeTrue("no zls on PATH", path != null)
        return ZlsClients { path!!.path }
    }

    @Test
    fun unfinishedLines() {
        assertTrue(Finish.unfinished("    intern = @splat(", ""))
        assertTrue("an editor that closes the parenthesis", Finish.unfinished("    intern = @splat(", ")"))
        assertTrue(Finish.unfinished("    const n: u8 = ", ""))
        assertFalse(Finish.unfinished("    intern = @splat(0);", ""))
        assertFalse("more than closing after the cursor", Finish.unfinished("    foo(", "bar);"))
        assertFalse(Finish.unfinished("    // intern = @splat(", ""))
        assertFalse("a comparison isn't an assignment", Finish.unfinished("    const same = a == ", ""))
        assertEquals("    x = f(a, g(b));", Finish.closed("    x = f(a, g(b"))
        assertEquals("    const s = \"(\";", Finish.closed("    const s = \"(\""))
    }

    @Test
    fun typesDeclaredAbove() {
        val lines = listOf("fn f(len: usize, out: []u8) void {", "    var buf: [8]f32 = undefined;", "    const v: @Vector(4, i32) = undefined;", "")
        assertEquals("usize", Finish.declaredType(lines, 4, "len"))
        assertEquals("[]u8", Finish.declaredType(lines, 4, "out"))
        assertEquals("[8]f32", Finish.declaredType(lines, 4, "buf"))
        assertEquals("f32", Finish.elementType("[8]f32"))
        assertEquals("i32", Finish.elementType("@Vector(4, i32)"))
        assertEquals("u8", Finish.elementType("[_:0]u8"))
        assertNull("a slice isn't an array", Finish.elementType("[]u8"))
        assertEquals(listOf("null"), Finish.plainValues("?u8"))
        assertEquals(listOf("false"), Finish.plainValues("bool"))
        assertEquals(listOf(".{}"), Finish.plainValues("std.Options"))
        assertEquals(("intern" to "[100]u8"), Finish.assigned("    var intern: [100]u8 = @splat("))
        assertEquals(("intern" to null), Finish.assigned("    self.intern = @splat("))
    }

    @Test
    fun howValuesFitAParameter() {
        assertEquals("a", Finish.fit("a", "[]const u8", "[]const u8"))
        assertEquals("&buf", Finish.fit("buf", "[100]u8", "[]const u8"))
        assertEquals("&buf", Finish.fit("buf", "[100]u8", "[]u8"))
        assertNull("a const slice can't become a mutable one", Finish.fit("s", "[]const u8", "[]u8"))
        assertEquals("s", Finish.fit("s", "[]u8", "[]const u8"))
        assertEquals("&n", Finish.fit("n", "u32", "*u32"))
        assertEquals("n", Finish.fit("n", "u32", "?u32"))
        assertNull(Finish.fit("n", "u32", "u8"))
        assertEquals("the same type named from two places", "gpa", Finish.fit("gpa", "std.mem.Allocator", "Allocator"))
    }

    @Test
    fun aSignatureIsFilledFromTheNamesInScope() {
        val sig = Zls.Signature("fn eql(comptime T: type, a: []const T, b: []const T) bool", null,
            listOf(Zls.Param("T", "type", true), Zls.Param("a", "[]const T"), Zls.Param("b", "[]const T")), 1)
        val names = listOf(Zls.Name("word", "[]const u8"), Zls.Name("buf", "[16]u8"), Zls.Name("n", "usize"))
        // Two different names before the same one twice.
        assertEquals("u8, word, &buf", Finish.fromSignature(sig, names, null, "").first().text)
        // Partway through the second argument.
        val second = sig.copy(active = 2, params = listOf(sig.params[0], Zls.Param("a", "[]const u8"), Zls.Param("b", "[]const u8")))
        assertEquals("&buf, word", Finish.fromSignature(second, names, null, "bu").first().text)
    }

    @Test
    fun whatIsInsideTheValuesInScopeIsLookedAt() {
        val sig = Zls.Signature("fn toSlice(a: Args, arena: Allocator) ![]const [:0]const u8", null,
            listOf(Zls.Param("arena", "Allocator")), 1)
        val members = mapOf(
            "init" to listOf(Zls.Name("arena", "*ArenaAllocator", 5), Zls.Name("gpa", "Allocator", 5)),
            "init.arena" to listOf(Zls.Name("allocator", "fn (arena: *ArenaAllocator) Allocator", 2),
                Zls.Name("reset", "fn (arena: *ArenaAllocator, mode: ResetMode) bool", 2)),
        )
        val names = Finish.expand(listOf(Zls.Name("init", "std.process.Init")), sig, { members[it].orEmpty() }, null)
        assertEquals(listOf("init", "init.arena", "init.gpa", "init.arena.allocator()"), names.map { it.name })
        // A name like the parameter comes first: `init.arena.allocator()` for `arena`.
        assertEquals("init.arena.allocator()", Finish.fromSignature(sig, names, null, "").first().text)
    }

    @Test
    fun splatFillsTheArrayDeclaredAbove() {
        val (found, message) = find(array, 5, "    intern = @splat(")
        assertEquals("    intern = @splat(0);", found.first().line)
        assertTrue(found.first().checked)
        assertTrue(message, message!!.startsWith("Finish it: intern = @splat(0);"))
        assertTrue(message, "@splat(element: anytype) anytype: Produces an array or vector where each element is the value" in message)
        assertTrue(message, "From: `intern` is `[100]u8` (line 4)." in message)
    }

    @Test
    fun theParenthesisAnEditorClosedIsKeptOnce() {
        val (found, _) = find(array, 5, "    intern = @splat()", "    intern = @splat(".length)
        assertEquals("    intern = @splat(0);", found.first().line)
    }

    @Test
    fun memsetOnItsOwnFillsAnArrayAbove() {
        assertEquals("    @memset(&intern, 0);", find(array, 5, "    @memset(").first.first().line)
    }

    @Test
    fun memsetPassesOverASliceWithNoPlainValue() {
        // The Neovim version stops with an error on `name: []const u8` here.
        val source = "pub fn fill(name: []const u8, out: []u8) void {\n    _ = name;\n    out[0] = 1;\n}\n"
        assertEquals(listOf(Finish.Way("out, 0")), Finish.candidates("    @memset(", source.split("\n"), 3))
    }

    @Test
    fun theModelsWaysAreOfferedOnlyIfZigAcceptsThem() {
        val source = "pub fn small(len: usize, name: []const u8) u8 {\n    _ = name;\n    const n: u8 = 0;\n    return n;\n}\n"
        // The first answer names something that doesn't exist; the second is right.
        val answers = mutableListOf("lenght)", "len)")
        val asked = mutableListOf<String>()
        val model = Finish.Fill { prefix, _, _, _ -> asked += prefix; answers.removeFirst() }
        val (found, message) = find(source, 3, "    const n: u8 = @intCast(", model = model)
        assertEquals(2, asked.size)
        assertTrue(asked.first().endsWith("const n: u8 = @intCast("))
        assertTrue(message, message!!.startsWith("Finish it: const n: u8 = @intCast(len);"))
        assertFalse("zig rejected the misspelled name", found.any { "lenght" in it.line })
        assertFalse("nor a slice where an integer goes", found.any { "@intCast(name)" in it.line })
    }

    @Test
    fun aLineZigSkipsSaysSo() {
        val (found, message) = find(array.replace("pub fn main", "fn unused"), 5, "    intern = @splat(")
        assertFalse(found.first().checked)
        assertTrue(message, message!!.startsWith("Finish it: intern = @splat(0);"))
        assertTrue(message, "Nothing calls this function yet" in message)
    }

    @Test
    fun nothingWhenTheLineIsFinished() {
        assertTrue(find(array, 5, "    intern = @splat(7);").first.isEmpty())
    }

    @Test
    fun aStaleLineStopsWithNothing() {
        val (typed, col) = type(array, 5, "    intern = @splat(")
        val found = runBlocking { Finish.find(ZigCompiler("zig", file(typed)), typed, 5, col, null, { true }, null) }
        assertTrue(found.isEmpty())
    }

    @Test
    fun withZlsAStdCallGetsItsArguments() {
        zls().use { zls ->
            val source = "const std = @import(\"std\");\npub fn same(word: []const u8) bool {\n" +
                "    const other: [5]u8 = \"hello\".*;\n    const result = false;\n    return result;\n}\n"
            val (_, message) = find(source, 4, "    const result = std.mem.eql(", zls = zls)
            assertTrue(message, message!!.startsWith("Finish it: const result = std.mem.eql(u8, word, "))
            assertTrue(message, "fn eql(comptime T: type, a: []const T, b: []const T) bool" in message)
            assertTrue(message, "From: `word` is `[]const u8` (line 2)" in message)
        }
    }

    @Test
    fun withZlsYourOwnFunctionGetsItsArguments() {
        zls().use { zls ->
            val source = "/// The area of a rectangle.\nfn area(w: u32, h: u32) u32 {\n    return w * h;\n}\n\n" +
                "pub fn room(name: []const u8, width: u32, height: u32) u32 {\n    _ = name;\n    const a: u32 = 0;\n    return a;\n}\n"
            val (_, message) = find(source, 8, "    const a: u32 = area(", zls = zls)
            // Names like the parameters' (w, h) first.
            assertTrue(message, message!!.startsWith("Finish it: const a: u32 = area(width, height);"))
            assertTrue(message, "fn area(w: u32, h: u32) u32: The area of a rectangle." in message)
            assertTrue(message, "From: `a` is `u32`" in message)
            assertTrue(message, "`width` is `u32` (line 6)" in message)
            // Partway through the second argument, only what starts that way.
            val (_, partway) = find(source, 8, "    const a: u32 = area(width, he", zls = zls)
            assertTrue(partway, partway!!.startsWith("Finish it: const a: u32 = area(width, height);"))
        }
    }

    @Test
    fun withZlsAnAssignmentTakesANameOfItsType() {
        zls().use { zls ->
            val source = "pub fn pick(first: u8, list: []const u8) u8 {\n    _ = list;\n    var chosen: u8 = 1;\n    chosen = 2;\n    return chosen;\n}\n"
            val (_, message) = find(source, 4, "    chosen = ", zls = zls)
            assertTrue(message, message!!.startsWith("Finish it: chosen = first;"))
        }
    }

    @Test
    fun withZlsAMethodGetsWhatIsInsideTheValuesInScope() {
        zls().use { zls ->
            val source = "const std = @import(\"std\");\n\npub fn main(init: std.process.Init) !void {\n    _ = init;\n}\n"
            // The receiver (`args`) isn't an argument; an allocator is found inside `init`; the value isn't
            // used yet, which zig says of the statement, not of the call.
            val (_, message) = find(source, 4, "    try init.minimal.args.toSlice(", zls = zls)
            assertTrue(message, message!!.startsWith("Finish it: try init.minimal.args.toSlice(init.arena.allocator());"))
            assertTrue(message, "fn toSlice(a: Args, arena: Allocator)" in message)
            assertTrue(message, "From: `init.arena.allocator()` is `Allocator` (line 3)" in message)
            assertTrue(message, "Its value isn't used yet" in message)
            assertTrue(message, "init.gpa" in message)
            // With a name for it, it's simply finished.
            val (_, named) = find(source, 4, "    const args = try init.minimal.args.toSlice(", zls = zls)
            assertTrue(named, named!!.startsWith("Finish it: const args = try init.minimal.args.toSlice(init.arena.allocator());"))
            assertFalse(named, "isn't used yet" in named)
        }
    }
}
