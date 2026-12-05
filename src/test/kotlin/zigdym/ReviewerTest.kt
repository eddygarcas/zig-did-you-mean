package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewerTest {
    private val source = """
        const std = @import("std");
        extern fn puts(s: [*:0]const u8) c_int;
        const S = struct {
            pub fn get(self: S) u8 {
                _ = self;
                return '}'; // a brace in a char literal: }
            }
        };
        pub fn text() []const u8 {
            const s = "{ not a block";
            return s;
        }
        test "f" {
            const t =
                \\{ in a multiline string
            ;
            _ = t;
        }
    """.trimIndent()

    @Test
    fun functionsAreFoundWithTheirBodies() {
        val found = Functions.find(source.split("\n"))
        assertEquals(listOf(4 to 7, 9 to 12, 13 to 18), found.map { it.start to it.end })
        val typed = Functions.find(listOf("pub fn f() error{Oops}!void {", "    return error.Oops;", "}"))
        assertEquals("a return type with braces", listOf(1 to 3), typed.map { it.start to it.end })
        assertTrue(found[0].text.startsWith("    pub fn get") && found[0].text.endsWith("\n    }"))
    }

    @Test
    fun rewritesMustKeepTheLinesNamesAndValues() {
        assertTrue(Reviewer.plausible("    return if (a > b) a else b;", "    return @max(a, b);"))
        assertTrue(Reviewer.plausible("var list = std.ArrayList(u8).init(gpa);", "var list: std.ArrayList(u8) = .empty;"))
        assertTrue("new captures are fine", Reviewer.plausible("while (i < n) : (i += 1) f(i);", "for (i..n) |j| f(j);"))
        assertFalse("a new range end", Reviewer.plausible("f(i);", "for (i..m) |j| f(j);"))
        assertFalse("a value changed", Reviewer.plausible("return if (a > b) a else b;", "return @max(a, 1);"))
        assertFalse("another variable", Reviewer.plausible("return if (a > b) a else b;", "return @max(a, c);"))
        assertFalse("only spacing", Reviewer.plausible("return  a;", "return a;"))
        assertFalse("only the comment", Reviewer.plausible("return a; // x", "return a; // y"))
        // Found in a real project: compiles, but crashes instead of returning the error; and mere churn.
        assertFalse(Reviewer.plausible("var r = try std.ArrayList(u8).initCapacity(gpa, 5);", "var r = std.ArrayList(u8).initCapacity(gpa, 5) catch unreachable;"))
        assertFalse(Reviewer.plausible("const s: *S = @ptrCast(@alignCast(ctx));", "const s: *S = @alignCast(@ptrCast(ctx));"))
        assertTrue(Reviewer.plausible("try std.testing.expectEqual(@as(usize, 3), n);", "try std.testing.expectEqual(3, n);"))
        // Compiles, but panics where the loop didn't when the lengths differ.
        assertFalse(Reviewer.plausible("for (src, 0..) |c, i| dst[i] = c;", "@memcpy(dst, src);"))
        assertTrue(Reviewer.plausible("for (src, 0..) |c, i| dst[i] = c;", "@memcpy(dst[0..src.len], src);"))
        assertTrue("the loop already needed equal lengths", Reviewer.plausible("for (src, dst) |c, *d| d.* = c;", "@memcpy(dst, src);"))
    }

    @Test
    fun theModelsLineIsFoundByItsText() {
        val lines = source.split("\n")
        val function = Functions.find(lines)[1]
        assertEquals(10, Reviewer.locate(lines, function, 10, "const s = \"{ not a block\";"))
        assertEquals("miscounted", 11, Reviewer.locate(lines, function, 10, "return s;"))
        assertEquals("with its number", 11, Reviewer.locate(lines, function, 0, "11: return s;"))
        assertNull("not in this function", Reviewer.locate(lines, function, 5, "_ = self;"))
    }

    @Test
    fun learnedRewritesKeepStdAndMembersInTheirKey() {
        val max = Pattern.of(Pattern.REVIEW, "    return if (a > b) a else b; // larger")
        assertEquals(max.key, Pattern.of(Pattern.REVIEW, "return if (x > y) x else y;").key)
        assertEquals("return @max(y, x);", Pattern.of(Pattern.REVIEW, "return if (y > x) y else x;").render(max.template("return @max(a, b);")))

        val copy = Pattern.of(Pattern.REVIEW, "std.mem.copy(u8, a, b);")
        assertEquals(copy.key, Pattern.of(Pattern.REVIEW, "std.mem.copy(u8, x, y);").key)
        assertNotEquals(copy.key, Pattern.of(Pattern.REVIEW, "foo.bar.baz(u8, x, y);").key)
        assertNotEquals(copy.key, Pattern.of(Pattern.REVIEW, "std.mem.copy(u16, x, y);").key)
    }

    @Test
    fun learnedRewritesApplyToTheSameLineElsewhere() {
        val store = FixStore(kotlin.io.path.createTempFile("fixes", ".json").toFile().apply { delete(); deleteOnExit() })
        val pattern = Pattern.of(Pattern.REVIEW, "return if (a > b) a else b;")
        store.save(pattern.key, SavedFix(pattern.template("return @max(a, b);"), "`@max` picks the larger of ${pattern.template("`a`")} and ${pattern.template("`b`")}."))
        val match = Reviewer.learned(listOf("fn f(x: u8, y: u8) u8 {", "    return if (x > y) x else y; // big", "}"), store).single()
        assertEquals(2, match.line)
        assertEquals("    return @max(x, y); // big", match.candidates.single())
        assertEquals("`@max` picks the larger of `x` and `y`.", match.reason)
        assertEquals(Pattern.REVIEW, match.key)
    }
}
