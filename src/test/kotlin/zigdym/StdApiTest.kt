package zigdym

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reads the std of the zig on PATH. */
class StdApiTest {
    private val api = ZigCompiler("zig").stdApi!!

    @Test
    fun aTypeWithoutTheMemberListsWhatItHas() {
        val facts = api.facts("struct 'array_list.Aligned(t.Row,null)' has no member named 'init'", "rows.append(x);")!!
        val lines = facts.lines()
        assertTrue(facts, lines.first() == "std.array_list.Aligned has:")
        // Close to the missing name first, then what the code uses.
        assertTrue(facts, lines[1].trim().startsWith("pub fn init"))
        assertTrue(facts, lines.any { it.trim() == "pub fn append(self: *Self, gpa: Allocator, item: T) Allocator.Error!void" })
        assertTrue(facts, lines.any { it.trim().startsWith("pub const empty: Self") })
    }

    @Test
    fun aDeprecationNotesReplacementIsLookedUp() {
        val facts = api.facts("Deprecated; use `SafeAllocator`.", "")!!
        assertTrue(facts, facts.contains("pub fn init(backing: mem.Allocator, options: Options) SafeAllocator"))
        val print = api.facts("Deprecated in favor of `Allocator.print`.", "")
        assertNotNull(print)
        assertTrue(print!!, print.contains("pub fn print("))
        assertTrue("named where it really is", print.startsWith("std.mem.Allocator.print has:"))
        val heap = api.facts("root source file struct 'heap' has no member named 'GeneralPurposeAllocator'", "")!!
        assertTrue(heap, heap.lines().take(4).any { "SafeAllocator" in it })
    }

    /** std.time has no sleep any more; the function's `io: std.Io` does, and its argument types are explained. */
    @Test
    fun theFunctionsParameterTypesAreSearchedForWhatIsMissing() {
        val facts = api.facts("root source file struct 'time' has no member named 'sleep'", "std.time.sleep(1000);", paramTypes = listOf("Io"))!!
        assertTrue(facts, facts.contains("pub fn sleep(io: Io, duration: Duration, clock: Clock)"))
        assertTrue(facts, facts.contains("pub fn fromNanoseconds(x: i96) Duration"))
        assertTrue(facts, facts.contains(".awake"))
    }

    @Test
    fun zigsDeclaredHereNotePointsAtTheSignature() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"))
        val zig = ZigCompiler("zig", java.io.File(dir, "t.zig"))
        val source = "const std = @import(\"std\");\npub fn f(io: std.Io, d: std.Io.Dir, gpa: std.mem.Allocator) !usize {\n    _ = io;\n    const x = try d.readFileAlloc(gpa, \"x\", 9);\n    return x.len;\n}\n"
        val error = zig.check(source).errors.first()
        val facts = api.facts(error.message, "", error.hints)!!
        assertTrue(facts, facts.contains("pub fn readFileAlloc(dir: Dir, io: Io, sub_path: []const u8, gpa: Allocator, limit: Io.Limit)"))
        assertTrue(facts, facts.contains("pub fn limited(n: usize) Limit"))
    }

    @Test
    fun unknownNamesGiveNothing() {
        assertNull(api.facts("use of undeclared identifier 'x'", ""))
        assertNull(api.facts("struct 'p.check.Row' has no member named 'q'", ""))
    }
}
