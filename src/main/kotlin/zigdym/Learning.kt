package zigdym

import com.intellij.codeInsight.FileModificationService
import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import com.intellij.ui.BrowserHyperlinkListener
import java.util.concurrent.ConcurrentHashMap

/**
 * How far the learner has gone with each mistake: 0 nothing yet, 1 had the hint, 2 had the explanation.
 * A mistake is an idea on a line's text, so editing the line starts over.
 */
object Learning {
    private val levels = ConcurrentHashMap<String, Int>()

    fun level(key: String) = levels[key] ?: 0
    fun advance(key: String) { levels.merge(key, 1) { old, _ -> minOf(old + 1, 2) } }

    /** `code` in the catalogue's text as code, the rest as plain text. */
    fun html(text: String): String =
        StringUtil.escapeXmlEntities(text).replace(Regex("`([^`]+)`")) { "<code>${it.groupValues[1]}</code>" }

    fun hint(concept: Concept) = "<b>Hint</b><br>${html(concept.hint)}<br><br><small>Alt+Enter again: the idea behind it</small>"

    fun explanation(concept: Concept, docs: String?, hasFix: Boolean): String {
        val link = if (docs != null && concept.docs != null) {
            val anchor = concept.docs
            "<br><br><a href=\"$docs#$anchor\">Zig language reference: ${html(anchor.replace('-', ' '))}</a>"
        } else ""
        val next = if (hasFix) "the fix" else "an example"
        return "<b>${html(concept.title)}</b><br>${html(concept.explain)}<br><br><i>${html(concept.ruby)}</i>$link" +
            "<br><br><small>Alt+Enter again: $next</small>"
    }

    fun example(concept: Concept) = "<b>Example</b><pre>${StringUtil.escapeXmlEntities(concept.example)}</pre>"
}

/**
 * One step on a mistake in learning mode, a little more each time: a question, then the idea, then the fix
 * (or an example when there is no fix). Each step opens a popup at the caret; only the last one edits.
 */
class LearnStep(
    private val concept: Concept,
    private val suggestion: Suggestion?,
    private val docs: String?,
    lineText: String,
) : IntentionAction {
    private val key = concept.id + "\n" + lineText.trim()
    private val level get() = Learning.level(key)

    override fun getText() = when (level) {
        0 -> "Give me a hint"
        1 -> "Explain the idea behind this"
        else -> suggestion?.let { title(it) } ?: "Show an example"
    }

    override fun getFamilyName() = "Zig: learn"
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = editor != null

    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo =
        if (level >= 2 && suggestion != null) IntentionPreviewInfo.CustomDiff(file.fileType, suggestion.original, suggestion.replacement)
        else IntentionPreviewInfo.EMPTY

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        editor ?: return
        val step = level
        Learning.advance(key)
        when {
            step == 0 -> show(editor, Learning.hint(concept))
            step == 1 -> show(editor, Learning.explanation(concept, docs, suggestion != null))
            suggestion != null -> {
                if (file == null || !FileModificationService.getInstance().prepareFileForWrite(file)) return
                WriteCommandAction.runWriteCommandAction(project, "Did You Mean", null, {
                    ApplySuggestion(suggestion.line, suggestion.original, suggestion.replacement, title(suggestion)).invoke(project, editor, file)
                })
            }
            else -> show(editor, Learning.example(concept))
        }
    }

    private fun show(editor: Editor, html: String) =
        HintManager.getInstance().showInformationHint(editor, html, BrowserHyperlinkListener.INSTANCE)
}
