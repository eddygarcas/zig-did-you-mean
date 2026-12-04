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

data class Suggestion(val line: Int, val original: String, val replacement: String, val reason: String)

class OllamaException(message: String) : Exception(message)

/** Asks a local Ollama model what a broken line was meant to be, and keeps only answers the compiler accepts. */
class Suggester(private val zig: ZigCompiler, private val ollamaUrl: String, private val model: String) {

    fun suggest(source: String, check: CheckResult, error: ZigError): Suggestion? {
        val lines = source.split("\n")
        val original = lines.getOrNull(error.line - 1)?.takeIf { it.isNotBlank() } ?: return null
        val messages = mutableListOf(
            message("system", "You fix mistakes in Zig ${zig.version()} code. $SYSTEM$RULES"),
            message("user", "Compiler error:\n${(listOf(error.message) + error.hints).joinToString("\n")}\n\nCode (wrong line marked >>):\n${excerpt(lines, error.line)}"),
        )
        repeat(ATTEMPTS) { attempt ->
            // Retries get some randomness, or the model tends to repeat itself.
            val answer = ask(messages, temperature = attempt * 0.4) ?: return null
            val code = answer["replacement"]?.asString?.trim()?.lineSequence()?.first()?.trim().orEmpty()
            val replacement = original.takeWhile { it.isWhitespace() } + code
            var problem = "That does not change the line."
            if (code.isNotEmpty() && replacement.trim() != original.trim()) {
                val fixed = lines.toMutableList().also { it[error.line - 1] = replacement }.joinToString("\n")
                val after = zig.check(fixed)
                if (zig.isFixed(check, after, error.line, original)) {
                    return Suggestion(error.line, original, replacement, answer["reason"]?.asString.orEmpty())
                }
                problem = "That still fails: " + after.errors.take(3).joinToString("; ") { it.message }
            }
            messages += message("assistant", answer.toString())
            messages += message("user", "$problem\nTry a different fix.")
        }
        return null
    }

    private fun ask(messages: List<Map<String, String>>, temperature: Double): JsonObject? {
        val body = mapOf(
            "model" to model,
            "messages" to messages,
            "stream" to false,
            "format" to SCHEMA,
            "keep_alive" to "10m",
            // num_predict stops small models that never close the JSON string.
            "options" to mapOf("temperature" to temperature, "num_ctx" to 4096, "num_predict" to 250),
        ) + if (canThink) mapOf("think" to false) else emptyMap() // reasoning first would take far too long
        val content = post("/api/chat", body)["message"].asJsonObject["content"].asString
        return runCatching { JsonParser.parseString(content).asJsonObject }.getOrNull() // truncated answer
    }

    private val canThink by lazy {
        post("/api/show", mapOf("model" to model))["capabilities"]?.asJsonArray?.any { it.asString == "thinking" } == true
    }

    private fun post(path: String, body: Any): JsonObject {
        val request = HttpRequest.newBuilder(URI.create(ollamaUrl.trimEnd('/') + path))
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(Gson().toJson(body)))
            .build()
        val response = try {
            HTTP.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: ConnectException) {
            throw OllamaException("Ollama isn't running at $ollamaUrl.")
        }
        if (response.statusCode() == 404) throw OllamaException("The model isn't installed. Run: ollama pull $model")
        if (response.statusCode() != 200) throw OllamaException("Ollama error: ${response.body().take(200)}")
        return JsonParser.parseString(response.body()).asJsonObject
    }

    companion object {
        private const val ATTEMPTS = 3
        private const val CONTEXT = 20
        private val HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
        private val RULES = Suggester::class.java.getResource("/zig-rules.md")!!.readText()
        private const val SYSTEM =
            "Infer what the programmer MEANT and return the corrected text for " +
                "ONLY the marked line (no line number, no marker). Keep names and intent. In 'reason', explain the " +
                "mistake in one short sentence. The rules below override what you remember.\n"
        private val SCHEMA = mapOf(
            "type" to "object",
            "properties" to mapOf("replacement" to mapOf("type" to "string"), "reason" to mapOf("type" to "string")),
            "required" to listOf("replacement", "reason"),
        )

        private fun message(role: String, content: String) = mapOf("role" to role, "content" to content)

        /** Also the cache key: a suggestion stays valid while the code around it is unchanged. */
        fun excerpt(lines: List<String>, line: Int): String =
            (maxOf(1, line - CONTEXT)..minOf(lines.size, line + CONTEXT))
                .joinToString("\n") { (if (it == line) ">> " else "   ") + lines[it - 1] }
    }
}
