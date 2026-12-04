package zigdym

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.TestOnly
import java.io.IOException
import java.util.Collections
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Runs the model in the background and remembers its answers, so highlighting never waits for it. */
@Service(Service.Level.PROJECT)
class DidYouMeanService(private val project: Project, private val scope: CoroutineScope) {

    /** Empty = the model had no valid answer; don't ask again. */
    private val answers: MutableMap<String, Optional<Suggestion>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Optional<Suggestion>>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, Optional<Suggestion>>) = size > 500
        },
    )
    private val jobs = ConcurrentHashMap<VirtualFile, Request>()
    private class Request(val source: String, val job: Job)
    @Volatile private var warned = false

    /** Returns the suggestions known now; missing ones are computed and the file is then re-highlighted. */
    fun suggestions(file: VirtualFile, source: String, zig: ZigCompiler): List<Suggestion> {
        val check = try {
            zig.check(source)
        } catch (e: IOException) {
            warnOnce("Can't run zig: ${e.message}")
            return emptyList()
        }
        val lines = source.split("\n")
        val errors = check.errors.distinctBy { it.line }.take(MAX_ERRORS)
        val (known, missing) = errors.partition { answers.containsKey(key(lines, it)) }

        // Highlighting also re-runs without edits; only new text makes a running request obsolete.
        val running = jobs[file]
        if (running == null || !running.job.isActive || running.source != source) {
            running?.job?.cancel()
            if (missing.isEmpty()) jobs.remove(file)
            else jobs[file] = Request(source, request(file, source, zig, check, missing))
        }
        // The line may have moved since the answer was cached.
        return known.mapNotNull { answers[key(lines, it)]?.orElse(null)?.copy(line = it.line) }
    }

    private fun request(file: VirtualFile, source: String, zig: ZigCompiler, check: CheckResult, errors: List<ZigError>) =
        scope.launch(Dispatchers.IO) {
            delay(TYPING_PAUSE_MS)
            val settings = DidYouMeanSettings.get().state
            val suggester = Suggester(zig, settings.ollamaUrl, settings.model)
            val lines = source.split("\n")
            for (error in errors) {
                val result = try {
                    runInterruptible { suggester.suggest(source, check, error) }
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnOnce(e.message ?: e.javaClass.simpleName)
                    return@launch
                }
                warned = false
                answers[key(lines, error)] = Optional.ofNullable(result)
                if (result != null) rehighlight(file)
            }
        }

    private suspend fun rehighlight(file: VirtualFile) {
        val psi = readAction { if (file.isValid) PsiManager.getInstance(project).findFile(file) else null } ?: return
        withContext(Dispatchers.EDT) { DaemonCodeAnalyzer.getInstance(project).restart(psi, "Zig suggestion ready") }
    }

    @TestOnly
    fun isBusy(file: VirtualFile) = jobs[file]?.job?.isActive == true

    private fun warnOnce(text: String) {
        if (warned) return
        warned = true
        Notification("Zig Did You Mean", "Zig Did You Mean", text, NotificationType.WARNING)
            .addAction(NotificationAction.createSimpleExpiring("Open settings") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, DidYouMeanConfigurable::class.java)
            })
            .notify(project)
    }

    private fun key(lines: List<String>, error: ZigError) = error.message + "\n" + Suggester.excerpt(lines, error.line)

    private companion object {
        const val MAX_ERRORS = 3
        const val TYPING_PAUSE_MS = 600L
    }
}
