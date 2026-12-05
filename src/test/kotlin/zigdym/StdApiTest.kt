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
        assertTrue(facts, lines.first() == "array_list.Aligned has:")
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
    }

    @Test
    fun unknownNamesGiveNothing() {
        assertNull(api.facts("use of undeclared identifier 'x'", ""))
        assertNull(api.facts("struct 'p.check.Row' has no member named 'q'", ""))
    }
}
