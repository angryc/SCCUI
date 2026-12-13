package config

import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MacroLimitsTest {
    private fun macro(trigger: String, press: Int, release: Int = 0) = Macro(
        trigger,
        commands = List(press) { MacroCommand("PRESS", listOf("A")) },
        onBreak = if (release > 0) OnBreak(commands = List(release) { MacroCommand("PRESS", listOf("B")) }) else null,
    )

    @Test
    fun `sizes match scas`() {
        assertEquals(7, MacroLimits.macroBytes(macro("F1", 1)))
        assertEquals(9, MacroLimits.macroBytes(macro("F1", 1, 1)))
        // two macros with 60 commands each: 253 bytes, the largest block scas accepted in tests
        assertEquals(253, MacroLimits.blockBytes(listOf(macro("F1", 60), macro("F2", 60))))
    }

    @Test
    fun `macros are split into blocks in order`() {
        val macros = (1..10).map { macro("F$it", 30) }
        val groups = MacroLimits.splitIntoBlocks(macros)
        assertEquals(macros, groups.flatten())
        assertTrue(groups.all { MacroLimits.blockBytes(it) <= MacroLimits.MAX_BLOCK_BYTES })
        assertEquals(4, groups.size) // 65 bytes each, 3 per block
    }

    @Test
    fun `problems are reported`() {
        assertEquals(emptyList(), MacroLimits.problems(macro("F1", 63, 50)))
        assertTrue(MacroLimits.problems(macro("F1", 64)).single().contains("64 commands on press"))
        assertTrue(MacroLimits.problems(macro("F1", 1, 64)).single().contains("on release"))
        assertTrue(MacroLimits.problems(macro("F1", 63, 63)).single().contains("does not fit"))
    }

    @Test
    fun `validator warns about a block that is too large`() {
        val text = "macroblock\n" + (1..2).joinToString("") { "macro F$it\n" + "PRESS A\n".repeat(61) + "endmacro\n" } + "endblock\n"
        val warnings = ConfigValidator.validate(ConfigParser.parse(text).config)
        assertTrue(warnings.any { it.contains("Split it") }, warnings.toString())
    }

    @Test
    fun `split blocks are accepted by the real scas`() {
        // Runs on Linux with the 64-bit scas from scripts/build-sctools.sh, or else the bundled 32-bit one
        // (needs libc6:i386 and libstdc++6:i386).
        val scas = Paths.get("resources/linux/x64/scas").takeIf { java.nio.file.Files.exists(it) } ?: Paths.get("resources/linux/scas")
        val ok = runCatching {
            scas.toFile().setExecutable(true)
            ProcessBuilder(scas.toString()).redirectErrorStream(true).start().apply { waitFor(10, TimeUnit.SECONDS) }.exitValue() != 127
        }.getOrDefault(false)
        org.junit.jupiter.api.Assumptions.assumeTrue(ok && System.getProperty("os.name").lowercase().contains("linux"), "scas cannot run here")

        val macros = (1..12).map { macro("F$it", 20 + it * 3, it % 3) }
        val config = Config(MacroLimits.splitIntoBlocks(macros).map { MacroBlock(it) })
        val dir = Files.createTempDirectory("scas")
        val txt = dir.resolve("c.sc"); val bin = dir.resolve("c.bin")
        Files.writeString(txt, ConfigWriter.write(config))
        val p = ProcessBuilder(scas.toString(), txt.toString(), bin.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        assertEquals(0, p.exitValue(), out)

        // and one block with everything is rejected, so the split matters
        Files.writeString(txt, ConfigWriter.write(Config(listOf(MacroBlock(macros)))))
        val p2 = ProcessBuilder(scas.toString(), txt.toString(), bin.toString()).redirectErrorStream(true).start()
        val out2 = p2.inputStream.bufferedReader().readText()
        p2.waitFor(10, TimeUnit.SECONDS)
        assertTrue(out2.contains("block too large"), out2)
    }
}
