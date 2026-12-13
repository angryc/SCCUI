package converter

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Uses small shell scripts in place of the real tools (Linux/macOS only). */
class ConverterToolsTest {
    init {
        org.junit.jupiter.api.Assumptions.assumeFalse(
            System.getProperty("os.name").lowercase().contains("win"), "uses shell scripts"
        )
    }

    private val tools: Path = Files.createTempDirectory("tools")
    private val work: Path = Files.createTempDirectory("work")

    private fun script(name: String, body: String) {
        val f = tools.resolve(name)
        Files.writeString(f, "#!/bin/sh\n$body\n")
        f.toFile().setExecutable(true)
    }

    private fun sut(timeout: Long = 10) = ConverterTools(tools, work, timeout, isWindows = false)

    @Test
    fun `assemble waits for scas and returns the binary`() = runBlocking {
        script("scas", "sleep 1; cp \"$1\" \"$2\"; echo assembled")
        val bin = sut().assemble("remapblock\nA B\nendblock\n")
        assertEquals("remapblock\nA B\nendblock\n", Files.readString(bin))
    }

    @Test
    fun `failing tool reports its output`() = runBlocking {
        script("scas", "echo 'error: line 3: unknown code'; exit 1")
        val e = assertFailsWith<ConverterToolException> { sut().assemble("x") }
        assertTrue(e.message!!.contains("unknown code"), e.message)
        assertEquals(1, e.run?.exitCode)
    }

    @Test
    fun `read runs scrd then scdis`() = runBlocking {
        script("scrd", "echo bin > \"$1\"")
        script("scdis", "echo 'remapblock' > \"$2\"; echo 'endblock' >> \"$2\"")
        assertEquals("remapblock\nendblock\n", sut().read())
    }

    @Test
    fun `missing tool and timeout are errors`() = runBlocking {
        assertFailsWith<ConverterToolException> { sut().info() }
        script("scinfo", "sleep 5")
        val e = assertFailsWith<ConverterToolException> { sut(timeout = 1).info() }
        assertTrue(e.message!!.contains("did not finish"))
    }

    @Test
    fun `tool without executable bit in a read-only folder is copied and run`() = runBlocking {
        script("scinfo", "echo hello")
        val f = tools.resolve("scinfo").toFile()
        f.setExecutable(false)
        tools.toFile().setWritable(false)
        try {
            // root can chmod anything; the copy path is what matters for normal users
            assertEquals("hello", sut().info().output)
        } finally {
            tools.toFile().setWritable(true)
        }
    }

    @Test
    fun `settings size excludes the binary header`() = runBlocking {
        val bin = Files.createTempFile("cfg", ".scb")
        Files.write(bin, ByteArray(139))
        assertEquals(137L, sut().settingsSize(bin))
    }
}
