package zigdym

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Against the std of the zig on PATH (0.17). */
class MemberHintsTest {
    private val std = ZigCompiler("zig").stdApi!!

    private fun rank(path: String, vararg guesses: String, typed: String = ""): List<String> {
        val (current, deprecated) = std.currentMembers(path)!!
        return MemberHints.rank(guesses.toList(), current, deprecated, typed).map { it.name }
    }

    @Test
    fun theSpotIsAStdNameFollowedByADot() {
        assertEquals(MemberHints.Target("std.mem", "mem", "", 22), MemberHints.target("    const i = std.mem.", ""))
        assertEquals(MemberHints.Target("std.mem", "mem", "fi", 22), MemberHints.target("    const i = std.mem.fi", ""))
        assertEquals("mem", MemberHints.target("_ = mem.", "const mem = std.mem;\n")!!.path)
        assertNull(MemberHints.target("_ = mem.", ""))
        assertNull(MemberHints.target("_ = list.", ""))
        assertNull(MemberHints.target("// std.mem.", ""))
        assertNull(MemberHints.target("const x = std.", ""))
    }

    @Test
    fun aRealCurrentGuessIsKeptAndADeprecatedOneBecomesItsReplacement() {
        assertEquals("readInt", rank("mem", "readInt").first())
        val options = std.currentMembers("mem")!!.let { (c, d) -> MemberHints.rank(listOf("indexOfScalar"), c, d, "") }
        assertEquals("findScalar", options.single().name)
        assertEquals("indexOfScalar", options.single().was)
    }

    @Test
    fun anInventedGuessPointsAtMembersSharingItsWords() {
        assertTrue(rank("mem", "alignUp").toString(), rank("mem", "alignUp").all { it.startsWith("align") })
        assertTrue(rank("ascii", "containsIgnoreCase").toString(), "findIgnoreCase" in rank("ascii", "containsIgnoreCase"))
        // Sharing nothing, a guess says nothing: no option rather than a random one.
        assertEquals(emptyList<String>(), rank("mem", "zz"))
    }

    @Test
    fun onlyMembersStartingWithWhatIsTypedCount() {
        assertTrue(rank("mem", "findScalar", typed = "find").first() == "findScalar")
        assertTrue(rank("mem", "zzz", typed = "find").all { it.startsWith("find") })
    }

    /**
     * Every `std.X.` in the fixed batch-4/5 code, cut right after the dot. ZIGDYM_MEMBERS=model runs it;
     * the right member in the options, and the time per model call, go to build/live-members.txt.
     */
    @Test
    fun liveMembersAfterAStdDot() {
        val model = System.getenv("ZIGDYM_MEMBERS")
        assumeTrue(model != null)
        val ollama = Ollama(System.getenv("ZIGDYM_OLLAMA") ?: "http://localhost:11434", model!!)
        ollama.load()
        val report = StringBuilder()
        var hits = 0
        var total = 0
        val times = mutableListOf<Long>()
        for (line in File("src/test/testData/members.jsonl").readLines()) {
            val o = JsonParser.parseString(line).asJsonObject
            val (path, expected) = o["path"].asString to o["expected"].asString
            val (current, deprecated) = std.currentMembers(path) ?: continue
            val guesses = listOf(0.0 to 0, 0.7 to 1, 0.7 to 2).map { (t, s) ->
                val start = System.nanoTime()
                ollama.fill(o["prefix"].asString, o["suffix"].asString, t, s).also { times += (System.nanoTime() - start) / 1_000_000 }
            }
            val options = MemberHints.rank(guesses, current, deprecated, "").map { it.name }
            total++
            if (expected in options) hits++
            report.appendLine("${if (expected in options) "OK  " else "    "}std.$path.$expected  guesses ${guesses.map { it.take(24) }} -> $options")
        }
        times.sort()
        report.appendLine("$hits of $total have the member in the options; per call median ${times[times.size / 2]} ms, 90th ${times[times.size * 9 / 10]} ms")
        File("build/live-members.txt").writeText(report.toString())
        println(report)
    }
}
