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

    companion object {
        /** Shared with LiveModelTest so the copy is built once per run. */
        val STD = OutdatedStd("zig", File("build/outdated-std").absoluteFile)
    }
}
