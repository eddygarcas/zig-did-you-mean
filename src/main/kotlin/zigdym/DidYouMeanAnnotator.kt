package zigdym

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.PathManager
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
        if (DidYouMeanSettings.get().state.learningMode) planGoals(input.source, zig, onDisk)
        return input.project.service<DidYouMeanService>().findings(input.file, input.source, zig, onDisk)
    }

    /** Off the UI thread: the goals' plans are kept on disk, and worked out before Alt+Enter asks for them. */
    private fun planGoals(source: String, zig: String, onDisk: File?) {
        val settings = DidYouMeanSettings.get()
        val version = Goals.version(zig)
        Goals.useStore(PathManager.getSystemDir().resolve("zig-did-you-mean/goal-plans").toFile(), version, settings.state.model)
        if (!settings.state.planGoalsAhead) return
        val lines = source.split("\n")
        for (goal in Goals.find(lines)) Goals.prefetch(goal, lines, { settings.ollama() }, { ZigCompiler(zig, onDisk) }, version)
    }

    override fun apply(file: PsiFile, findings: List<Finding>, holder: AnnotationHolder) {
        val document = file.viewProvider.document ?: return
        if (DidYouMeanSettings.get().state.learningMode) goals(file, document, holder)
        for (f in findings) {
            val range = document.lineRange(f.line, f.text) ?: continue
            val indent = f.text.length - f.text.trimStart().length
            val s = f.suggestion
            if (f.error != null) { // learning mode: the compiler's words, and a hint before any fix
                val message = f.error + (f.concept?.let { "\n" + learningNote(it) } ?: "")
                val annotation = holder.newAnnotation(HighlightSeverity.ERROR, message)
                    .range(TextRange(range.startOffset + indent, range.endOffset))
                when {
                    f.concept != null -> annotation.withFix(LearnStep(f.concept, s, f.docs, f.text, f.pickedByModel))
                    s != null -> annotation.withFix(ApplySuggestion(s.line, s.original, s.replacement, title(s)))
                }
                if (s != null) annotation.withFix(RejectSuggestion(s))
                annotation.create()
                continue
            }
            // Code that works but isn't the current way gets a gentler mark than code that doesn't compile.
            val severity = if (f.weak) HighlightSeverity.WEAK_WARNING else HighlightSeverity.WARNING
            val message = listOfNotNull(s?.let(::title), f.note, s?.reason?.ifBlank { null })
                .joinToString("\n")
            val annotation = holder.newAnnotation(severity, message).range(TextRange(range.startOffset + indent, range.endOffset))
            if (s != null) annotation.withFix(ApplySuggestion(s.line, s.original, s.replacement, title(s))).withFix(RejectSuggestion(s))
            annotation.create()
        }
    }
}

/** In learning mode, each `// goal:` comment and its code offer the next step towards it. */
private fun goals(file: PsiFile, document: Document, holder: AnnotationHolder) {
    val zig = DidYouMeanSettings.get().findZig() ?: return
    val onDisk = file.virtualFile?.path?.let(::File)?.takeIf { it.isFile }
    val lines = document.text.split("\n")
    for (goal in Goals.find(lines)) {
        val start = document.getLineStartOffset(goal.line - 1)
        val end = document.getLineEndOffset(goal.lastLine - 1)
        val tests = Goals.tests(lines, goal)
        val annotation = holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(TextRange(start, end))
        // No test yet: the model can suggest one, from the goal and where the function is called.
        if (tests.isEmpty() && goal.name != null) annotation.withFix(SuggestGoalTest(goal, zig, onDisk))
        annotation.withFix(GoalHelp(goal, tests, zig, onDisk)).create()
    }
}

/** Under a mistake in learning mode: less help as the learner fixes this idea's mistakes on their own. */
private fun learningNote(concept: Concept): String {
    val times = LearningProgress.get().fixedAlone(concept.id)
    return when (Help.after(times)) {
        Help.FULL -> "Alt+Enter: a hint"
        Help.NO_FIX -> "You fixed this once before. Alt+Enter: a hint"
        Help.MARK_ONLY -> "You fixed this $times times before: you know this one."
    }
}

/** A one-line fix shows the new line; a function fix, how much of it changes (the preview shows the diff). */
internal fun title(s: Suggestion): String {
    if (!s.isFunction) return "Did you mean: ${s.replacement.trim()}"
    val name = Regex("""\bfn\s+(\w+)""").find(s.original)?.groupValues?.get(1) ?: "the function"
    val changed = s.changedLines.let { if (it == 1) "1 line changes" else "$it lines change" }
    return "Did you mean: rewrite $name the current way ($changed)"
}

/** Fields are plain values so the IDE can show its standard diff preview. */
class ApplySuggestion(
    private val line: Int,
    private val original: String,
    private val replacement: String,
    private val title: String,
) : IntentionAction {
    override fun getText() = title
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

/** The range of the lines from 1-based [line] holding [expected] (one or more lines), or null if they no longer do. */
private fun Document.lineRange(line: Int, expected: String): TextRange? {
    val last = line - 1 + expected.count { it == '\n' }
    if (line < 1 || last >= lineCount) return null
    val range = TextRange(getLineStartOffset(line - 1), getLineEndOffset(last))
    return range.takeIf { getText(it) == expected }
}
