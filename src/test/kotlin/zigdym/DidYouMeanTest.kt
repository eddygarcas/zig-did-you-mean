package zigdym

import com.google.gson.Gson
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Uses the real zig compiler and a scripted stand-in for Ollama. */
class DidYouMeanTest : BasePlatformTestCase() {
    private val broken = """
        pub fn main() void {
            var intro: [100]u8 = .{"0" ** intro.len};
            _ = &intro;
        }
    """.trimIndent()
    private val fixed = broken.replace(""".{"0" ** intro.len}""", "@splat('0')")

    private lateinit var ollama: HttpServer
    private val requests = AtomicInteger()
    private var replies = listOf<String>()

    override fun setUp() {
        super.setUp()
        ollama = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        ollama.createContext("/api/chat") { exchange ->
            val reply = replies[minOf(requests.getAndIncrement(), replies.lastIndex)]
            val content = Gson().toJson(mapOf("replacement" to reply, "reason" to "because"))
            val body = Gson().toJson(mapOf("message" to mapOf("content" to content))).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        ollama.createContext("/api/show") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        ollama.start()
        DidYouMeanSettings.get().loadState(DidYouMeanSettings.Values().apply {
            ollamaUrl = "http://127.0.0.1:${ollama.address.port}"
        })
    }

    override fun tearDown() {
        try {
            ollama.stop(0)
            DidYouMeanSettings.get().loadState(DidYouMeanSettings.Values())
        } finally {
            super.tearDown()
        }
    }

    private fun zig() = ZigCompiler(DidYouMeanSettings.get().findZig()!!)

    fun testStages() {
        assertEquals(Stage.PARSE, zig().check(broken).stage)
        assertEquals(Stage.AST, zig().check(broken.replace(""".{"0" ** intro.len}""", "@splat(intro.len)")).stage)
        assertEquals(Stage.TYPES, zig().check("pub fn f(a: ?u32) u32 {\n    return a;\n}\n").stage)
        assertEquals(Stage.CLEAN, zig().check(fixed).stage)
    }

    fun testErrorInsideStdIsTracedToCaller() {
        val source = "const std = @import(\"std\");\npub fn f(x: u32) void {\n    std.debug.print(\"{d}\", x);\n}\n"
        assertEquals(3, zig().check(source).errors.first().line)
    }

    fun testFixThatBreaksAnotherLineIsRejected() {
        val source = "pub fn f() u32 {\n    let x: u32 = 5;\n    return x;\n}\n"
        val before = zig().check(source)
        val bad = zig().check(source.replace("let x: u32 = 5;", "const y: u32 = 5;"))
        val good = zig().check(source.replace("let x", "const x"))
        assertTrue(zig().isFixed(before, good, 2, "    let x: u32 = 5;"))
        assertFalse(zig().isFixed(before, bad, 2, "    let x: u32 = 5;"))
    }

    fun testSuggestionAppearsAndApplies() {
        // First answer is stale Zig that no longer compiles, so it must be retried and never shown.
        replies = listOf("var intro: [100]u8 = [_]u8{'0'} ** 100;", "var intro: [100]u8 = @splat('0');")
        assertSuggested(broken, "intro.len", "var intro: [100]u8 = @splat('0');", fixed)
        assertEquals(2, requests.get())
    }

    /** With a Zig language plugin installed this is a syntax error, where IDEs skip external checks by default. */
    fun testSuggestionAppearsDespiteSyntaxErrors() {
        replies = listOf("const x: u32 = 5;")
        val source = "pub fn f() u32 {\n    let x: u32 = 5;\n    return x;\n}\n"
        assertSuggested(source, "let", "const x: u32 = 5;", source.replace("let", "const"))
    }

    private fun assertSuggested(source: String, caretAt: String, line: String, expected: String) {
        myFixture.configureByText("main.zig", source)
        val title = "Did you mean: $line"
        myFixture.doHighlighting()
        val service = project.service<DidYouMeanService>()
        PlatformTestUtil.waitWithEventsDispatching("model request never finished", {
            !service.isBusy(myFixture.file.virtualFile)
        }, 20)
        assertTrue(myFixture.doHighlighting().any { it.description?.startsWith(title) == true })

        myFixture.editor.caretModel.moveToOffset(source.indexOf(caretAt))
        myFixture.checkPreviewAndLaunchAction(myFixture.findSingleIntention(title))
        myFixture.checkResult(expected)
    }

    fun testOtherFilesAreIgnored() {
        replies = listOf("x")
        myFixture.configureByText("notes.txt", broken)
        myFixture.doHighlighting()
        Thread.sleep(1000)
        assertEquals(0, requests.get())
    }
}
