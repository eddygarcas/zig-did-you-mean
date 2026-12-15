package zigdym

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.intention.HighPriorityAction
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile

/**
 * The ways to finish the line found at the last pause in typing ([TypingHintService]), first in completion:
 * each replaces what is typed of the last word, and the rest of the line, with the finished line.
 */
class FinishCompletion : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        if (parameters.originalFile.virtualFile?.extension != "zig") return
        val editor = parameters.editor
        val finished = parameters.originalFile.project.service<TypingHintService>().finishedFor(editor) ?: return
        val document = editor.document
        val caret = parameters.offset
        val line = document.getLineNumber(caret)
        val lineStart = document.getLineStartOffset(line)
        if (line != finished.line || caret - lineStart < finished.col) return
        val before = document.getText(TextRange(lineStart, caret))
        val word = Regex("""\w*$""").find(before)?.value.orEmpty()
        val from = before.length - word.length
        val matching = result.withPrefixMatcher(word)
        for ((i, f) in finished.found.withIndex()) {
            if (from > f.line.length) continue
            val tail = f.line.substring(from)
            val element = LookupElementBuilder.create(f, tail)
                .withPresentableText(f.line.trim())
                .withTypeText(if (f.checked) "checked by zig" else "finish", true)
                .withInsertHandler { context, _ ->
                    // What was after the cursor (a parenthesis the editor closed) is part of the finished line.
                    val doc = context.document
                    val end = doc.getLineEndOffset(doc.getLineNumber(context.tailOffset))
                    if (end > context.tailOffset) doc.deleteString(context.tailOffset, end)
                }
            matching.addElement(PrioritizedLookupElement.withPriority(element, 1000.0 - i))
        }
    }
}

/**
 * Alt+Enter on a line being typed: "Finish: <line>", for each way zig accepted at the last pause. Three
 * intentions, one per way, as each has its own title.
 */
abstract class FinishLine(private val index: Int) : IntentionAction, HighPriorityAction {
    private var title = "Finish the line"

    override fun getText() = title
    override fun getFamilyName() = "Zig: finish the line"
    override fun startInWriteAction() = true

    private fun way(editor: Editor?, file: PsiFile?): Pair<TypingHintService.Finished, Finish.Found>? {
        if (editor == null || file?.virtualFile?.extension != "zig") return null
        val finished = file.project.service<TypingHintService>().finishedFor(editor) ?: return null
        if (editor.document.getLineNumber(editor.caretModel.offset) != finished.line) return null
        return finished to (finished.found.getOrNull(index) ?: return null)
    }

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        val (_, found) = way(editor, file) ?: return false
        title = "Finish: " + found.line.trim()
        return true
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        val (finished, found) = way(editor, file) ?: return
        val document = editor!!.document
        val start = document.getLineStartOffset(finished.line)
        val end = document.getLineEndOffset(finished.line)
        if (document.getText(TextRange(start, end)) != finished.text) return
        document.replaceString(start, end, found.line)
        editor.caretModel.moveToOffset(start + found.line.length)
    }

    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo {
        // The preview runs on a copy of the file: the ways belong to the original's document.
        val document = file.originalFile.viewProvider.document ?: return IntentionPreviewInfo.EMPTY
        val finished = project.service<TypingHintService>().finishedFor(document) ?: return IntentionPreviewInfo.EMPTY
        val found = finished.found.getOrNull(index) ?: return IntentionPreviewInfo.EMPTY
        return IntentionPreviewInfo.CustomDiff(file.fileType, finished.text, found.line)
    }
}

class FinishFirstWay : FinishLine(0)
class FinishSecondWay : FinishLine(1)
class FinishThirdWay : FinishLine(2)
