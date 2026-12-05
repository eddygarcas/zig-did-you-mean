package zigdym

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import java.io.File

class DidYouMeanAnnotator : ExternalAnnotator<DidYouMeanAnnotator.Input, List<Finding>>() {
    class Input(val project: Project, val file: VirtualFile, val source: String)

    // The default implementation skips files with syntax errors, which are exactly the ones we want.
    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? {
        val virtualFile = file.virtualFile ?: return null
        if (virtualFile.extension != "zig") return null
        return Input(file.project, virtualFile, editor.document.text)
    }

    override fun doAnnotate(input: Input): List<Finding> {
        val zig = DidYouMeanSettings.get().findZig() ?: return emptyList()
        val onDisk = File(input.file.path).takeIf { it.isFile }
        return input.project.service<DidYouMeanService>().findings(input.file, input.source, zig, onDisk)
    }

    override fun apply(file: PsiFile, findings: List<Finding>, holder: AnnotationHolder) {
        val document = file.viewProvider.document ?: return
        for (f in findings) {
            val range = document.lineRange(f.line, f.text) ?: continue
            val indent = f.text.length - f.text.trimStart().length
            val s = f.suggestion
            // Outdated code works, so it gets a gentler mark than code that doesn't compile.
            val severity = if (f.outdated) HighlightSeverity.WEAK_WARNING else HighlightSeverity.WARNING
            val outdated = if (f.outdated) "Outdated: ${f.message}" else null
            val message = listOfNotNull(s?.let { "Did you mean: ${it.replacement.trim()}" }, outdated, s?.reason?.ifBlank { null })
                .joinToString("\n")
            val annotation = holder.newAnnotation(severity, message).range(TextRange(range.startOffset + indent, range.endOffset))
            if (s != null) annotation.withFix(ApplySuggestion(s.line, s.original, s.replacement)).withFix(RejectSuggestion(s))
            annotation.create()
        }
    }
}

/** Fields are plain values so the IDE can show its standard diff preview. */
class ApplySuggestion(private val line: Int, private val original: String, private val replacement: String) : IntentionAction {
    override fun getText() = "Did you mean: ${replacement.trim()}"
    override fun getFamilyName() = "Zig: did you mean"
    override fun startInWriteAction() = true

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) =
        file?.viewProvider?.document?.lineRange(line, original) != null

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        val document = file?.viewProvider?.document ?: return
        val range = document.lineRange(line, original) ?: return
        document.replaceString(range.startOffset, range.endOffset, replacement)
    }
}

/** Forgets a suggestion that compiles but isn't what was meant, so neither the saved fixes nor the model repeat it. */
class RejectSuggestion(private val suggestion: Suggestion) : IntentionAction {
    override fun getText() = "Don't suggest this again"
    override fun getFamilyName() = "Zig: don't suggest this again"
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = file?.virtualFile != null
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile) = IntentionPreviewInfo.EMPTY

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        project.service<DidYouMeanService>().reject(file?.virtualFile ?: return, suggestion)
    }
}

/** The range of 1-based [line], or null if it no longer contains [expected]. */
private fun Document.lineRange(line: Int, expected: String): TextRange? {
    if (line > lineCount) return null
    val range = TextRange(getLineStartOffset(line - 1), getLineEndOffset(line - 1))
    return range.takeIf { getText(it) == expected }
}
