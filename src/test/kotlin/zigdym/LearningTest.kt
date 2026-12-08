package zigdym

import org.junit.Assert.assertEquals
import org.junit.Test

class LearningTest {
    @Test
    fun helpFadesAsMistakesAreFixedAlone() {
        assertEquals(Help.FULL, Help.after(0))
        assertEquals(Help.NO_FIX, Help.after(1))
        assertEquals(Help.MARK_ONLY, Help.after(2))
        assertEquals(Help.MARK_ONLY, Help.after(7))
    }

    @Test
    fun aMistakeGoneAtTheSameOrALaterStageWasFixed() {
        val progress = LearningProgress()
        Learning.recordFixed(mapOf("nil" to 2, "try" to 1), Stage.TYPES, mapOf("nil" to 1), Stage.TYPES, progress)
        assertEquals(1, progress.fixedAlone("nil"))
        assertEquals(1, progress.fixedAlone("try"))
        Learning.recordFixed(mapOf("nil" to 1), Stage.PARSE, emptyMap(), Stage.CLEAN, progress)
        assertEquals(2, progress.fixedAlone("nil"))
    }

    /** A new syntax error stops zig before it gets to the old mistakes: they are hidden, not fixed. */
    @Test
    fun aMistakeHiddenByAnEarlierStageIsNotFixed() {
        val progress = LearningProgress()
        Learning.recordFixed(mapOf("string-eq" to 1), Stage.TYPES, mapOf("semicolon" to 1), Stage.PARSE, progress)
        assertEquals(0, progress.fixedAlone("string-eq"))
    }

    @Test
    fun theFixFromThePluginDoesNotCount() {
        val progress = LearningProgress()
        Learning.appliedFix("unless")
        Learning.recordFixed(mapOf("unless" to 2), Stage.PARSE, emptyMap(), Stage.CLEAN, progress)
        assertEquals("one of the two was the learner's", 1, progress.fixedAlone("unless"))
        Learning.recordFixed(mapOf("unless" to 1), Stage.PARSE, emptyMap(), Stage.CLEAN, progress)
        assertEquals("the plugin's fix was counted once only", 2, progress.fixedAlone("unless"))
    }

    @Test
    fun beingStuckBringsOneLevelOfHelpBack() {
        val progress = LearningProgress()
        progress.solvedAlone("nil", 5)
        progress.stuck("nil")
        assertEquals(Help.NO_FIX, progress.help("nil"))
        progress.stuck("nil")
        assertEquals(Help.FULL, progress.help("nil"))
        progress.stuck("nil")
        assertEquals(Help.FULL, progress.help("nil"))
    }
}
