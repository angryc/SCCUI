package window

import SCCUIApplicationState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The 64-bit scdis from thentenaar/sctools prints configs a little differently from Soarer's original
 * (no "ifset any", upper case meta names, other line order). Reading a config from the converter must
 * still give the same result in the app: whatever the app makes of either text must assemble to the
 * same binary. Runs where both the original and the 64-bit tools can run (the Linux CI build).
 */
class DisassemblerParityTest {
    private val orig = Paths.get("resources/linux")
    private val x64 = Paths.get("resources/linux/x64")

    private val text = """
        force set2
        layerblock
          FN1 1
          FN2 2
          FN1 FN2 3
        endblock
        remapblock
          CAPS_LOCK FN1
          RALT FN2
        endblock
        remapblock
          layer 1
          H LEFT
          J DOWN
        endblock
        remapblock
          layer 3
          ESC TAB
        endblock
        macroblock
          macro F1 LCTRL -RSHIFT
            CLEAR_META all
            PRESS A
            DELAY 100
          onbreak norestoremeta
            PRESS B
          endmacro
          macro 1 LCTRL LSHIFT LALT
            PUSH_META CLEAR_META LCTRL RCTRL RSHIFT
            PRESS SELECT_1
          endmacro
        endblock
        ifselect 1
        remapblock
          A B
        endblock
        ifselect any
        ifset set3
        remapblock
          Q W
        endblock
        ifset any
        remapblock
          Z Y
        endblock
    """.trimIndent() + "\n"

    private fun runs(tool: Path) = runCatching {
        tool.toFile().setExecutable(true)
        ProcessBuilder(tool.toString()).redirectErrorStream(true).start().apply { waitFor(10, TimeUnit.SECONDS) }.exitValue() != 127
    }.getOrDefault(false)

    private fun tool(tool: Path, vararg args: String) {
        val p = ProcessBuilder(listOf(tool.toString()) + args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        assertEquals(0, p.exitValue(), "$tool: $out")
    }

    /** Opens [config] in the app, as after "Read Soarer's Converter", and assembles what the app writes. */
    private fun throughApp(config: String, dir: Path, name: String): ByteArray {
        val file = dir.resolve("$name.sc")
        Files.writeString(file, config)
        val state = SCCUIWindowState(SCCUIApplicationState(), file) {}
        state.readSettings()
        state.run()
        val out = dir.resolve("$name.out.sc")
        Files.writeString(out, state.output)
        tool(orig.resolve("scas"), out.toString(), dir.resolve("$name.bin").toString())
        return Files.readAllBytes(dir.resolve("$name.bin"))
    }

    @Test
    fun `configs read with the 64-bit scdis load like ones read with the original`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            System.getProperty("os.name").lowercase().contains("linux") &&
                Files.exists(x64.resolve("scdis")) && runs(orig.resolve("scdis")) && runs(x64.resolve("scdis")),
            "needs the original and the 64-bit Linux tools"
        )
        val dir = Files.createTempDirectory("parity")
        Files.writeString(dir.resolve("in.sc"), text)
        tool(orig.resolve("scas"), dir.resolve("in.sc").toString(), dir.resolve("in.bin").toString())
        tool(orig.resolve("scdis"), dir.resolve("in.bin").toString(), dir.resolve("orig.txt").toString())
        tool(x64.resolve("scdis"), dir.resolve("in.bin").toString(), dir.resolve("x64.txt").toString())

        val viaOrig = throughApp(Files.readString(dir.resolve("orig.txt")), dir, "orig")
        val viaX64 = throughApp(Files.readString(dir.resolve("x64.txt")), dir, "x64")
        assertContentEquals(viaOrig, viaX64, "64-bit scdis through the app\n" + Files.readString(dir.resolve("x64.txt")))
    }
}
