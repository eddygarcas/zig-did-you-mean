package zigdym

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Reading what ZLS says; the private ZLS itself is tried only with `zls` on PATH. */
class ZlsTest {
    private fun json(text: String) = JsonParser.parseString(text)

    @Test
    fun theTypeInAHover() {
        assertEquals("[5]u8", Zls.hoverType(json("""{"contents": {"kind": "plaintext", "value": "const other: [5]u8 = \"hello\".*\n([5]u8)"}}""")))
        assertEquals("[100]u8", Zls.hoverType(json("""{"contents": {"kind": "markdown", "value": "```zig\nvar intern: [100]u8 = undefined\n```\n```zig\n([100]u8)\n```"}}""")))
        assertNull(Zls.hoverType(json("""{"contents": "nothing"}""")))
    }

    @Test
    fun aSignatureAndItsParameters() {
        val sig = Zls.signature(json("""{"signatures": [{"label": "fn eql(comptime T: type, a: []const T, b: []const T) bool",
            "documentation": {"kind": "plaintext", "value": "Returns true if and only if the slices have the same length."},
            "parameters": [{"label": "comptime T: type"}, {"label": [25, 37]}, {"label": "b: []const T"}], "activeParameter": 1}],
            "activeSignature": 0, "activeParameter": 1}"""))!!
        assertEquals(listOf(Zls.Param("T", "type", true), Zls.Param("a", "[]const T"), Zls.Param("b", "[]const T")), sig.params)
        assertEquals(2, sig.active)
        assertEquals("Returns true if and only if the slices have the same length.", sig.doc)
        assertNull(Zls.signature(json("null")))
    }

    @Test
    fun namesAndMembersFromCompletion() {
        val items = json("""{"items": [{"label": "word", "kind": 21, "detail": "[]const u8"}, {"label": "std", "kind": 9, "detail": "type"},
            {"label": "allocator", "kind": 2, "detail": "fn (arena: *ArenaAllocator) Allocator"}, {"label": "*", "kind": 24, "detail": "T"},
            {"label": "gpa", "kind": 5, "detail": " Allocator "}]}""")
        assertEquals(listOf(Zls.Name("word", "[]const u8", 21), Zls.Name("gpa", "Allocator", 5)), Zls.names(items))
        assertEquals(listOf("allocator", "gpa"), Zls.members(items).map { it.name })
    }

    @Test
    fun aProjectIsTheNearestFolderWithABuildFile() {
        val dir = Files.createTempDirectory("zigdym-root").toFile()
        File(dir, "build.zig").writeText("")
        val file = File(dir, "src/main.zig").apply { parentFile.mkdirs() }
        assertEquals(dir.absoluteFile, Zls.root(file))
        dir.deleteRecursively()
    }

    @Test
    fun referencesAcrossTheProject() {
        val zls = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "zls") }.firstOrNull { it.canExecute() }
        assumeTrue("no zls on PATH", zls != null)
        val dir = Files.createTempDirectory("zigdym-refs").toFile()
        try {
            // ZLS finds the other files through the build: it runs it in the background once started.
            File(dir, "build.zig").writeText("const std = @import(\"std\");\npub fn build(b: *std.Build) void {\n" +
                "    const exe = b.addExecutable(.{ .name = \"x\", .root_module = b.createModule(.{ " +
                ".root_source_file = b.path(\"main.zig\"), .target = b.graph.host }) });\n    b.installArtifact(exe);\n}\n")
            val lib = File(dir, "lib.zig").apply { writeText("pub fn twice(n: u32) u32 {\n    return n * 2;\n}\n") }
            File(dir, "main.zig").writeText("const lib = @import(\"lib.zig\");\npub fn main() void {\n    _ = lib.twice(2);\n}\n")
            ZlsClients { zls!!.path }.use { clients ->
                var refs = emptyList<Zls.Reference>()
                for (attempt in 1..40) {
                    refs = clients.references(lib, lib.readText(), 1, "pub fn ".length)!!
                    if (refs.isNotEmpty()) break
                    Thread.sleep(250)
                }
                assertTrue(refs.toString(), refs.any { it.file.name == "main.zig" && it.line == 3 })
                val info = clients.ask(lib, lib.readText(), 2, "    return n".length)!!
                assertTrue(info.names.toString(), info.names.any { it.name == "n" && it.type == "u32" })
                assertEquals("u32", info.typeOf(1, "pub fn twice(n".length))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
