package zigdym

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What ZLS says, read from its answers: the call open at the cursor and its parameters' types, the names
 * in scope with their types, and the type of a name. Pure functions; [ZlsClient] asks.
 */
object Zls {
    /** A parameter of a signature: `comptime T: type` is named T, of type `type`. */
    data class Param(val name: String, val type: String?, val comptime: Boolean = false)

    /** The call open at the cursor: [active] is the parameter there, from 1. */
    data class Signature(val label: String, val doc: String?, val params: List<Param>, val active: Int)

    /** A name in scope, or a member: [kind] is LSP's CompletionItemKind (2 method, 3 function, 5 field, 6 variable, 21 constant). */
    data class Name(val name: String, val type: String, val kind: Int = 0)

    /**
     * What ZLS says at a place of a file: the [signature] of the call open there, the [names] in scope,
     * [members] of an expression (`init.arena`), and [typeOf] a name at (row, col).
     */
    class Info(
        val signature: Signature?,
        val names: List<Name>,
        val members: ((String) -> List<Name>)? = null,
        val typeOf: (row: Int, col: Int) -> String? = { _, _ -> null },
    )

    /** A place where a name is used: [line] from 1. */
    data class Reference(val file: File, val line: Int)

    /** Requests wait at most this long (ms): ZLS answers in milliseconds once it has the file. */
    const val TIMEOUT_MS = 3000L

    private val IDENT = Regex("""^[A-Za-z_]\w*$""")
    private val PARAM = Regex("""^\s*(\w+)\s*:\s*(.*?)\s*$""")
    private val COMPTIME_PARAM = Regex("""^\s*comptime\s+(\w+)\s*:\s*(.*?)\s*$""")
    private val NAME_KINDS = setOf(5, 6, 21)
    private val MEMBER_KINDS = setOf(2, 3, 5)

    /** The project a file belongs to: the nearest folder with build.zig, build.zig.zon or .git. */
    fun root(file: File): File {
        val dir = file.absoluteFile.parentFile
        return generateSequence(dir) { it.parentFile }
            .firstOrNull { d -> listOf("build.zig", "build.zig.zon", ".git").any { File(d, it).exists() } } ?: dir
    }

    fun uri(file: File): String = file.absoluteFile.toPath().toUri().toString()

    /** The answer to signatureHelp, or null. */
    fun signature(result: JsonElement?): Signature? {
        val help = result?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val signatures = help["signatures"]?.takeIf { it.isJsonArray }?.asJsonArray?.takeIf { it.size() > 0 } ?: return null
        val s = (signatures.getOrNull(help.int("activeSignature") ?: 0) ?: signatures[0]).asJsonObject
        val label = s.string("label") ?: return null
        val params = s["parameters"]?.takeIf { it.isJsonArray }?.asJsonArray.orEmpty().map { p ->
            val l = p.asJsonObject["label"]
            val text = if (l != null && l.isJsonArray) {
                val (from, to) = l.asJsonArray.map { it.asInt }
                label.substring(from.coerceIn(0, label.length), to.coerceIn(0, label.length))
            } else l?.asString.orEmpty()
            PARAM.find(text)?.let { Param(it.groupValues[1], it.groupValues[2]) }
                ?: COMPTIME_PARAM.find(text)?.let { Param(it.groupValues[1], it.groupValues[2], comptime = true) }
                ?: Param(text, null)
        }
        val doc = s["documentation"]?.let { d -> if (d.isJsonObject) d.asJsonObject.string("value") else d.takeIf { it.isJsonPrimitive }?.asString }
        return Signature(label, doc, params, (s.int("activeParameter") ?: help.int("activeParameter") ?: 0) + 1)
    }

    /** The names in scope from a completion answer: variables, constants, parameters, fields. */
    fun names(result: JsonElement?): List<Name> = items(result, NAME_KINDS)

    /** The fields and functions (with `fn (...) R` as their type) from a completion answer after `expr.`. */
    fun members(result: JsonElement?): List<Name> = items(result, MEMBER_KINDS)

    private fun items(result: JsonElement?, kinds: Set<Int>): List<Name> {
        val items = when {
            result == null -> return emptyList()
            result.isJsonArray -> result.asJsonArray
            result.isJsonObject -> result.asJsonObject["items"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
            else -> return emptyList()
        }
        return items.mapNotNull { e ->
            val it = e.takeIf { e.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val kind = it.int("kind") ?: return@mapNotNull null
            val label = it.string("label") ?: return@mapNotNull null
            val detail = it.string("detail") ?: return@mapNotNull null
            Name(label, detail.trim(), kind).takeIf { kind in kinds && IDENT.matches(label) }
        }
    }

    /**
     * The type in a hover: ZLS puts it on its own line in parentheses, `([100]u8)`, after the
     * declaration (`var intern: [100]u8 = undefined`).
     */
    fun hoverType(result: JsonElement?): String? {
        val contents = result?.takeIf { it.isJsonObject }?.asJsonObject?.get("contents") ?: return null
        val value = when {
            contents.isJsonObject -> contents.asJsonObject.string("value")
            contents.isJsonArray -> contents.asJsonArray.firstOrNull()?.let { if (it.isJsonObject) it.asJsonObject.string("value") else it.asString }
            contents.isJsonPrimitive -> contents.asString
            else -> null
        } ?: return null
        val m = Regex("""\n\(([^\n]+)\)\s*`*\s*$""").find(value) ?: Regex("""\(([^\n]+)\)\s*$""").find(value)
        return m?.groupValues?.get(1)?.trim()
    }

    /** The places of a references answer. */
    fun references(result: JsonElement?): List<Reference> =
        result?.takeIf { it.isJsonArray }?.asJsonArray.orEmpty().mapNotNull { e ->
            val loc = e.asJsonObject
            val file = runCatching { Path.of(URI(loc.string("uri"))).toFile() }.getOrNull() ?: return@mapNotNull null
            val line = loc["range"]?.asJsonObject?.get("start")?.asJsonObject?.int("line") ?: return@mapNotNull null
            Reference(file, line + 1)
        }

    private fun JsonObject.string(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
    private fun JsonObject.int(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
    private fun JsonArray.getOrNull(i: Int) = if (i in 0 until size()) get(i) else null
    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()
}

/**
 * A private ZLS: started for one project, over stdio (JSON-RPC with Content-Length framing), attached to
 * no editor, and kept in step with the text by this plugin. It works whether or not the IDE runs ZLS.
 */
class ZlsClient(path: String, val root: File) : AutoCloseable {
    private val process: Process = ProcessBuilder(path).directory(root).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    private val output: OutputStream = process.outputStream
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonElement?>>()
    private val ids = AtomicInteger()
    private val versions = HashMap<String, Int>()
    private val texts = HashMap<String, String>()
    // An answer to the server's own requests must say `"result": null`.
    private val gson = GsonBuilder().serializeNulls().create()

    /** Whether ZLS answered the initialize request. */
    val ready: Boolean

    init {
        Thread({ read(BufferedInputStream(process.inputStream)) }, "zig-did-you-mean ZLS").apply { isDaemon = true }.start()
        val capabilities = mapOf(
            "general" to mapOf("positionEncodings" to listOf("utf-16")),
            "textDocument" to mapOf(
                "hover" to mapOf("contentFormat" to listOf("plaintext")),
                "signatureHelp" to mapOf("signatureInformation" to mapOf("parameterInformation" to mapOf("labelOffsetSupport" to true))),
            ),
        )
        val answer = request("initialize", mapOf(
            "processId" to ProcessHandle.current().pid(),
            "rootUri" to root.absoluteFile.toPath().toUri().toString().trimEnd('/'),
            "capabilities" to capabilities,
        ), INITIALIZE_MS)
        ready = answer != null
        if (ready) notify("initialized", emptyMap<String, Any>())
    }

    val isAlive: Boolean get() = ready && process.isAlive

    /**
     * What ZLS says at ([row], [col]) of [source], the text of [file]: [row] from 1, [col] the characters
     * before the cursor on that line.
     */
    fun ask(file: File, source: String, row: Int, col: Int): Zls.Info {
        val uri = Zls.uri(file)
        val lines = source.split("\n")
        fun position(r: Int, k: Int) = mapOf("line" to r - 1, "character" to k.coerceIn(0, lines.getOrNull(r - 1)?.length ?: 0))
        val doc = mapOf("uri" to uri)
        val (signature, names) = synchronized(this) {
            sync(uri, source)
            Zls.signature(request("textDocument/signatureHelp", mapOf("textDocument" to doc, "position" to position(row, col)))) to
                Zls.names(request("textDocument/completion", mapOf("textDocument" to doc, "position" to position(row, col))))
        }
        // The members of an expression at this line, from completion after `expr.` put in place of the line.
        fun members(expr: String): List<Zls.Name> {
            val probe = (lines.getOrNull(row - 1) ?: "").takeWhile { it.isWhitespace() } + "_ = " + expr + "."
            val copy = lines.toMutableList().also { if (row - 1 in it.indices) it[row - 1] = probe }
            return synchronized(this) {
                sync(uri, copy.joinToString("\n"))
                Zls.members(request("textDocument/completion", mapOf("textDocument" to doc,
                    "position" to mapOf("line" to row - 1, "character" to probe.length))))
            }
        }
        fun typeOf(r: Int, k: Int): String? = synchronized(this) {
            sync(uri, source)
            Zls.hoverType(request("textDocument/hover", mapOf("textDocument" to doc, "position" to position(r, k))))
        }
        return Zls.Info(signature, names, ::members, ::typeOf)
    }

    /** Where the name at ([row], [col]) of [source] (the text of [file]) is used, across the project; not its declaration. */
    fun references(file: File, source: String, row: Int, col: Int): List<Zls.Reference> = synchronized(this) {
        val uri = Zls.uri(file)
        sync(uri, source)
        val line = source.split("\n").getOrNull(row - 1) ?: ""
        Zls.references(request("textDocument/references", mapOf(
            "textDocument" to mapOf("uri" to uri),
            "position" to mapOf("line" to row - 1, "character" to col.coerceIn(0, line.length)),
            "context" to mapOf("includeDeclaration" to false),
        )))
    }

    /** Sends ZLS [text] as the content of [uri] if it changed. */
    @Synchronized
    fun sync(uri: String, text: String) {
        if (texts[uri] == text) return
        val version = (versions[uri] ?: 0) + 1
        versions[uri] = version
        if (version == 1) {
            notify("textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to uri, "languageId" to "zig", "version" to version, "text" to text)))
        } else {
            notify("textDocument/didChange", mapOf("textDocument" to mapOf("uri" to uri, "version" to version),
                "contentChanges" to listOf(mapOf("text" to text))))
        }
        texts[uri] = text
    }

    /** ZLS's answer, or null if it gave an error or none in time. */
    fun request(method: String, params: Any, timeoutMs: Long = Zls.TIMEOUT_MS): JsonElement? {
        val id = ids.incrementAndGet()
        val answer = CompletableFuture<JsonElement?>()
        pending[id] = answer
        return try {
            send(mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params))
            answer.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            if (!answer.isDone) runCatching { notify("\$/cancelRequest", mapOf("id" to id)) }
            null
        } finally {
            pending.remove(id)
        }
    }

    fun notify(method: String, params: Any) = send(mapOf("jsonrpc" to "2.0", "method" to method, "params" to params))

    private fun send(message: Any) {
        val body = gson.toJson(message).toByteArray(StandardCharsets.UTF_8)
        synchronized(output) {
            output.write("Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }

    private fun read(input: InputStream) {
        try {
            while (true) {
                var length = -1
                while (true) {
                    val header = readLine(input) ?: return
                    if (header.isEmpty()) break
                    if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
                }
                if (length < 0) continue
                val message = JsonParser.parseString(String(input.readNBytes(length), StandardCharsets.UTF_8)).asJsonObject
                val id = message["id"]
                when {
                    // A request of the server's own (configuration, progress): an empty answer is enough.
                    message.has("method") && id != null -> send(JsonObject().apply {
                        addProperty("jsonrpc", "2.0")
                        add("id", id)
                        add("result", JsonNull.INSTANCE)
                    })
                    id != null && id.isJsonPrimitive -> pending[id.asInt]?.complete(
                        if (message.has("error")) null else message["result"]?.takeUnless { it is JsonNull })
                }
            }
        } catch (_: Exception) {
            // ZLS stopped: requests run out of time, and the next one starts another.
        } finally {
            pending.values.forEach { it.complete(null) }
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    override fun close() {
        if (process.isAlive) {
            runCatching { request("shutdown", JsonNull.INSTANCE, 500) }
            runCatching { notify("exit", JsonNull.INSTANCE) }
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) process.destroy()
        }
    }

    private companion object {
        const val INITIALIZE_MS = 5000L
    }
}

/** One private ZLS per project folder, started when first asked; [path] gives the zls to run, or null for none. */
open class ZlsClients(private val path: () -> String?) : AutoCloseable {
    private val clients = ConcurrentHashMap<File, ZlsClient>()

    /** The ZLS for [file]'s project, ready, or null (no zls, or it didn't start). */
    fun clientFor(file: File): ZlsClient? {
        val zls = path() ?: return null
        val root = Zls.root(file)
        clients[root]?.let { if (it.isAlive) return it else { clients.remove(root); it.close() } }
        val started = runCatching { ZlsClient(zls, root) }.getOrNull() ?: return null
        if (!started.ready) { started.close(); return null }
        clients.putIfAbsent(root, started)?.let { started.close(); return it }
        return started
    }

    /** What ZLS says at ([row], [col]) of [source], the text of [file]; null without ZLS. */
    fun ask(file: File, source: String, row: Int, col: Int): Zls.Info? = clientFor(file)?.ask(file, source, row, col)

    fun references(file: File, source: String, row: Int, col: Int): List<Zls.Reference>? = clientFor(file)?.references(file, source, row, col)

    override fun close() {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
    }
}

/** The project's private ZLS processes, stopped when the project closes. */
@Service(Service.Level.PROJECT)
class ZlsService : ZlsClients({ DidYouMeanSettings.get().findZls() }), Disposable {
    override fun dispose() = close()
}
