package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Cases from a real project in CLion where good fixes were thrown away. Uses the real zig compiler. */
class FixAcceptanceTest {
    private val zig = ZigCompiler("zig")

    @Test
    fun droppedCommaAndCommentAreRestored() {
        val original = "    _pad: [3]u8 = [_]u8{0} ** 3, // explicit zero-filled padding"
        assertEquals("_pad: [3]u8 = @splat(0), // explicit zero-filled padding", Suggester.restoreEnding("_pad: [3]u8 = @splat(0)", original))
        assertEquals("x = 1;", Suggester.restoreEnding("x = 1", "x = 2;"))
        assertEquals("the model's own comment wins", "x = 1; // new", Suggester.restoreEnding("x = 1; // new", "x = 2; // old"))
        assertEquals("// inside a string is not a comment", "s = \"a//b\";", Suggester.restoreEnding("s = \"a//b\"", "s = \"a//c\";"))
        assertEquals("no ',' after an opening brace", "const p = P{", Suggester.restoreEnding("const p = P{", "const p = P(,"))
    }

    @Test
    fun fixIsKeptWhenItRevealsAnUnrelatedMistakeAboutTheSameName() {
        val source = "pub fn f(init: u32) u32 {\n    var init: [4]u8 = undefined;\n    init = [_]u8{\"0\"} ** init.len;\n    return init[0];\n}\n"
        val fixed = source.replace("[_]u8{\"0\"} ** init.len", "@splat('0')")
        val after = zig.check(fixed)
        assertTrue("the shadowing is now visible: $after", after.errors.any { "shadows" in it.message })
        assertTrue(zig.isFixed(zig.check(source), after, 3, "    init = [_]u8{\"0\"} ** init.len;"))
    }

    @Test
    fun fixIsKeptWhenTheNextSyntaxErrorShowsUpFurtherDown() {
        val source = "const S = struct {\n    a: [3]u8 = [_]u8{0} ** 3,\n};\npub fn f() void {\n    var b: [4]u8 = .{\"0\" ** b.len};\n    _ = &b;\n}\n"
        val fixed = source.replace("[_]u8{0} ** 3", "@splat(0)")
        val before = zig.check(source)
        val after = zig.check(fixed)
        assertEquals(listOf(2), before.errors.map { it.line })
        assertEquals(listOf(5), after.errors.map { it.line })
        assertTrue(zig.isFixed(before, after, 2, "    a: [3]u8 = [_]u8{0} ** 3,"))
        // A syntax error above the fixed line can't have been hidden, so the fix caused it.
        val broken = zig.check(source.replace("const S = struct {", "const S = struct {{"))
        assertTrue(!zig.isFixed(zig.check(source.replace("pub fn f() void {", "pub fn f() void {{")), broken, 2, ""))
    }

    @Test
    fun theStdCopyWorksWhenZigRunsInTheHomeFolder() {
        // Run from the home folder, `zig env` reports a lib below it as a relative path, as in a desktop IDE.
        val home = File(System.getProperty("user.home"))
        val lib = OutdatedStdTest.STD.lib(home)
        assertNotNull(lib)
        assertTrue(lib!!.isAbsolute && File(lib, "std/std.zig").isFile && File(lib, "compiler_rt.zig").exists())
    }
}
