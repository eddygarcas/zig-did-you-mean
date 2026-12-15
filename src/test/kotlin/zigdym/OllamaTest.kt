package zigdym

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The calls to the model servers, against a local stand-in: Ollama's API, and llama-server's. */
class OllamaTest {
    private val schema = mapOf("type" to "object", "properties" to mapOf("idea" to mapOf("type" to "string")), "required" to listOf("idea"))

    @Test
    fun chatWithOllama() {
        StubServer { path, _ ->
            if (path == "/api/show") 200 to """{"capabilities":["completion","thinking"]}"""
            else 200 to Gson().toJson(mapOf("message" to mapOf("content" to """{"idea":"nil"}""")))
        }.use { server ->
            val answer = Ollama(server.url, "qwen3:14b").chat(listOf(mapOf("role" to "user", "content" to "hi")), schema, 0.0, 40)
            assertEquals("""{"idea":"nil"}""", answer)
            assertEquals(listOf("/api/show", "/api/chat"), server.seen.map { it.first })
            val body = server.seen[1].second
            assertEquals("a model that thinks is told not to", false, body["think"])
            assertEquals("30m", body["keep_alive"])
            assertEquals(schema, body["format"])
        }
    }

    @Test
    fun chatWithLlamaServer() {
        StubServer { _, _ -> 200 to Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to """{"idea":"nil"}"""))))) }.use { server ->
            val answer = Ollama(server.url, "qwen3.6", "2h", Ollama.LLAMA_SERVER).chat(listOf(mapOf("role" to "user", "content" to "hi")), schema, 0.0, 40)
            assertEquals("""{"idea":"nil"}""", answer)
            assertEquals("no /api/show: the server's template is told not to think", listOf("/v1/chat/completions"), server.seen.map { it.first })
            val body = server.seen[0].second
            assertEquals(mapOf("type" to "json_schema", "json_schema" to mapOf("name" to "answer", "schema" to schema)), body["response_format"])
            assertEquals(mapOf("enable_thinking" to false), body["chat_template_kwargs"])
            assertEquals(40.0, body["max_tokens"])
            assertEquals(0.0, body["temperature"])
            assertEquals(false, body["stream"])
        }
    }

    @Test
    fun fillWithLlamaServer() {
        StubServer { _, _ -> 200 to """{"content":"alloc(u8, n);\nmore"}""" }.use { server ->
            assertEquals("alloc(u8, n);", Ollama(server.url, "m", api = Ollama.LLAMA_SERVER).fill("const a = allocator.", "\n", 0.0, 1))
            val (path, body) = server.seen.single()
            assertEquals("/infill", path)
            assertEquals("const a = allocator.", body["input_prefix"])
            assertEquals("\n", body["input_suffix"])
            assertEquals(32.0, body["n_predict"])
            assertEquals(listOf("\n"), body["stop"])
            assertEquals(1.0, body["seed"])
        }
    }

    @Test
    fun loadingWakesLlamaServerAndUnloadingLeavesItAlone() {
        StubServer { _, _ -> 200 to """{"choices":[]}""" }.use { server ->
            val llama = Ollama(server.url, "m", api = Ollama.LLAMA_SERVER)
            llama.load()
            llama.unload()
            val (path, body) = server.seen.single()
            assertEquals("/v1/chat/completions", path)
            assertEquals(1.0, body["max_tokens"])
            assertEquals(mapOf("enable_thinking" to false), body["chat_template_kwargs"])
        }
    }

    @Test
    fun errorsNameTheServer() {
        StubServer { _, _ -> 500 to """{"error":"boom"}""" }.use { server ->
            assertTrue(failure { Ollama(server.url, "m", api = Ollama.LLAMA_SERVER).chat(emptyList(), schema, 0.0, 1) }.startsWith("llama-server error:"))
        }
        StubServer { _, _ -> 404 to """{"error":"model not found"}""" }.use { server ->
            assertEquals("The model isn't installed. Run: ollama pull nope", failure { Ollama(server.url, "nope").chat(emptyList(), schema, 0.0, 1) })
            assertTrue("no ollama pull for llama-server",
                failure { Ollama(server.url, "m", api = Ollama.LLAMA_SERVER).chat(emptyList(), schema, 0.0, 1) }.startsWith("llama-server error:"))
        }
        assertEquals("llama-server isn't running at http://127.0.0.1:9.",
            failure { Ollama("http://127.0.0.1:9", "m", api = Ollama.LLAMA_SERVER).chat(emptyList(), schema, 0.0, 1) })
        assertEquals("Ollama isn't running at http://127.0.0.1:9.", failure { Ollama("http://127.0.0.1:9", "m").load() })
    }

    /** Opt-in, against a running llama-server: ZIGDYM_LLAMA_SERVER=http://localhost:11436 */
    @Test
    fun liveLlamaServer() {
        val url = System.getenv("ZIGDYM_LLAMA_SERVER")
        org.junit.Assume.assumeTrue("ZIGDYM_LLAMA_SERVER is not set", url != null)
        val answer = Ollama(url!!, "any", api = Ollama.LLAMA_SERVER).chat(
            listOf(mapOf("role" to "user", "content" to "Which Zig builtin fills an array with one value? Answer as JSON.")), schema, 0.0, 60)
        assertTrue(answer, com.google.gson.JsonParser.parseString(answer).asJsonObject.has("idea"))
    }

    @Test
    fun eachModelCanRunOnItsOwnServer() {
        val settings = DidYouMeanSettings()
        settings.loadState(DidYouMeanSettings.Values().apply {
            ollamaUrl = "http://a:1"
            api = Ollama.LLAMA_SERVER
            completionUrl = "http://b:2"
        })
        assertTrue(settings.ollama().isLlamaServer)
        assertEquals(false, settings.completionOllama().isLlamaServer)
        // Without a URL of its own, the small model is on the main server, and so is its API.
        settings.state.completionUrl = ""
        assertTrue(settings.completionOllama().isLlamaServer)
    }

    private fun failure(call: () -> Unit): String {
        try {
            call()
        } catch (e: OllamaException) {
            return e.message!!
        }
        fail("no error")
        error("unreachable")
    }
}
