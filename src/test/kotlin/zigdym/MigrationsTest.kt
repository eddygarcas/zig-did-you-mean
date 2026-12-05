package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationsTest {
    @Test
    fun builtinsAndCasts() {
        assertEquals("    return @intFromEnum(e); // code", Migrations.line("    return @enumToInt(e); // code").first())
        assertEquals(listOf("return @intCast(x);", "return @as(u8, @intCast(x));"), Migrations.line("return @intCast(u8, x);").take(2))
        assertEquals("return @ptrCast(@alignCast(p));", Migrations.line("return @ptrCast(*u32, @alignCast(4, p));").first())
        assertEquals("return @intFromFloat(x);", Migrations.line("return @floatToInt(i32, x);").first())
    }

    @Test
    fun removedStdFunctions() {
        assertEquals(listOf("@memcpy(dst[0..src.len], src);"), Migrations.line("std.mem.copy(u8, dst, src);"))
        assertEquals(listOf("@memset(dst, 0);"), Migrations.line("std.mem.set(u8, dst, 0);"))
        assertEquals(listOf("var it = std.mem.splitSequence(u8, s, \",\");"), Migrations.line("var it = std.mem.split(u8, s, \",\");"))
        assertEquals(listOf("std.mem.sort(u32, a, {}, std.sort.asc(u32));"), Migrations.line("std.sort.sort(u32, a, {}, std.sort.asc(u32));"))
        assertEquals(listOf("for (items, 0..) |item, i| s += item * i;"), Migrations.line("for (items) |item, i| s += item * i;"))
        assertTrue(Migrations.line("var list = std.ArrayListUnmanaged(u8){};").contains("var list: std.ArrayList(u8) = .empty;"))
        assertEquals(emptyList<String>(), Migrations.line("const x = 5;"))
        assertTrue(Migrations.line("    var gpa = std.heap.GeneralPurposeAllocator(.{}){};").contains("    var gpa: std.heap.DebugAllocator(.{}) = .init;"))
        assertTrue(Migrations.line("    var gpa = std.heap.GeneralPurposeAllocator(.{}){};").contains("    var gpa = std.heap.SafeAllocator.init(std.heap.page_allocator, .{});"))
        assertEquals(listOf("pub fn first(name: []const u8) u8 {"), Migrations.line("pub fn first(name: string) u8 {"))
        assertEquals(listOf("    var y: i32 = x;"), Migrations.line("    var y: int = x;"))
        assertEquals(listOf("    p.* = 5;"), Migrations.line("    *p = 5;"))
        assertEquals("a value named like a type stays", emptyList<String>(), Migrations.line("const n = string.len;"))
    }

    @Test
    fun containersTakeTheAllocatorInEachCall() {
        val lines = """
            pub fn render(gpa: std.mem.Allocator, n: u32) ![]u8 {
                var out = std.ArrayList(u8).init(gpa);
                errdefer out.deinit();
                try out.writer().print("n={d}", .{n});
                try out.appendSlice("!");
                return out.toOwnedSlice();
            }
        """.trimIndent().split("\n")
        val members = ZigCompiler("zig").stdApi!!.members("array_list.Aligned")!!
        val rewritten = Migrations.unmanaged(lines, Functions.find(lines).single(), 2, members)
        assertEquals("""
            pub fn render(gpa: std.mem.Allocator, n: u32) ![]u8 {
                var out: std.ArrayList(u8) = .empty;
                errdefer out.deinit(gpa);
                try out.print(gpa, "n={d}", .{n});
                try out.appendSlice(gpa, "!");
                return out.toOwnedSlice(gpa);
            }
        """.trimIndent(), rewritten)
    }
}
