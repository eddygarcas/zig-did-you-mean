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
        assertEquals(listOf("return std.mem.readInt(u32, buf, .big);"), Migrations.line("return std.mem.readIntBig(u32, buf);"))
        assertEquals(listOf("    mem.writeInt(u16, &b, v, .little);"), Migrations.line("    mem.writeIntLittle(u16, &b, v);"))
        assertEquals(listOf("return @fieldParentPtr(\"b\", p);", "return @as(*Pair, @fieldParentPtr(\"b\", p));"),
            Migrations.line("return @fieldParentPtr(Pair, \"b\", p);"))
        assertEquals(listOf("    std.debug.print(\"x\", .{});"), Migrations.line("    std.debug.warn(\"x\", .{});"))
        assertEquals(listOf("return @min(a, b);"), Migrations.line("return std.math.min(a, b);"))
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

    @Test
    fun renamedTags() {
        assertEquals(listOf("std.mem.writeInt(u32, b, v, .little);"),
            Migrations.forError("std.mem.writeInt(u32, b, v, .Little);", "enum 'lang.Endian' has no member named 'Little'"))
        assertEquals("return @typeInfo(T).@\"struct\".fields;",
            Migrations.forError("return @typeInfo(T).Struct.fields;", "no field named 'Struct' in union 'lang.Type'").first()
                .replace("@typeInfo(T).Struct", "@typeInfo(T).Struct"))
        assertTrue(Migrations.forError("x == .ComptimeInt", "no field named 'ComptimeInt' in enum 'x'").contains("x == .comptime_int"))
        assertEquals(emptyList<String>(), Migrations.forError("x.Foo", "use of undeclared identifier 'Foo'"))
    }

    @Test
    fun stringsKeepTheirText() {
        assertTrue(Suggester.keepsText("bufPrint(buf, \"hi {}\", .{name})", "bufPrint(buf, \"hi {s}\", .{name})"))
        assertTrue(Suggester.keepsText("std.debug.println(\"hello\");", "std.debug.print(\"hello\\n\", .{});"))
        assertTrue(Suggester.keepsText("@import(std)", "@import(\"std\")"))
        assertTrue(Suggester.keepsText("var a = \"0\" ** 100;", "var a: [100]u8 = @splat('0');"))
        assertTrue(!Suggester.keepsText("bufPrint(buf, \"hi {}\", .{name})", "bufPrint(buf, \"hi {s}??\", .{name})"))
        assertTrue(!Suggester.keepsText("eql(u8, s, \"yes\")", "eql(u8, s, \"no\")"))
    }

    @Test
    fun habitsFromOtherLanguages() {
        fun has(line: String, expected: String) = assertTrue("$line -> ${Migrations.line(line)}", expected in Migrations.line(line))
        has("    const n = std.fmt.parseInt(u32, s, 10)?;", "    const n = try std.fmt.parseInt(u32, s, 10);")
        has("    const y = x as u32;", "    const y = @as(u32, x);")
        has("    return x ** 2;", "    return x * x;")
        has("    return c in \"aeiou\";", "    return std.mem.indexOfScalar(u8, \"aeiou\", c) != null;")
        has("    var counts: u32[4] = .{ 0, 0, 0, 0 };", "    var counts: [4]u32 = .{ 0, 0, 0, 0 };")
        has("    std.debug.printf(\"value %d of %s\\n\", x, name);", "    std.debug.print(\"value {d} of {s}\\n\", .{x, name});")
        has("    return @call(.{}, twice, .{4});", "    return @call(.auto, twice, .{4});")
        has("    return std.mem.alignForward(n, 8);", "    return std.mem.alignForward(usize, n, 8);")
        has("    return std.cstr.cmp(a, b) == 0;", "    return std.mem.orderZ(u8, a, b) == .eq;")
        has("    return std.fmt.bufPrint(buf, \"{s}\", .{std.fmt.fmtSliceHexLower(bytes)});", "    return std.fmt.bufPrint(buf, \"{x}\", .{bytes});")
        assertTrue("an array repeated stays", Migrations.line("const z = [_]u8{0} ** 4;").none { "*" in it && "**" !in it })
    }

    @Test
    fun printfSpecifiersMayBecomePlaceholders() {
        assertTrue(Suggester.keepsText("printf(\"value %d\\n\", x);", "print(\"value {d}\\n\", .{x});"))
        assertTrue(!Suggester.keepsText("printf(\"value %d\\n\", x);", "print(\"val {d}\\n\", .{x});"))
    }

    @Test
    fun releaseNoteRenames() {
        fun has(line: String, expected: String) = assertTrue("$line -> ${Migrations.line(line)}", expected in Migrations.line(line))
        has("    return std.mem.print(buf, \"{}\", .{std.fmt.fmtIntSizeDec(n)});", "    return std.mem.print(buf, \"{B}\", .{n});")
        has("    return std.mem.print(buf, \"\\\"{}\\\"\", .{std.zig.fmtEscapes(s)});", "    return std.mem.print(buf, \"\\\"{f}\\\"\", .{std.zig.fmtString(s)});")
        has("    return @qualCast([]u8, s);", "    return @constCast(s);")
        has("const keywords = std.ComptimeStringMap(u8, .{ .{ \"if\", 1 } });", "const keywords = std.StaticStringMap(u8).initComptime(.{ .{ \"if\", 1 } });")
        has("    return @Type(.{ .int = .{ .signedness = .unsigned, .bits = 10 } });", "    return @Int(.unsigned, 10);")
        has("    var set = std.bit_set.IntegerBitSet(8).initEmpty();", "    var set: std.bit_set.Integer(8) = .empty;")
        has("    return @splat(4, @as(u8, 4));", "    return @splat(@as(u8, 4));")
        has("    return std.fmt.bufPrintZ(buf, \"item{d}\", .{n});", "    return std.mem.printSentinel(buf, \"item{d}\", .{n}, 0);")
    }

    @Test
    fun formatMethodLosesItsFormatStringAndOptions() {
        val old = "    pub fn format(p: Point, comptime fmt: []const u8, options: std.fmt.FormatOptions, writer: anytype) !void {\n" +
            "        _ = fmt;\n        _ = options;\n        try writer.print(\"({d})\", .{p.x});\n    }"
        assertEquals(
            "    pub fn format(p: Point, writer: *std.Io.Writer) std.Io.Writer.Error!void {\n        try writer.print(\"({d})\", .{p.x});\n    }",
            Migrations.formatMethod(ZigFunction(1, 5, old)),
        )
    }

    @Test
    fun cCastNarrowsLikeC() {
        val out = Migrations.line("    return (u8)x;")
        assertTrue(out.toString(), out.indexOf("    return @truncate(x);") in 0 until out.indexOf("    return @intCast(x);"))
    }
}
