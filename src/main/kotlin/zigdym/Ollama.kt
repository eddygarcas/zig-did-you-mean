package zigdym

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class OllamaException(message: String) : Exception(message)

/**
 * The calls to a local model server: Ollama, or llama.cpp's llama-server with [api] [LLAMA_SERVER] (its
 * OpenAI-style chat held to a JSON schema, and /infill). [keepAlive] is how long Ollama keeps the model in
 * memory after the last call: a duration like "30m", or -1 for until it is unloaded.
 */
class Ollama(private val url: String, val model: String, private val keepAlive: Any = "30m", val api: String = OLLAMA) {
    val isLlamaServer get() = api == LLAMA_SERVER

    /** What error messages call the server. */
    private val name get() = if (isLlamaServer) "llama-server" else "Ollama"

    /** Called with Ollama's counts and timings for each answer, for measuring where time goes. */
    var onStats: ((JsonObject) -> Unit)? = null

    fun chat(messages: List<Map<String, String>>, format: Any, temperature: Double, maxTokens: Int = 250): String {
        if (isLlamaServer) {
            // The server's own template, with thinking off: the answer is the JSON the schema allows.
            val reply = post("/v1/chat/completions", mapOf(
                "model" to model,
                "messages" to messages,
                "stream" to false,
                "temperature" to temperature,
                "max_tokens" to maxTokens,
                "response_format" to mapOf("type" to "json_schema", "json_schema" to mapOf("name" to "answer", "schema" to format)),
                "chat_template_kwargs" to mapOf("enable_thinking" to false),
            ), ANSWER_TIMEOUT)
            onStats?.invoke(reply)
            return reply["choices"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()?.asJsonObject
                ?.get("message")?.asJsonObject?.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        }
        val body = mapOf(
            "model" to model,
            "messages" to messages,
            "stream" to false,
            "format" to format,
            "keep_alive" to keepAlive,
            // num_predict stops small models that never close the JSON string.
            "options" to OPTIONS + mapOf("temperature" to temperature, "num_predict" to maxTokens),
        ) + if (canThink) mapOf("think" to false) else emptyMap() // reasoning first would take far too long
        val reply = post("/api/chat", body, ANSWER_TIMEOUT)
        onStats?.invoke(reply)
        return reply["message"].asJsonObject["content"].asString
    }

    /**
     * What a fill-in-the-middle model writes between [prefix] and [suffix], up to the end of the line.
     * Short and quick: [timeout] is what a hint while typing can wait.
     */
    fun fill(prefix: String, suffix: String, temperature: Double, seed: Int, timeout: Duration = Duration.ofSeconds(2)): String {
        if (isLlamaServer) {
            val body = mapOf("input_prefix" to prefix, "input_suffix" to suffix, "temperature" to temperature, "seed" to seed,
                "n_predict" to 32, "stop" to listOf("\n"))
            return post("/infill", body, timeout)["content"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().substringBefore('\n')
        }
        val body = mapOf(
            "model" to model, "prompt" to prefix, "suffix" to suffix, "stream" to false, "keep_alive" to keepAlive,
            "options" to OPTIONS + mapOf("temperature" to temperature, "seed" to seed, "num_predict" to 32, "stop" to listOf("\n")),
        )
        return post("/api/generate", body, timeout)["response"]?.asString.orEmpty().substringBefore('\n')
    }

    /** Loads the model without asking anything, so the first real request doesn't wait for it. */
    fun load() {
        if (isLlamaServer) {
            // The model is loaded with the server; a one-token answer wakes one that went to sleep when idle.
            post("/v1/chat/completions", mapOf("model" to model, "max_tokens" to 1, "stream" to false,
                "messages" to listOf(mapOf("role" to "user", "content" to "hi")),
                "chat_template_kwargs" to mapOf("enable_thinking" to false)), LOAD_TIMEOUT)
            return
        }
        post("/api/generate", mapOf("model" to model, "keep_alive" to keepAlive, "options" to OPTIONS), LOAD_TIMEOUT)
    }

    /** Frees the model's memory now (Ollama only: llama-server keeps the model it was started with). */
    fun unload() {
        if (isLlamaServer) return
        post("/api/generate", mapOf("model" to model, "keep_alive" to 0), Duration.ofSeconds(3))
    }

    private val canThink by lazy {
        post("/api/show", mapOf("model" to model), ANSWER_TIMEOUT)["capabilities"]?.asJsonArray
            ?.any { it.asString == "thinking" } == true
    }

    private fun post(path: String, body: Any, timeout: Duration): JsonObject {
        val request = HttpRequest.newBuilder(URI.create(url.trimEnd('/') + path))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Gson().toJson(body)))
            .build()
        val response = try {
            HTTP.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: ConnectException) {
            throw OllamaException("$name isn't running at $url.")
        }
        if (response.statusCode() == 404 && !isLlamaServer) throw OllamaException("The model isn't installed. Run: ollama pull $model")
        if (response.statusCode() != 200) throw OllamaException("$name error: ${response.body().take(200)}")
        return runCatching { JsonParser.parseString(response.body()).asJsonObject }
            .getOrElse { throw OllamaException("$name gave no JSON: ${response.body().take(200)}") }
    }

    companion object {
        const val OLLAMA = "ollama"
        const val LLAMA_SERVER = "llama-server"
        private val HTTP: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
        // Loading a large model can take a minute or more on a slow disk, and requests wait for it.
        private val ANSWER_TIMEOUT: Duration = Duration.ofMinutes(3)
        private val LOAD_TIMEOUT: Duration = Duration.ofMinutes(5)
        // Every call must ask for the same context size, or Ollama loads the model again.
        private val OPTIONS = mapOf("num_ctx" to 4096)
    }
}
