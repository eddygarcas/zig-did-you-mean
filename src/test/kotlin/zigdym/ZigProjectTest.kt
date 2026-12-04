package zigdym

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Set ZIGDYM_ZIG to run these against another zig version. */
class ZigProjectTest {
    @get:Rule val temp = TemporaryFolder()
    private val zig = System.getenv("ZIGDYM_ZIG") ?: "zig"

    private fun project(): File {
        val root = temp.root
        File(root, "build.zig").writeText("")
        File(root, "src/a").mkdirs()
        File(root, "src/lib").mkdirs()
        File(root, "src/lib/deep.zig").writeText("pub const n: u32 = 1;\n")
        File(root, "src/util.zig").writeText("pub fn opt() ?u32 {\n    return 3;\n}\npub fn bad() u32 {\n    return opt();\n}\n")
        File(root, "src/a/b.zig").writeText("old content on disk")
        return root
    }

    private fun check(source: String) = ZigCompiler(zig, File(project(), "src/a/b.zig")).check(source)

    @Test fun `type errors are found through the project's own imports`() {
        val result = check("const util = @import(\"../util.zig\");\npub fn f() u32 {\n    return util.opt();\n}\n")
        assertEquals(Stage.TYPES, result.stage)
        assertEquals(listOf(3), result.errors.map { it.line })
    }

    @Test fun `errors in other project files are not blamed on this one`() =
        assertEquals(Stage.CLEAN, check("const util = @import(\"../util.zig\");\npub fn f() u32 {\n    return util.bad();\n}\n").stage)

    @Test fun `unknown packages are not reported`() =
        assertEquals(Stage.CLEAN, check("const dep = @import(\"dep\");\npub fn f() u32 {\n    return dep.x;\n}\n").stage)

    @Test fun `bad print arguments are traced out of std`() {
        val result = check("const std = @import(\"std\");\npub fn f(x: u32) void {\n    std.debug.print(\"{d}\", x);\n}\n")
        assertEquals(listOf(3), result.errors.map { it.line })
    }

    @Test fun `the project is left exactly as it was`() {
        val root = project()
        fun snapshot() = root.walk().filter { it != root }.associate { it.relativeTo(root).path to if (it.isFile) it.readText() else null }
        val before = snapshot()
        ZigCompiler(zig, File(root, "src/a/b.zig")).check("const d = @import(\"../lib/deep.zig\");\npub fn f() u32 {\n    return d.n;\n}\n")
        assertEquals(before, snapshot())
    }
}
