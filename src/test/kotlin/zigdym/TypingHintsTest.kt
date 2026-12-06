package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Against the std of the zig on PATH (0.17). */
class TypingHintsTest {
    private val std = ZigCompiler("zig").stdApi!!

    private fun hint(before: String, source: String = before) = TypingHints.find(before, source, std)

    @Test
    fun anOldBuiltinIsRenamedAsSoonAsItsCallOpens() {
        val h = hint("    const n = @enumToInt(")!!
        assertEquals("@intFromEnum(", h.new)
        assertEquals("    const n = ".length, h.start)
        assertEquals("    const n = @enumToInt(".length, h.end)
        assertEquals("@floatFromInt(", hint("x = @intToFloat(")!!.new)
        assertEquals(true, hint("x = @intToFloat(")!!.note?.contains("only the value"))
    }

    @Test
    fun aRenamedStdFunctionIsSuggestedOnlyIfThisStdHasTheNewName() {
        assertEquals("std.mem.trimStart(", hint("const t = std.mem.trimLeft(")!!.new)
        assertEquals("std.process.exit(", hint("std.os.exit(")!!.new)
        assertEquals("std.Random.", hint("var r = std.rand.")!!.new)
    }

    @Test
    fun aNameStdDeprecatesPointsAtItsReplacement() {
        val h = hint("const i = std.mem.indexOfScalar(")!!
        assertEquals("std.mem.findScalar", h.new)
        assertEquals("std.mem.indexOfScalar", h.old)
        // Through `const mem = std.mem;` too, keeping that spelling.
        val source = "const std = @import(\"std\");\nconst mem = std.mem;\n"
        assertEquals("mem.findScalar", hint("    _ = mem.indexOfScalar(", source)!!.new)
    }

    @Test
    fun aNewNameThatIsDeprecatedSinceGoesStraightToTheNewest() {
        // The table says bufPrint; this std deprecates that too, as it does indexOfScalar.
        assertEquals("std.mem.findScalar", hint("std.mem.indexOfScalar(")!!.new)
    }

    @Test
    fun nothingForCurrentNamesCommentsStringsOrUnfinishedNames() {
        assertNull(hint("const t = std.mem.trimStart("))
        assertNull(hint("// std.mem.trimLeft("))
        assertNull(hint("const s = \"@enumToInt("))
        assertNull(hint("const n = my@enumToInt("))
        assertNull(hint("const x = foo.trimLeft("))
        assertNull(hint("const n = std.mem.ind"))
    }

    @Test
    fun theCharacterThatEndedTheNameIsLeftAlone() {
        val h = hint("const T = std.ChildProcess;")!!
        assertEquals("std.process.Child", h.new)
        assertEquals("const T = std.ChildProcess".length, h.end)
    }
}
