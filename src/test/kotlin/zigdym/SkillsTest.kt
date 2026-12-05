package zigdym

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SkillsTest {
    @Test
    fun everyBundledSkillLoads() {
        val names = javaClass.getResource("/skills/index.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(names, Skills.builtIn.map { it.name })
        Skills.builtIn.forEach { assertTrue(it.name, it.body.length < 900) }
    }

    @Test
    fun onlyMatchingSkillsAreChosen() {
        val python = Skills.select(Skills.builtIn, "expected ']', found ':'\n    return s[1:];")
        assertEquals(listOf("other-languages"), python.map { it.name })
        assertEquals(emptyList<String>(), Skills.select(Skills.builtIn, "use of undeclared identifier 'foo'\nx = foo;").map { it.name })
        assertTrue(Skills.select(Skills.builtIn, "no field named 'Struct' in union 'lang.Type'").any { it.name == "type-info" })
        assertEquals("", Skills.prompt(emptyList()))
    }

    @Test
    fun aProjectsSkillsComeFirst() {
        val dir = Files.createTempDirectory("skills").toFile()
        try {
            dir.resolve("ours.md").writeText("---\nwhen: expected ']'\n---\nOur slicing guide.\n")
            dir.resolve("broken.md").writeText("---\nwhen: ([\n---\nNot used.\n")
            dir.resolve("notes.txt").writeText("ignored")
            val own = Skills.fromFolder(dir)
            assertEquals(listOf("ours"), own.map { it.name })
            val chosen = Skills.select(own + Skills.builtIn, "expected ']', found ':'")
            assertEquals("ours", chosen.first().name)
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
        assertNull(Skills.parse("x", "no header"))
        assertEquals(emptyList<Skill>(), Skills.fromFolder(null))
    }
}
