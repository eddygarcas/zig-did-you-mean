package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SavedFixesTest {
    private val error = "binary operator '*' has whitespace on one side, but not the other"

    @Test
    fun fixLearnedForOneNameFitsAnother() {
        val learned = Pattern.of(error, "    var intro: [100]u8 = .{\"0\" ** intro.len};")
        val template = learned.template("var intro: [100]u8 = @splat('0');")
        val other = Pattern.of(error, "var init: [100]u8 = .{\"0\" ** init.len};")
        assertEquals(learned.key, other.key)
        assertEquals("var init: [100]u8 = @splat('0');", other.render(template))
    }

    @Test
    fun differentLiteralsOrShapesDoNotMatch() {
        val key = Pattern.of(error, "var a: [100]u8 = .{\"0\" ** a.len};").key
        assertNotEquals(key, Pattern.of(error, "var a: [100]u8 = .{\"x\" ** a.len};").key)
        assertNotEquals(key, Pattern.of(error, "var a: [100]u8 = .{\"0\" ** b.len};").key)
        assertNotEquals(key, Pattern.of("other error", "var a: [100]u8 = .{\"0\" ** a.len};").key)
    }

    @Test
    fun namesInTheErrorAreBlankedToo() {
        val one = Pattern.of("use of undeclared identifier 'let'", "let x: u32 = 5;")
        val two = Pattern.of("use of undeclared identifier 'let'", "let y: u32 = 7;")
        assertNotEquals("numbers are literals", one.key, two.key)
        assertEquals(
            Pattern.of("local variable 'a' is never mutated", "var a: u32 = 5;").key,
            Pattern.of("local variable 'count' is never mutated", "var count: u32 = 5;").key,
        )
    }

    @Test
    fun keywordsAndStringsAreNotNames() {
        val pattern = Pattern.of(error, "const s = \"intro\" ++ intro;")
        assertEquals("const s = \"intro\" ++ x;", Pattern.of(error, "const s = \"intro\" ++ x;").render(pattern.template("const s = \"intro\" ++ intro;")))
    }

    @Test
    fun templateNeedingAnUnknownNameIsNotRendered() {
        val pattern = Pattern.of(error, "x = 1;")
        assertNull(pattern.render("\u00002\u0000 = 1;"))
    }

    @Test
    fun storeKeepsFixesAndRejectionsOnDisk() {
        val file = File(Files.createTempDirectory("zigdym").toFile(), "fixes.json")
        try {
            FixStore(file).save("k", SavedFix("t", "r"))
            assertEquals(SavedFix("t", "r"), FixStore(file).find("k"))

            FixStore(file).reject("k", "t")
            val reloaded = FixStore(file)
            assertNull(reloaded.find("k"))
            assertTrue(reloaded.isRejected("k", "t"))
            reloaded.save("k", SavedFix("t", "r"))
            assertNull("a rejected fix is not saved again", reloaded.find("k"))

            reloaded.clear()
            assertFalse(FixStore(file).isRejected("k", "t"))
            file.writeText("not json")
            assertNull(FixStore(file).find("k"))
        } finally {
            file.parentFile.deleteRecursively()
        }
    }
}
