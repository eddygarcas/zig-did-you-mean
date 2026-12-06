package zigdym

import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Starts the wait for a pause on every character typed in a Zig file. */
class TypingHintTrigger : TypedHandlerDelegate() {
    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (file.virtualFile?.extension == "zig") project.service<TypingHintService>().typed(editor)
        return Result.CONTINUE
    }
}

/**
 * Once typing stops for a moment, offers the current name for an old one at the cursor, as a hint that
 * the intention key applies. Nothing changes unless it is pressed; typing on hides the hint.
 */
@Service(Service.Level.PROJECT)
class TypingHintService(private val project: Project, private val scope: CoroutineScope) {
    private var job: Job? = null

    fun typed(editor: Editor) {
        job?.cancel()
        val settings = DidYouMeanSettings.get().state
        if (!settings.typingHints) return
        val document = editor.document
        val stamp = document.modificationStamp
        job = scope.launch {
            delay(settings.typingDelayMs.coerceIn(100, 10_000).toLong())
            fun stale() = editor.isDisposed || document.modificationStamp != stamp
            val (lineStart, before, source) = withContext(Dispatchers.EDT) {
                if (stale()) return@withContext null
                val caret = editor.caretModel.offset
                val lineStart = document.getLineStartOffset(document.getLineNumber(caret))
                Triple(lineStart, document.getText(com.intellij.openapi.util.TextRange(lineStart, caret)), document.text)
            } ?: return@launch
            val hint = withContext(Dispatchers.IO) { TypingHints.find(before, source, std()) } ?: return@launch
            withContext(Dispatchers.EDT) {
                if (stale() || editor.caretModel.offset != lineStart + before.length) return@withContext
                show(editor, lineStart, hint)
            }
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

    private companion object {
        val STD = ConcurrentHashMap<String, java.util.Optional<StdApi>>()

        /** The std of the configured zig, read once per zig. */
        fun std(): StdApi? {
            val zig = DidYouMeanSettings.get().findZig() ?: return null
            return STD.computeIfAbsent(zig) { java.util.Optional.ofNullable(runCatching { ZigCompiler(it).stdApi }.getOrNull()) }.orElse(null)
        }
    }
}
