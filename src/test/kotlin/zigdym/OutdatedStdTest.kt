package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Uses the real zig compiler; the std copy is built once into build/ and reused. */
class OutdatedStdTest {
    private val zig = ZigCompiler("zig", null, STD)

    @Test
    fun outdatedCallsAreFoundWhereTheyAre() {
        val source = """
            const std = @import("std");
            pub fn f(gpa: std.mem.Allocator) ![]u8 {
                var list: std.ArrayList(u8) = .empty;
                defer list.deinit(gpa);
                try list.append(gpa, 1);
                _ = list.getLast();
                _ = list.pop();
                var buf: [10]u8 = undefined;
                _ = try std.fmt.bufPrint(&buf, "{d}", .{1});
                return std.fmt.allocPrint(gpa, "{d}", .{5});
            }
        """.trimIndent() + "\n"
        val result = zig.check(source)
        assertEquals(Stage.OUTDATED, result.stage)
        // ArrayList.pop is current, unlike DoublyLinkedList.pop: the compiler tells them apart.
        assertEquals(listOf(6, 9, 10), result.errors.map { it.line }.sorted())
        assertTrue(result.errors.any { it.message == "Deprecated in favor of `mem.print`." })
    }

    @Test
    fun currentCodeIsClean() {
        val source = """
            const std = @import("std");
            pub fn f(gpa: std.mem.Allocator) ![]u8 {
                var list: std.ArrayList(u8) = .empty;
                defer list.deinit(gpa);
                try list.append(gpa, 1);
                _ = list.pop();
                return gpa.print("{d}", .{5});
            }
        """.trimIndent() + "\n"
        assertEquals(Stage.CLEAN, zig.check(source).stage)
    }

    @Test
    fun typeErrorsComeFirstAndAreNotMarked() {
        val source = """
            const std = @import("std");
            pub fn f(gpa: std.mem.Allocator, a: ?u32) !u32 {
                const s = try std.fmt.allocPrint(gpa, "{d}", .{5});
                gpa.free(s);
                return a;
            }
        """.trimIndent() + "\n"
        val result = zig.check(source)
        assertEquals(Stage.TYPES, result.stage)
        assertTrue(result.errors.none { it.message.startsWith(OutdatedStd.MARK) })
    }

    @Test
    fun errorsInsideStdAreStillTracedToTheCaller() {
        val result = zig.check("const std = @import(\"std\");\npub fn f(x: u32) u32 {\n    std.debug.print(\"{d}\\n\", x);\n    return x;\n}\n")
        assertEquals(Stage.TYPES, result.stage)
        assertEquals(listOf(3), result.errors.map { it.line })
    }

    @Test
    fun fixingTheOutdatedLineCountsAsFixed() {
        val before = "const std = @import(\"std\");\npub fn f(b: []u8) ![]u8 {\n    return std.fmt.bufPrint(b, \"{d}\", .{1});\n}\n"
        val after = before.replace("std.fmt.bufPrint(", "std.mem.print(")
        assertTrue(zig.isFixed(zig.check(before), zig.check(after), 3, "    return std.fmt.bufPrint(b, \"{d}\", .{1});"))
    }

    /** std calls allocPrint inside binNameAlloc: using that must not unmark allocPrint for later checks. */
    @Test
    fun stdsOwnUseOfSomethingOutdatedDoesNotHideItLater() {
        val home = kotlin.io.path.createTempDirectory("std")
        try {
            stdsOwnUse(ZigCompiler("zig", null, OutdatedStd("zig", home.toFile())))
        } finally {
            // Without following links: the copy links to zig's own lib folders.
            java.nio.file.Files.walk(home).use { it.sorted(Comparator.reverseOrder()).forEach(java.nio.file.Files::delete) }
        }
    }

    private fun stdsOwnUse(zig: ZigCompiler) {
        val indirect = """
            const std = @import("std");
            pub fn name(gpa: std.mem.Allocator) ![]u8 {
                return std.zig.binNameAlloc(gpa, .{ .root_name = "a", .cpu_arch = .x86_64, .os_tag = .windows, .ofmt = .coff, .abi = .gnu, .output_mode = .Exe });
            }
        """.trimIndent() + "\n"
        assertEquals(Stage.CLEAN, zig.check(indirect).stage)
        val direct = "const std = @import(\"std\");\npub fn f(gpa: std.mem.Allocator) ![]u8 {\n    return std.fmt.allocPrint(gpa, \"{d}\", .{5});\n}\n"
        assertEquals(listOf(3), zig.check(direct).errors.map { it.line })
        assertEquals("both at once", listOf(6), zig.check(indirect + direct.substringAfter("\n").replace("fn f", "fn g")).errors.map { it.line })
    }

    companion object {
        /** Shared with LiveModelTest so the copy is built once per run. */
        val STD = OutdatedStd("zig", File("build/outdated-std").absoluteFile)
    }
}
