package zigdym

import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Starts the wait for a pause on every character typed in a Zig file. */
class TypingHintTrigger : TypedHandlerDelegate() {
    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (file.virtualFile?.extension == "zig") project.service<TypingHintService>().typed(editor)
        return Result.CONTINUE
    }
}

/**
 * Once typing stops for a moment, offers the current name for an old one at the cursor; on an unfinished
 * call or assignment, the ways zig accepts to finish it ([Finish]); or (opt-in) the std members a small
 * model's guesses point to after `std.mem.`, as a hint that the intention key applies. Nothing changes
 * unless it is pressed; typing on hides the hint.
 */
@Service(Service.Level.PROJECT)
class TypingHintService(private val project: Project, private val scope: CoroutineScope) {
    private var job: Job? = null

    /** The ways to finish a line found at the last pause, while the text is as it was then. */
    class Finished(val editor: Editor, val stamp: Long, val line: Int, val col: Int, val text: String, val found: List<Finish.Found>)

    @Volatile private var finished: Finished? = null

    /** The ways to finish the line found for [editor] at the last pause, if its text hasn't changed since. */
    fun finishedFor(editor: Editor): Finished? = finished?.takeIf { it.editor == editor && it.stamp == editor.document.modificationStamp }

    fun finishedFor(document: Document): Finished? = finished?.takeIf { it.editor.document == document && it.stamp == document.modificationStamp }

    /** Sets what [finishedFor] gives, as a pause would (tests). */
    @org.jetbrains.annotations.TestOnly
    fun setFinished(value: Finished?) { finished = value }

    fun typed(editor: Editor) {
        job?.cancel()
        finished = null
        val settings = DidYouMeanSettings.get().state
        if (!settings.typingHints) return
        val document = editor.document
        val stamp = document.modificationStamp
        job = scope.launch {
            delay(settings.typingDelayMs.coerceIn(100, 10_000).toLong())
            fun stale() = editor.isDisposed || document.modificationStamp != stamp
            val (line, lineStart, before, after, source) = withContext(Dispatchers.EDT) {
                if (stale()) return@withContext null
                val caret = editor.caretModel.offset
                val line = document.getLineNumber(caret)
                val lineStart = document.getLineStartOffset(line)
                Cursor(line, lineStart, document.getText(TextRange(lineStart, caret)),
                    document.getText(TextRange(caret, document.getLineEndOffset(line))), document.text)
            } ?: return@launch
            val caret = lineStart + before.length
            val hint = withContext(Dispatchers.IO) { TypingHints.find(before, source, std()) }
            if (hint != null) {
                withContext(Dispatchers.EDT) { if (!stale() && editor.caretModel.offset == caret) show(editor, lineStart, hint) }
                return@launch
            }
            // An unfinished call or assignment: the ways zig accepts to finish it.
            val zig = if (settings.finishLines) DidYouMeanSettings.get().findZig() else null
            val path = FileDocumentManager.getInstance().getFile(document)?.path?.let(::File)
            if (zig != null && path != null && Finish.unfinished(before, after)) {
                val compiler = ZigCompiler(zig, path.takeIf { it.isFile })
                val ollama = if (settings.memberHints) DidYouMeanSettings.get().completionOllama() else null
                val model = ollama?.let { o -> Finish.Fill { prefix, suffix, temperature, seed -> o.fill(prefix, suffix, temperature, seed) } }
                val zls = project.service<ZlsService>()
                val (found, message) = withContext(Dispatchers.IO) {
                    val found = Finish.find(compiler, source, line + 1, before.length, model, ::stale) { r, k ->
                        runCatching { zls.ask(path, source, r, k) }.getOrNull()
                    }
                    found to found.takeIf { it.isNotEmpty() }?.let { Finish.message(it, compiler.libDir) }
                }
                if (message == null) return@launch
                withContext(Dispatchers.EDT) {
                    if (stale() || editor.caretModel.offset != caret) return@withContext
                    finished = Finished(editor, stamp, line, before.length, before + after, found)
                    show(editor, line, found, message)
                }
                return@launch
            }
            if (!settings.memberHints) return@launch
            val target = MemberHints.target(before, source) ?: return@launch
            val options = withContext(Dispatchers.IO) { members(target, source, caret) }
            if (options.isEmpty()) return@launch
            withContext(Dispatchers.EDT) { if (!stale() && editor.caretModel.offset == caret) show(editor, lineStart, target, options) }
        }
    }

    private data class Cursor(val line: Int, val lineStart: Int, val before: String, val after: String, val source: String)

    /** The ways to finish line [line] (from 0): Alt+Enter puts in the first; the others are in completion and the intentions. */
    private fun show(editor: Editor, line: Int, found: List<Finish.Found>, message: String) {
        val document = editor.document
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        val text = document.getText(TextRange(start, end))
        val indent = text.length - text.trimStart().length
        val key = KeymapUtil.getFirstKeyboardShortcutText("ShowIntentionActions").ifEmpty { "Alt+Enter" }
        val lines = message.lines()
        val html = "<html><body>" + (listOf(lines.first() + "   $key") + lines.drop(1)).joinToString("<br>") { Learning.html(it) } + "</body></html>"
        HintManager.getInstance().showQuestionHint(editor, html, start + indent, end) {
            replaceLine(project, editor, line, text, found.first().line)
        }
    }

    /** The real members of the std type at [target] that a small model's guesses for this spot point to. */
    private fun members(target: MemberHints.Target, source: String, caret: Int): List<MemberHints.Option> {
        val (current, deprecated) = std()?.currentMembers(target.path) ?: return emptyList()
        val ollama = DidYouMeanSettings.get().completionOllama()
        val prefix = source.substring(maxOf(0, caret - CONTEXT_BEFORE), caret)
        val suffix = source.substring(caret, minOf(source.length, caret + CONTEXT_AFTER))
        fun guess(temperature: Double, seed: Int) = target.typed + ollama.fill(prefix, suffix, temperature, seed)
        val (temperature, seed) = SAMPLES.first()
        // If the model isn't loaded (it was unloaded after a while, or Ollama just started), the first
        // guess runs out of time: load it, which takes a few seconds once, and ask again.
        val first = runCatching { guess(temperature, seed) }.getOrElse {
            runCatching { ollama.load() }.getOrNull() ?: return emptyList()
            DidYouMeanService.loadedCompletion = ollama
            runCatching { guess(temperature, seed) }.getOrNull()
        }
        val guesses = listOfNotNull(first) + SAMPLES.drop(1).mapNotNull { (t, s) -> runCatching { guess(t, s) }.getOrNull() }
        return MemberHints.rank(guesses, current, deprecated, target.typed)
    }

    private fun show(editor: Editor, lineStart: Int, target: MemberHints.Target, options: List<MemberHints.Option>) {
        val document = editor.document
        val start = lineStart + target.start
        val end = start + target.typed.length
        // Nothing to offer if the only option is what is typed already.
        if (options.singleOrNull()?.name == target.typed) return
        val marker = document.createRangeMarker(start, end)
        val key = KeymapUtil.getFirstKeyboardShortcutText("ShowIntentionActions").ifEmpty { "Alt+Enter" }
        val names = options.joinToString(", ") { it.name + (it.was?.let { w -> " (not $w)" } ?: "") }
        HintManager.getInstance().showQuestionHint(editor, "Did you mean ${target.owner}.$names? $key", start, end) {
            if (!marker.isValid || document.getText(marker.textRange) != target.typed) return@showQuestionHint false
            fun insert(option: MemberHints.Option) {
                if (!marker.isValid || document.getText(marker.textRange) != target.typed) return
                WriteCommandAction.runWriteCommandAction(project, "Did You Mean", null, {
                    document.replaceString(marker.startOffset, marker.endOffset, option.name)
                    editor.caretModel.moveToOffset(marker.startOffset + option.name.length)
                })
                marker.dispose()
            }
            if (options.size == 1) insert(options.single())
            else JBPopupFactory.getInstance().createPopupChooserBuilder(options)
                .setTitle("${target.owner}.")
                .setItemChosenCallback { insert(it) }
                .createPopup().showInBestPositionFor(editor)
            true
        }
    }

    private fun show(editor: Editor, lineStart: Int, hint: TypingHints.Hint) {
        val document = editor.document
        val start = lineStart + hint.start
        val end = lineStart + hint.end
        val marker = document.createRangeMarker(start, end)
        val key = KeymapUtil.getFirstKeyboardShortcutText("ShowIntentionActions").ifEmpty { "Alt+Enter" }
        val note = hint.note?.let { " ($it)" } ?: ""
        HintManager.getInstance().showQuestionHint(editor, "Did you mean ${hint.new}?$note $key", start, end) {
            if (!marker.isValid || document.getText(marker.textRange) != hint.old) return@showQuestionHint false
            WriteCommandAction.runWriteCommandAction(project, "Did You Mean", null, {
                document.replaceString(marker.startOffset, marker.endOffset, hint.new)
            })
            marker.dispose()
            true
        }
    }

    companion object {
        /** Puts [new] in place of line [line] (from 0) of [editor], if it still reads [old], and the caret at its end. */
        fun replaceLine(project: Project, editor: Editor, line: Int, old: String, new: String): Boolean {
            val document = editor.document
            if (line >= document.lineCount) return false
            val start = document.getLineStartOffset(line)
            val end = document.getLineEndOffset(line)
            if (document.getText(TextRange(start, end)) != old) return false
            WriteCommandAction.runWriteCommandAction(project, "Finish the Line", null, {
                document.replaceString(start, end, new)
                editor.caretModel.moveToOffset(start + new.length)
            }, *listOfNotNull(PsiDocumentManager.getInstance(project).getPsiFile(document)).toTypedArray())
            return true
        }

        /** Greedy first, then two samples, for different readings of the same spot. */
        private val SAMPLES = listOf(0.0 to 0, 0.7 to 1, 0.7 to 2)
        private const val CONTEXT_BEFORE = 3000
        private const val CONTEXT_AFTER = 1500
        private val STD = ConcurrentHashMap<String, java.util.Optional<StdApi>>()

        /** The std of the configured zig, read once per zig. */
        private fun std(): StdApi? {
            val zig = DidYouMeanSettings.get().findZig() ?: return null
            return STD.computeIfAbsent(zig) { java.util.Optional.ofNullable(runCatching { ZigCompiler(it).stdApi }.getOrNull()) }.orElse(null)
        }
    }
}
