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

    private val native: Path = tools.resolve("x64")

    private fun sut(timeout: Long = 10) = ConverterTools(tools, work, timeout, isWindows = false, nativeDir = native, usb = null)

    private fun nativeScript(name: String, body: String) {
        Files.createDirectories(native)
        val f = native.resolve(name)
        Files.writeString(f, "#!/bin/sh\n$body\n")
        f.toFile().setExecutable(true)
    }

    @Test
    fun `assemble writes the binary without scas`() = runBlocking {
        val bin = sut().assemble("remapblock\nA B\nendblock\n")
        assertEquals("53 43 01 01 00 00 06 01 00 01 04 05", Files.readAllBytes(bin).joinToString(" ") { "%02x".format(it) })
        val e = assertFailsWith<ConverterToolException> { sut().assemble("remapblock\nA NO_SUCH_KEY\nendblock\n") }
        assertTrue(e.message!!.contains("NO_SUCH_KEY"), e.message)
    }

    @Test
    fun `failing tool reports its output`() = runBlocking {
        script("scwr", "echo 'error: device not ready'; exit 1")
        val e = assertFailsWith<ConverterToolException> { sut().write(work.resolve("x.scb")) }
        assertTrue(e.message!!.contains("device not ready"), e.message)
        assertEquals(1, e.run?.exitCode)
    }

    /** Shell command that writes the binary of "remapblock / A B / endblock" to the file in $1 or $2. */
    private fun writeBinary(arg: String) = "printf 'SC\\001\\001\\000\\000\\006\\001\\000\\001\\004\\005' > \"$arg\""

    @Test
    fun `read runs scrd and disassembles`() = runBlocking {
        script("scrd", writeBinary("$1"))
        assertEquals("remapblock\n  layer 0\n  A B\nendblock\n", sut().read())
    }

    @Test
    fun `unreadable data from the converter is an error`() = runBlocking {
        script("scrd", "echo garbage > \"$1\"")
        assertFailsWith<ConverterToolException> { sut().read() }
        Unit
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

    @Test
    fun `64-bit sctool is used for reading and writing when present`() = runBlocking {
        script("scrd", "exit 1")
        script("scwr", "exit 1")
        nativeScript("sctool", """
            case "$1" in
              read) ${writeBinary("$2")}; echo "Writing to '$2'" ;;
              write) echo "Device ready"; echo "Transfer complete" ;;
            esac
        """.trimIndent())
        val tools = sut()
        assertEquals("remapblock\n  layer 0\n  A B\nendblock\n", tools.read())
        assertTrue(tools.write(work.resolve("x.scb")).output.contains("Transfer complete"))
        assertEquals("sctool (64-bit)", tools.toolsName)
    }

    @Test
    fun `sctool without a converter is an error although it exits with 0`() = runBlocking {
        nativeScript("sctool", "echo 'No devices found.' >&2")
        val e = assertFailsWith<ConverterToolException> { sut().info() }
        assertTrue(e.message!!.contains("no converter found"), e.message)
        val w = assertFailsWith<ConverterToolException> { sut().write(work.resolve("x.scb")) }
        assertTrue(w.message!!.contains("no converter found"), w.message)
    }

    @Test
    fun `falls back to the original tools when sctool cannot load`() = runBlocking {
        nativeScript("sctool", "echo 'error while loading shared libraries: libhidapi-libusb.so.0'; exit 127")
        script("scinfo", "echo original")
        val tools = sut()
        assertEquals("original", tools.info().output)
        assertEquals("Soarer's tools", tools.toolsName)
    }

    @Test
    fun `usb is used first and the tools only when it cannot open the converter`() = runBlocking {
        val converter = FakeConverter()
        val viaUsb = ConverterTools(tools, work, 10, isWindows = false, nativeDir = native, usb = { converter })
        viaUsb.write(viaUsb.assemble("remapblock\nA B\nendblock\n"))
        assertEquals("remapblock\n  layer 0\n  A B\nendblock\n", viaUsb.read())
        assertTrue(viaUsb.info().output.contains("EEPROM Size: 1024 bytes"))
        assertEquals("USB (built in)", viaUsb.toolsName)

        script("scinfo", "echo from scinfo")
        val noUsb = ConverterTools(tools, work, 10, isWindows = false, nativeDir = native, usb = { throw ConverterException("No converter found. Is it connected?") })
        assertEquals("from scinfo", noUsb.info().output)
        script("scinfo", "echo broken; exit 1")
        val e = assertFailsWith<ConverterToolException> { noUsb.info() }
        assertTrue(e.message!!.startsWith("No converter found"), e.message)
    }
}
