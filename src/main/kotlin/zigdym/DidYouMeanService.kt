package zigdym

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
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
import java.io.File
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
    private val idiomJobs = ConcurrentHashMap<VirtualFile, Request>()

    /** Checked rewrites from [Idioms]; empty = none of the candidates kept the file working. */
    private val rewrites: MutableMap<String, Optional<Suggestion>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Optional<Suggestion>>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, Optional<Suggestion>>) = size > 500
        },
    )
    /** Checked rewrites from the model's review, by function text; lines count from the function's first. */
    private val reviews: MutableMap<String, List<Suggestion>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<Suggestion>>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, List<Suggestion>>) = size > 200
        },
    )
    private val reviewJobs = ConcurrentHashMap<VirtualFile, Request>()
    /** Ideas the model picked for mistakes no pattern explains; empty = none fits. */
    private val picks: MutableMap<String, Optional<Concept>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Optional<Concept>>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, Optional<Concept>>) = size > 500
        },
    )
    private val pickJobs = ConcurrentHashMap<VirtualFile, Request>()
    /** Per file, in learning mode: how far zig got last time, and how many mistakes of each idea it had. */
    private val mistakes = ConcurrentHashMap<VirtualFile, Pair<Stage, Map<String, Int>>>()

    /** The functions of each file as first seen: those are not "edited", and aren't reviewed. */
    private val baselines = ConcurrentHashMap<VirtualFile, Set<String>>()
    private class Request(val source: String, val job: Job)
    @Volatile private var warned = false

    /**
     * Returns what is known now: suggestions, and outdated code (flagged at once, as std documents it).
     * Missing suggestions are computed in the background and the file is then re-highlighted.
     */
    fun findings(file: VirtualFile, source: String, zigPath: String, onDisk: File?): List<Finding> {
        loadModel()
        val zig = ZigCompiler(zigPath, onDisk, outdatedStd(zigPath, onDisk?.parentFile))
        val check = try {
            zig.check(source)
        } catch (e: IOException) {
            warnOnce("Can't run zig: ${e.message}")
            return emptyList()
        }
        val lines = source.split("\n")
        val all = check.errors.distinctBy { it.line }
        val errors = all.take(MAX_ERRORS)
        val (known, missing) = errors.partition { answers.containsKey(key(lines, it)) }

        // Highlighting also re-runs without edits; only new text makes a running request obsolete.
        val running = jobs[file]
        if (running == null || !running.job.isActive || running.source != source) {
            running?.job?.cancel()
            if (missing.isEmpty()) jobs.remove(file)
            else jobs[file] = Request(source, request(file, source, zig, check, missing))
        }
        val outdated = check.stage == Stage.OUTDATED
        val learning = DidYouMeanSettings.get().state.learningMode && !outdated
        val findings = all.take(MAX_OUTDATED).mapNotNull { error ->
            // The line may have moved since the answer was cached.
            val suggestion = if (error in known) answers[key(lines, error)]?.orElse(null)?.let { it.copy(line = error.line - it.offset) }
                // A function fix may reach past the lines the cache key covers.
                ?.takeIf { it.line >= 1 && lines.drop(it.line - 1).take(it.original.count { c -> c == '\n' } + 1).joinToString("\n") == it.original }
            else null
            if (learning) {
                // Every error is marked, at once: a learner needs to see that something is wrong before any fix.
                val matched = Concepts.find(error, lines)
                val picked = if (matched == null) picks[key(lines, error)]?.orElse(null) else null
                return@mapNotNull Finding(error.line, lines[error.line - 1], null, false, suggestion,
                    error.message, matched ?: picked, zig.langref, pickedByModel = picked != null)
            }
            if (suggestion == null && !outdated) return@mapNotNull null
            Finding(error.line, lines[error.line - 1], if (outdated) "Outdated: ${error.message}" else null, outdated, suggestion)
        }
        trackFixes(file, check.stage, if (learning) findings else emptyList())
        if (learning) pickIdeas(file, source, lines, errors.filter { Concepts.canPick(it) && Concepts.find(it, lines) == null })
        val current = findings + idioms(file, source, zig, check, findings.map { it.line }.toSet())
        // One mark per line: a compile error first, then a rule, then the review.
        return (current + reviews(file, source, zig, check, current.map { it.line }.toSet())).distinctBy { it.line }
    }

    /**
     * In learning mode, the model picks an idea for mistakes no pattern explains, in the background
     * like the fixes; the file is highlighted again once it has.
     */
    private fun pickIdeas(file: VirtualFile, source: String, lines: List<String>, unexplained: List<ZigError>) {
        val missing = unexplained.filterNot { picks.containsKey(key(lines, it)) }
        val running = pickJobs[file]
        if (running != null && running.job.isActive && running.source == source) return
        running?.job?.cancel()
        if (missing.isEmpty()) {
            pickJobs.remove(file)
            return
        }
        pickJobs[file] = Request(source, scope.launch(Dispatchers.IO) {
            delay(TYPING_PAUSE_MS)
            val ollama = DidYouMeanSettings.get().ollama()
            for (error in missing) {
                val concept = try {
                    runInterruptible { Concepts.pick(error, lines, ollama) }
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnOnce(e.message ?: e.javaClass.simpleName)
                    return@launch
                }
                picks[key(lines, error)] = Optional.ofNullable(concept)
                if (concept != null) rehighlight(file)
            }
        })
    }

    /** In learning mode, which mistakes went away since the last check: those the learner fixed on their own count. */
    private fun trackFixes(file: VirtualFile, stage: Stage, findings: List<Finding>) {
        if (!DidYouMeanSettings.get().state.learningMode) {
            mistakes.remove(file)
            return
        }
        val counts = findings.mapNotNull { it.concept?.id }.groupingBy { it }.eachCount()
        val previous = mistakes.put(file, stage to counts) ?: return
        Learning.recordFixed(previous.second, previous.first, counts, stage, LearningProgress.get())
    }

    /**
     * Lines that work but have a current way of writing them (see [Idioms]). Only for code that compiles;
     * each rewrite is checked by the compiler in the background, and shown once it keeps the file working.
     */
    private fun idioms(file: VirtualFile, source: String, zig: ZigCompiler, check: CheckResult, taken: Set<Int>): List<Finding> {
        val settings = DidYouMeanSettings.get().state
        if (check.stage < Stage.OUTDATED || !settings.suggestCurrentWay && !settings.reviewEdited) {
            idiomJobs.remove(file)?.job?.cancel()
            return emptyList()
        }
        val lines = source.split("\n")
        val rules = if (settings.suggestCurrentWay) Idioms.find(lines) else emptyList()
        // What the model's reviews taught before, wherever the same line turns up.
        val learned = if (settings.reviewEdited) Reviewer.learned(lines, store) else emptyList()
        val matches = (rules + learned).distinctBy { it.line }.filter { it.line !in taken }.take(MAX_IDIOMS)
        val (known, missing) = matches.partition { rewrites.containsKey(idiomKey(lines, it)) }
        val running = idiomJobs[file]
        if (running == null || !running.job.isActive || running.source != source) {
            running?.job?.cancel()
            if (missing.isEmpty()) idiomJobs.remove(file)
            else idiomJobs[file] = Request(source, verify(file, source, zig, check, missing))
        }
        return known.mapNotNull { match ->
            val note = if (match.key == Pattern.REVIEW) REVIEW_NOTE else null
            rewrites[idiomKey(lines, match)]?.orElse(null)?.let { Finding(match.line, match.original, note, true, it.copy(line = match.line)) }
        }
    }

    private fun verify(file: VirtualFile, source: String, zig: ZigCompiler, check: CheckResult, matches: List<IdiomMatch>) =
        scope.launch(Dispatchers.IO) {
            delay(TYPING_PAUSE_MS)
            val lines = source.split("\n")
            for (match in matches) {
                val pattern = Pattern.of(match.key, match.original)
                val accepted = runInterruptible {
                    // Only a line zig actually checks can show that a rewrite compiles.
                    if (!zig.analyses(source, match.line)) return@runInterruptible null
                    match.candidates.firstOrNull { candidate ->
                        if (store.isRejected(pattern.key, pattern.template(candidate))) return@firstOrNull false
                        val after = zig.check(lines.toMutableList().also { it[match.line - 1] = candidate }.joinToString("\n"))
                        zig.keepsWorking(check, after)
                    }
                }
                rewrites[idiomKey(lines, match)] = Optional.ofNullable(
                    accepted?.let { Suggestion(match.line, match.original, it, match.reason, match.key) },
                )
                if (accepted != null) rehighlight(file)
            }
        }

    private fun idiomKey(lines: List<String>, match: IdiomMatch) = "idiom\n" + Suggester.excerpt(lines, match.line)

    /**
     * Functions edited since the file was first seen are looked over by the model once the file compiles,
     * for outdated code no rule catches (see [Reviewer]). Only rewrites the compiler accepts are shown.
     */
    private fun reviews(file: VirtualFile, source: String, zig: ZigCompiler, check: CheckResult, taken: Set<Int>): List<Finding> {
        val lines = source.split("\n")
        val functions = Functions.find(lines)
        val baseline = baselines.computeIfAbsent(file) { functions.map { it.text }.toSet() }
        if (check.stage < Stage.OUTDATED || !DidYouMeanSettings.get().state.reviewEdited) {
            reviewJobs.remove(file)?.job?.cancel()
            return emptyList()
        }
        val edited = functions.filter { it.text !in baseline && it.end - it.start < MAX_FUNCTION_LINES }
        val (known, missing) = edited.partition { reviews.containsKey(it.text) }
        val running = reviewJobs[file]
        if (running == null || !running.job.isActive || running.source != source) {
            running?.job?.cancel()
            if (missing.isEmpty()) reviewJobs.remove(file)
            else reviewJobs[file] = Request(source, review(file, source, zig, check, missing.take(MAX_REVIEWS), taken))
        }
        return known.flatMap { function ->
            reviews[function.text].orEmpty().map { found ->
                val line = function.start + found.line
                Finding(line, lines[line - 1], REVIEW_NOTE, true, found.copy(line = line))
            }
        }
    }

    private fun review(file: VirtualFile, source: String, zig: ZigCompiler, check: CheckResult, functions: List<ZigFunction>, taken: Set<Int>) =
        scope.launch(Dispatchers.IO) {
            // Longer than for errors: a review is only worth it once the user has stopped typing.
            delay(REVIEW_PAUSE_MS)
            val reviewer = Reviewer(zig, DidYouMeanSettings.get().ollama(), store)
            for (function in functions) {
                val found = try {
                    runInterruptible { reviewer.review(source, check, function, taken) }
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnOnce(e.message ?: e.javaClass.simpleName)
                    return@launch
                }
                warned = false
                reviews[function.text] = found.map { it.copy(line = it.line - function.start) }
                if (found.isNotEmpty()) rehighlight(file)
            }
        }

    /** The std copy that shows outdated code, once built; it is built in the background on first use. */
    private fun outdatedStd(zig: String, dir: File?): OutdatedStd? {
        if (!DidYouMeanSettings.get().state.checkOutdated) return null
        val std = OUTDATED_STD.computeIfAbsent(zig) {
            OutdatedStd(it, PathManager.getSystemDir().resolve("zig-did-you-mean/outdated-std").toFile()) { problem ->
                thisLogger().warn(problem)
            }
        }
        if (std.ready(dir) != null) return std
        val key = zig + "\n" + dir?.path
        if (BUILDING.add(key)) scope.launch(Dispatchers.IO) {
            try {
                std.lib(dir)
            } finally {
                BUILDING.remove(key)
            }
            withContext(Dispatchers.EDT) { if (!project.isDisposed) DaemonCodeAnalyzer.getInstance(project).restart("Outdated-code check ready") }
        }
        return null
    }

    private fun request(file: VirtualFile, source: String, zig: ZigCompiler, check: CheckResult, errors: List<ZigError>) =
        scope.launch(Dispatchers.IO) {
            delay(TYPING_PAUSE_MS)
            val skills = Skills.fromFolder(project.basePath?.let { java.io.File(it, Skills.PROJECT_FOLDER) }) + Skills.builtIn
            val suggester = Suggester(zig, DidYouMeanSettings.get().ollama(), store, skills = skills)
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
            val settings = DidYouMeanSettings.get()
            val ollama = settings.ollama()
            // Problems are reported by the first real request, where the user sees why.
            if (runCatching { ollama.load() }.isSuccess) loaded = ollama
            // The hints after std.mem. wait only briefly for an answer, too briefly for a model to load.
            if (settings.state.memberHints) {
                val completion = settings.completionOllama()
                if (runCatching { completion.load() }.isSuccess) loadedCompletion = completion
            }
        }
    }

    /** "Don't suggest this again": forget [suggestion] here and in the saved fixes. */
    fun reject(file: VirtualFile, suggestion: Suggestion) {
        val pattern = Pattern.of(suggestion.error, suggestion.original)
        store.reject(pattern.key, pattern.template(suggestion.replacement))
        for (cache in listOf(answers, rewrites)) synchronized(cache) {
            cache.replaceAll { _, answer ->
                if (answer.orElse(null)?.copy(line = suggestion.line) == suggestion) Optional.empty() else answer
            }
        }
        synchronized(reviews) {
            reviews.replaceAll { _, found ->
                found.filterNot { it.original == suggestion.original && it.replacement == suggestion.replacement }
            }
        }
        scope.launch { rehighlight(file) }
    }

    private suspend fun rehighlight(file: VirtualFile) {
        val psi = readAction { if (file.isValid) PsiManager.getInstance(project).findFile(file) else null } ?: return
        withContext(Dispatchers.EDT) { DaemonCodeAnalyzer.getInstance(project).restart(psi, "Zig suggestion ready") }
    }

    @TestOnly
    fun isBusy(file: VirtualFile) = listOf(jobs, idiomJobs, reviewJobs, pickJobs).any { it[file]?.job?.isActive == true }

    @TestOnly
    fun isBuildingOutdatedStd() = BUILDING.isNotEmpty()

    @TestOnly
    fun forgetAnswers() {
        answers.clear()
        rewrites.clear()
        reviews.clear()
        baselines.clear()
        mistakes.clear()
        picks.clear()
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
        private val OUTDATED_STD = ConcurrentHashMap<String, OutdatedStd>()
        private val BUILDING: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private const val MAX_OUTDATED = 20
        private const val MAX_IDIOMS = 10
        private const val MAX_REVIEWS = 2
        /** Longer functions don't fit in the model's context with the rules. */
        private const val MAX_FUNCTION_LINES = 120
        private const val REVIEW_PAUSE_MS = 2000L
        /** The compiler shows a rewrite compiles, not that it does the same, unlike for the rules' rewrites. */
        const val REVIEW_NOTE = "From the model's review: it compiles, but check that it does the same."
        private const val LOAD_EVERY_MS = 60_000L

        /** The model this plugin loaded, if any: only that one is unloaded when the IDE closes. */
        @Volatile var loaded: Ollama? = null
            private set
        /** The same for the model behind the hints after `std.mem.`. */
        @Volatile var loadedCompletion: Ollama? = null

        /** Shared by all projects: a mistake learned in one is fixed the same way in the others. */
        val store by lazy { FixStore(PathManager.getConfigDir().resolve("zig-did-you-mean/saved-fixes.json").toFile()) }
        private const val MAX_ERRORS = 3
        private const val TYPING_PAUSE_MS = 600L
    }
}
