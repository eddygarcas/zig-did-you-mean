package zigdym

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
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
        loadModel()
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
            val suggester = Suggester(zig, DidYouMeanSettings.get().ollama(), store)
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

    /**
     * Loads the model while the user edits Zig, so it is usually ready by their first mistake.
     * Repeating this keeps it loaded for the chosen time after the last edit.
     */
    private fun loadModel() {
        val now = System.currentTimeMillis()
        if (now - lastLoad < LOAD_EVERY_MS) return
        lastLoad = now
        scope.launch(Dispatchers.IO) {
            val ollama = DidYouMeanSettings.get().ollama()
            // Problems are reported by the first real request, where the user sees why.
            if (runCatching { ollama.load() }.isSuccess) loaded = ollama
        }
    }

    /** "Don't suggest this again": forget [suggestion] here and in the saved fixes. */
    fun reject(file: VirtualFile, suggestion: Suggestion) {
        val pattern = Pattern.of(suggestion.error, suggestion.original)
        store.reject(pattern.key, pattern.template(suggestion.replacement))
        synchronized(answers) {
            answers.replaceAll { _, answer ->
                if (answer.orElse(null)?.copy(line = suggestion.line) == suggestion) Optional.empty() else answer
            }
        }
        scope.launch { rehighlight(file) }
    }

    private suspend fun rehighlight(file: VirtualFile) {
        val psi = readAction { if (file.isValid) PsiManager.getInstance(project).findFile(file) else null } ?: return
        withContext(Dispatchers.EDT) { DaemonCodeAnalyzer.getInstance(project).restart(psi, "Zig suggestion ready") }
    }

    @TestOnly
    fun isBusy(file: VirtualFile) = jobs[file]?.job?.isActive == true

    @TestOnly
    fun forgetAnswers() {
        answers.clear()
        lastLoad = 0
    }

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

    companion object {
        @Volatile private var lastLoad = 0L
        private const val LOAD_EVERY_MS = 60_000L

        /** The model this plugin loaded, if any: only that one is unloaded when the IDE closes. */
        @Volatile var loaded: Ollama? = null
            private set

        /** Shared by all projects: a mistake learned in one is fixed the same way in the others. */
        val store by lazy { FixStore(PathManager.getConfigDir().resolve("zig-did-you-mean/saved-fixes.json").toFile()) }
        private const val MAX_ERRORS = 3
        private const val TYPING_PAUSE_MS = 600L
    }
}
