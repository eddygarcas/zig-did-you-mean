package zigdym

import com.google.gson.Gson
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections

/** A local HTTP server standing in for Ollama or llama-server: [reply] gives the status and body for a path and request. */
class StubServer(private val reply: (path: String, body: Map<*, *>) -> Pair<Int, String>) : AutoCloseable {
    /** Each request: its path and its JSON body. */
    val seen: MutableList<Pair<String, Map<*, *>>> = Collections.synchronizedList(mutableListOf())
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = Gson().fromJson(exchange.requestBody.reader().readText(), Map::class.java) ?: emptyMap<Any, Any>()
            seen += path to body
            val (status, text) = reply(path, body)
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
}
