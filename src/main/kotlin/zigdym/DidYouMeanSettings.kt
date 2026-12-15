package zigdym

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.EnvironmentUtil
import java.io.File

@Service(Service.Level.APP)
@State(name = "ZigDidYouMean", storages = [Storage("zig-did-you-mean.xml", roamingType = RoamingType.DISABLED)])
class DidYouMeanSettings : PersistentStateComponent<DidYouMeanSettings.Values> {
    class Values {
        var ollamaUrl = "http://localhost:11434"
        var model = "qwen3:14b"
        /** "ollama", or "llama-server" for llama.cpp's server at [ollamaUrl] (OpenAI-style chat and /infill). */
        var api = Ollama.OLLAMA
        var zigPath = ""
        /** After the last Zig edit; -1 keeps it until the IDE closes. */
        var keepLoadedMinutes = 30
        var checkOutdated = true
        var suggestCurrentWay = true
        var reviewEdited = true
        var typingHints = true
        /** How long typing must stop before a hint is looked for. */
        var typingDelayMs = 1000
        /** After `std.mem.`, rank its real members by what a small fill-in-the-middle model guesses. */
        var memberHints = false
        var completionModel = "qwen2.5-coder:1.5b"
        /** Where the completion model runs, such as a second Ollama on another graphics card; empty means [ollamaUrl]. */
        var completionUrl = ""
        /** The server at [completionUrl]: "ollama" or "llama-server". */
        var completionApi = Ollama.OLLAMA
        /** Mistakes are explained step by step (a question, the idea, then the fix) instead of fixed at once. */
        var learningMode = false
        /** A goal with tests gets its plan worked out before Alt+Enter asks for it. */
        var planGoalsAhead = true
        /** On an unfinished call or assignment, the ways zig accepts to finish it, after a pause in typing. */
        var finishLines = true
        /** The zls asked about signatures and types when finishing a line; empty finds `zls` on PATH. */
        var zlsPath = ""
    }

    private fun keepAlive(): Any = values.keepLoadedMinutes.let { if (it < 0) -1 else "${it}m" }
    fun ollama() = Ollama(values.ollamaUrl, values.model, keepAlive(), values.api)
    fun completionOllama() = Ollama(values.completionUrl.ifBlank { values.ollamaUrl }, values.completionModel, keepAlive(),
        // Without a URL of its own, the completion model runs on the same server as the main one.
        if (values.completionUrl.isBlank()) values.api else values.completionApi)

    private var values = Values()
    override fun getState() = values
    override fun loadState(state: Values) { values = state }

    /** IDEs started from a desktop launcher often miss the shell's PATH, hence the mise fallback. */
    fun findZig(): String? = values.zigPath.ifBlank { null }
        ?: EnvironmentUtil.getValue("PATH").orEmpty().split(File.pathSeparator)
            .flatMap { listOf(File(it, "zig"), File(it, "zig.exe")) }
            .firstOrNull { it.isFile && it.canExecute() }?.path
        ?: File(System.getProperty("user.home"), ".local/share/mise/shims/zig").takeIf { it.canExecute() }?.path

    /** The zls to ask when finishing a line, or null if there is none (then the file's own declarations are read). */
    fun findZls(): String? = values.zlsPath.ifBlank { null }
        ?: EnvironmentUtil.getValue("PATH").orEmpty().split(File.pathSeparator)
            .flatMap { listOf(File(it, "zls"), File(it, "zls.exe")) }
            .firstOrNull { it.isFile && it.canExecute() }?.path
        ?: File(System.getProperty("user.home"), ".local/share/mise/shims/zls").takeIf { it.canExecute() }?.path

    companion object {
        fun get(): DidYouMeanSettings = service()
    }
}

class DidYouMeanConfigurable : BoundConfigurable("Zig Did You Mean") {
    private val KEEP_LOADED = linkedMapOf(
        "10 minutes" to 10, "30 minutes" to 30, "1 hour" to 60, "4 hours" to 240, "Until the IDE closes" to -1,
    )

    private val APIS = linkedMapOf("Ollama" to Ollama.OLLAMA, "llama.cpp's llama-server" to Ollama.LLAMA_SERVER)

    private fun savedFixes() = DidYouMeanService.store.size.let { if (it == 1) "1 fix" else "$it fixes" }

    override fun createPanel() = panel {
        val values = DidYouMeanSettings.get().state
        row("Ollama URL:") {
            textField().bindText(values::ollamaUrl).align(AlignX.FILL)
                .comment("Code around the broken line is sent to this address.")
        }
        row("Model:") { textField().bindText(values::model).align(AlignX.FILL) }
        row("Server:") {
            comboBox(APIS.keys.toList()).bindItem(
                { APIS.entries.firstOrNull { it.value == values.api }?.key ?: "Ollama" },
                { values.api = APIS[it] ?: Ollama.OLLAMA },
            ).comment("llama-server answers with the model it was started with; the model name above then only " +
                "keys the saved goal steps.")
        }
        row("Keep model loaded:") {
            comboBox(KEEP_LOADED.keys.toList()).bindItem(
                { KEEP_LOADED.entries.firstOrNull { it.value == values.keepLoadedMinutes }?.key ?: "30 minutes" },
                { values.keepLoadedMinutes = KEEP_LOADED[it] ?: 30 },
            ).comment("After you stop editing Zig. Longer means fewer waits for the model to load, " +
                "but its graphics memory stays in use.")
        }
        row("Zig executable:") {
            textField().bindText(values::zigPath).align(AlignX.FILL).comment("Leave empty to find it automatically.")
        }
        row {
            checkBox("Learning mode: explain mistakes step by step").bindSelected(values::learningMode)
                .comment("For people learning Zig. Every line that doesn't compile is marked, and Alt+Enter gives a " +
                    "hint first, then the idea behind it (what Zig expects and why) with a link to the language reference, " +
                    "and only then the fix or an example.")
        }
        row {
            checkBox("Work out goal steps ahead of time").bindSelected(values::planGoalsAhead)
                .comment("When a // goal: has a test, the model starts on it right away, so Alt+Enter usually " +
                    "answers at once. Steps are kept between IDE runs. Off: the model starts when you ask.")
        }
        row("Ideas learned:") {
            fun learned() = LearningProgress.get().learned.let { if (it == 1) "1 idea" else "$it ideas" }
            val count = label(learned())
            button("Start over") {
                LearningProgress.get().reset()
                count.component.text = learned()
            }.comment("Each time you fix a mistake on your own, its idea gets less help: after once, Alt+Enter ends " +
                "with an example instead of the fix; after twice, only the mark, and \"I'm stuck\" brings the hints back.")
        }
        row {
            checkBox("Point out outdated code").bindSelected(values::checkOutdated)
                .comment("Code that compiles but uses what your Zig's standard library marks as deprecated.")
        }
        row {
            checkBox("Suggest the current way of writing working code").bindSelected(values::suggestCurrentWay)
                .comment("Such as @memset instead of a fill loop, or .{ } when the type is already known. " +
                    "Only rewrites that mean the same and that the compiler accepts are shown.")
        }
        row {
            checkBox("Ask the model to review functions you edit").bindSelected(values::reviewEdited)
                .comment("Once a function you changed compiles, the model looks for outdated code no rule catches. " +
                    "Only one-line rewrites the compiler accepts are shown, and the same line elsewhere is then " +
                    "rewritten without the model.")
        }
        row {
            checkBox("Suggest current names while typing").bindSelected(values::typingHints)
                .comment("When typing stops on an old name, such as std.mem.trimLeft( or @enumToInt(, a hint offers " +
                    "the one your Zig has now. Nothing changes unless you press Alt+Enter.")
        }
        row("Pause before a hint (ms):") { intTextField(100..10_000).bindIntText(values::typingDelayMs) }
        row {
            checkBox("Finish the line you are typing").bindSelected(values::finishLines)
                .comment("On an unfinished call or assignment, such as intern = @splat(, the ways to finish it, from " +
                    "what ZLS knows there and the types the file declares. Only ways zig accepts are offered: as a " +
                    "hint, with Alt+Enter, and first in completion.")
        }
        row("ZLS executable:") {
            textField().bindText(values::zlsPath).align(AlignX.FILL)
                .comment("A private ZLS, separate from any your IDE runs. Leave empty to find zls on PATH; " +
                    "without one, only the file's own declarations are read.")
        }
        row {
            checkBox("Also suggest std members after std.mem. and the like").bindSelected(values::memberHints)
                .comment("A small, fast model guesses what comes next; only members your Zig's std really has, " +
                    "and doesn't mark as deprecated, are offered. Needs the model below in Ollama.")
        }
        row("Model for these:") { textField().bindText(values::completionModel).align(AlignX.FILL) }
        row("Ollama URL for these:") {
            textField().bindText(values::completionUrl).align(AlignX.FILL)
                .comment("Leave empty to use the Ollama URL above. A second Ollama, on another graphics card, " +
                    "keeps these quick while the larger model is busy.")
        }
        row("Server for these:") {
            comboBox(APIS.keys.toList()).bindItem(
                { APIS.entries.firstOrNull { it.value == values.completionApi }?.key ?: "Ollama" },
                { values.completionApi = APIS[it] ?: Ollama.OLLAMA },
            ).comment("For the URL just above. llama-server needs a fill-in-the-middle model for its /infill.")
        }
        row("Saved fixes:") {
            val count = label(savedFixes())
            button("Clear") {
                DidYouMeanService.store.clear()
                count.component.text = savedFixes()
            }.comment("Fixes the compiler accepted are reused for the same mistake without asking the model. " +
                "Clearing also forgets the ones you chose not to see again.")
        }
    }
}
