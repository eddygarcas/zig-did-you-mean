package zigdym

import com.intellij.codeInsight.FileModificationService
import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import com.intellij.ui.BrowserHyperlinkListener
import java.util.concurrent.ConcurrentHashMap

/**
 * How much help an idea still gets: less each time the learner fixed that mistake on their own.
 * The fix itself goes first, then the hints, which come back when the learner says they're stuck.
 */
enum class Help {
    /** A hint, the idea, then the fix. */
    FULL,
    /** A hint, the idea, then an example: the learner writes the fix. */
    NO_FIX,
    /** Only the mark, and "I'm stuck" to get the hints back. */
    MARK_ONLY;

    companion object {
        fun after(fixedAlone: Int) = when (fixedAlone) {
            0 -> FULL
            1 -> NO_FIX
            else -> MARK_ONLY
        }
    }
}

/** How often the learner fixed each idea's mistake on their own, kept between IDE sessions. */
@Service(Service.Level.APP)
@State(name = "ZigDidYouMeanLearning", storages = [Storage("zig-did-you-mean-learning.xml", roamingType = RoamingType.DISABLED)])
class LearningProgress : PersistentStateComponent<LearningProgress.Values> {
    class Values {
        var fixedAlone: MutableMap<String, Int> = mutableMapOf()
    }

    private var values = Values()
    override fun getState() = values
    override fun loadState(state: Values) { values = state }

    fun fixedAlone(concept: String) = values.fixedAlone[concept] ?: 0
    fun help(concept: String) = Help.after(fixedAlone(concept))
    val learned get() = values.fixedAlone.count { it.value > 0 }

    fun solvedAlone(concept: String, times: Int = 1) { values.fixedAlone.merge(concept, times, Int::plus) }

    /** Stuck: the idea gets one level more help again. */
    fun stuck(concept: String) { values.fixedAlone[concept] = (minOf(fixedAlone(concept), 2) - 1).coerceAtLeast(0) }

    fun reset() { values.fixedAlone.clear() }

    companion object {
        fun get(): LearningProgress = service()
    }
}

/**
 * How far the learner has gone with each mistake: 0 nothing yet, 1 had the hint, 2 had the explanation.
 * A mistake is an idea on a line's text, so editing the line starts over.
 */
object Learning {

    /**
     * Shows [html] at the caret once the Alt+Enter menu that ran the step has closed: shown while it
     * closes, the hint is hidden again at once (seen on Wayland).
     */
    fun showHint(editor: Editor, html: String) = com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
        if (!editor.isDisposed) HintManager.getInstance().showInformationHint(editor, html, BrowserHyperlinkListener.INSTANCE)
    }
    private val levels = ConcurrentHashMap<String, Int>()
    /** Mistakes of each idea the plugin's fix just removed: those weren't fixed by the learner. */
    private val fixedByPlugin = ConcurrentHashMap<String, Int>()

    fun level(key: String) = levels[key] ?: 0
    fun advance(key: String) { levels.merge(key, 1) { old, _ -> minOf(old + 1, 2) } }
    fun setLevel(key: String, level: Int) { levels[key] = level }

    fun appliedFix(concept: String) { fixedByPlugin.merge(concept, 1, Int::plus) }

    @org.jetbrains.annotations.TestOnly
    fun forget() {
        levels.clear()
        fixedByPlugin.clear()
    }

    /**
     * Counts the mistakes the learner fixed on their own, from the ideas' mistakes in a file [before] and
     * [after] an edit, each with how far zig got ([Stage]). Fewer mistakes of an idea at a later or the
     * same stage were fixed; at an earlier stage, a new syntax error may only hide them.
     */
    fun recordFixed(before: Map<String, Int>, beforeStage: Stage, after: Map<String, Int>, afterStage: Stage, progress: LearningProgress) {
        if (afterStage < beforeStage) return
        for ((concept, count) in before) {
            val gone = count - (after[concept] ?: 0)
            if (gone <= 0) continue
            // The next mistake of this idea starts from the first step again, with the help it has then.
            levels.keys.removeIf { it.startsWith(concept + "\n") }
            val byPlugin = minOf(gone, fixedByPlugin[concept] ?: 0)
            if (byPlugin > 0) fixedByPlugin.merge(concept, -byPlugin, Int::plus)
            if (gone - byPlugin > 0) progress.solvedAlone(concept, gone - byPlugin)
        }
    }

    /** `code` in the catalogue's text as code, the rest as plain text. */
    fun html(text: String): String =
        StringUtil.escapeXmlEntities(text).replace(Regex("`([^`]+)`")) { "<code>${it.groupValues[1]}</code>" }

    fun hint(concept: Concept) = "<b>Hint</b><br>${html(concept.hint)}<br><br><small>Alt+Enter again: the idea behind it</small>"

    fun explanation(concept: Concept, docs: String?, hasFix: Boolean, pickedByModel: Boolean = false): String {
        val link = if (docs != null && concept.docs != null) {
            val anchor = concept.docs
            "<br><br><a href=\"$docs#$anchor\">Zig language reference: ${html(anchor.replace('-', ' '))}</a>"
        } else ""
        val next = if (hasFix) "the fix" else "an example"
        val picked = if (pickedByModel) "<br><br><small>The model chose this idea for this mistake, so it may not fit exactly.</small>" else ""
        return "<b>${html(concept.title)}</b><br>${html(concept.explain)}<br><br><i>${html(concept.ruby)}</i>$link" +
            "$picked<br><br><small>Alt+Enter again: $next</small>"
    }

    fun example(concept: Concept) = "<b>Example</b><pre>${StringUtil.escapeXmlEntities(concept.example)}</pre>"
}

/**
 * One step on a mistake in learning mode, a little more each time: a question, then the idea, then the fix
 * (or an example). Each step opens a popup at the caret; only the fix edits. How much of it is offered
 * depends on how often the learner fixed this idea's mistake on their own ([Help]).
 */
class LearnStep(
    private val concept: Concept,
    private val suggestion: Suggestion?,
    private val docs: String?,
    lineText: String,
    private val pickedByModel: Boolean = false,
) : IntentionAction {
    private val key = concept.id + "\n" + lineText.trim()
    private val level get() = Learning.level(key)
    private val help get() = LearningProgress.get().help(concept.id)
    private val fix get() = suggestion?.takeIf { help == Help.FULL }

    override fun getText() = when {
        help == Help.MARK_ONLY -> "I'm stuck: give me a hint"
        level == 0 -> "Give me a hint"
        level == 1 -> "Explain the idea behind this"
        else -> fix?.let { title(it) } ?: "Show an example"
    }

    override fun getFamilyName() = "Zig: learn"
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null

    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo {
        val fix = fix
        return if (help != Help.MARK_ONLY && level >= 2 && fix != null) IntentionPreviewInfo.CustomDiff(file.fileType, fix.original, fix.replacement)
        else IntentionPreviewInfo.EMPTY
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        editor ?: return
        if (help == Help.MARK_ONLY) {
            // The hints come back, for this idea from now on too, until it is fixed alone again.
            LearningProgress.get().stuck(concept.id)
            Learning.setLevel(key, 1)
            show(editor, Learning.hint(concept))
            return
        }
        val step = level
        val fix = fix
        Learning.advance(key)
        when {
            step == 0 -> show(editor, Learning.hint(concept))
            step == 1 -> show(editor, Learning.explanation(concept, docs, fix != null, pickedByModel))
            fix != null -> {
                if (file == null || !FileModificationService.getInstance().prepareFileForWrite(file)) return
                Learning.appliedFix(concept.id)
                WriteCommandAction.runWriteCommandAction(project, "Did You Mean", null, {
                    ApplySuggestion(fix.line, fix.original, fix.replacement, title(fix)).invoke(project, editor, file)
                })
            }
            else -> show(editor, Learning.example(concept))
        }
    }

    private fun show(editor: Editor, html: String) = Learning.showHint(editor, html)
}
