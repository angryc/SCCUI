package config

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Shared by the tests that compare with Soarer's original 32-bit scas, where it can run (Linux with i386 libraries). */
object OriginalScas {
    private val scas: Path = Paths.get("resources/linux/scas")

    val available: Boolean by lazy {
        System.getProperty("os.name").lowercase().contains("linux") && runCatching {
            scas.toFile().setExecutable(true)
            ProcessBuilder(scas.toString()).redirectErrorStream(true).start().apply { waitFor(10, TimeUnit.SECONDS) }.exitValue() != 127
        }.getOrDefault(false)
    }

    fun assume() = org.junit.jupiter.api.Assumptions.assumeTrue(available, "the original scas cannot run here")

    private val dir: Path by lazy { Files.createTempDirectory("scas") }

    /** The original's binary for [text], or null with its error message. */
    fun assemble(text: String): Pair<ByteArray?, String> {
        val txt = dir.resolve("c.sc"); val bin = dir.resolve("c.bin")
        Files.writeString(txt, text)
        Files.deleteIfExists(bin)
        val p = ProcessBuilder(scas.toString(), txt.toString(), bin.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        return (if (p.exitValue() == 0 && Files.exists(bin)) Files.readAllBytes(bin) else null) to out
    }
}

/** Makes random configs from the model, for comparing with the original tools. */
class RandomConfigs(seed: Int) {
    private val rnd = Random(seed)
    private val keys = HidCodes.codes.map { it.name }

    private fun key() = keys.random(rnd)
    private fun <T> some(max: Int, f: () -> T) = List(rnd.nextInt(max + 1)) { f() }

    private fun metaMatch() = MetaMatch(Meta.entries.random(rnd), Side.entries.random(rnd), rnd.nextInt(4) != 0)

    private fun metaArgs(): List<String> =
        if (rnd.nextInt(8) == 0) listOf("all")
        else List(rnd.nextInt(1, 4)) { listOf("lctrl", "lshift", "lalt", "lgui", "rctrl", "rshift", "ralt", "rgui", "ctrl", "shift", "alt", "gui").random(rnd) }

    private fun command(allowPush: Boolean = true): MacroCommand {
        val type = MacroCommandType.entries.filter { allowPush || it != MacroCommandType.PUSH_META }.random(rnd)
        return when (type.argKind) {
            ArgKind.NONE -> MacroCommand(type.name)
            ArgKind.HID -> MacroCommand(type.name, listOf(key()))
            ArgKind.METAS -> MacroCommand(type.name, metaArgs())
            ArgKind.MILLISECONDS -> MacroCommand(type.name, listOf(rnd.nextInt(256).toString()))
            ArgKind.COMMAND -> command(allowPush = false).let { MacroCommand(type.name, listOf(it.name) + it.args) }
        }
    }

    private fun macro() = Macro(
        key(), some(3, ::metaMatch), some(6) { command() },
        if (rnd.nextBoolean()) OnBreak(rnd.nextBoolean(), some(4) { command() }) else null,
    )

    private fun block(): ConfigItem = when (rnd.nextInt(3)) {
        0 -> LayerBlock(some(4) { LayerEntry((1..8).shuffled(rnd).take(rnd.nextInt(1, 3)).map { "FN$it" }, rnd.nextInt(1, 9)) })
        1 -> RemapBlock(if (rnd.nextBoolean()) null else rnd.nextInt(0, 9), some(12) { Remap(key(), key()) })
        else -> MacroBlock(some(4, ::macro))
    }

    private fun condition(): ConfigItem = when (rnd.nextInt(3)) {
        0 -> IfSelect(if (rnd.nextBoolean()) null else rnd.nextInt(1, 8))
        1 -> IfSet(ScanSet.entries.filter { rnd.nextBoolean() })
        else -> IfKeyboard(if (rnd.nextBoolean()) null else "%X".format(rnd.nextInt(1, 0xFFFF)))
    }

    fun next(): Config {
        val items = mutableListOf<ConfigItem>()
        if (rnd.nextInt(3) == 0) items.add(Force(ScanSet.entries.random(rnd)))
        repeat(rnd.nextInt(1, 8)) {
            repeat(rnd.nextInt(3)) { items.add(condition()) }
            items.add(block())
        }
        return Config(items)
    }
}

class AssemblerTest {

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02x".format(it) } ?: "null"

    private fun assertSameAsOriginal(text: String) {
        val (expected, message) = OriginalScas.assemble(text)
        if (expected == null) {
            assertFailsWith<AssemblerException>("the original rejects this ($message):\n$text") { Assembler.assemble(text) }
        } else {
            val actual = runCatching { Assembler.assemble(text) }.getOrElse { throw AssertionError("${it.message}\n$text", it) }
            assertEquals(hex(expected), hex(actual), text)
        }
    }

    @Test
    fun `header and a simple remap`() {
        val bin = Assembler.assemble("remapblock\nA B\nendblock\n")
        assertContentEquals(byteArrayOf(0x53, 0x43, 1, 1, 0, 0, 6, 1, 0, 1, 4, 5), bin)
    }

    @Test
    fun `macro metas are encoded like scas does`() {
        // desired / matched bytes measured with scas v1.10
        fun metas(trigger: String): String = hex(Assembler.assemble("macroblock\nmacro A $trigger\nendmacro\nendblock\n").copyOfRange(10, 12))
        assertEquals("01 21", metas("LCTRL -RSHIFT"))
        assertEquals("11 01", metas("CTRL"))
        assertEquals("00 11", metas("-CTRL"))
        assertEquals("20 02", metas("SHIFT -LSHIFT"))
        assertEquals("22 02", metas("-LSHIFT SHIFT"))
    }

    @Test
    fun `errors like scas`() {
        assertFailsWith<AssemblerException> { Assembler.assemble("macroblock\nmacro A\nDELAY 256\nendmacro\nendblock\n") }
        assertFailsWith<AssemblerException> { Assembler.assemble("macroblock\nmacro A\nPUSH_META\nendmacro\nendblock\n") }
        assertFailsWith<AssemblerException> { Assembler.assemble("ifselect 0\nremapblock\nA B\nendblock\n") }
        assertFailsWith<AssemblerException> { Assembler.assemble("include other.sc\n") }
        val big = "macroblock\n" + (1..2).joinToString("") { "macro F$it\n" + "PRESS A\n".repeat(61) + "endmacro\n" } + "endblock\n"
        assertTrue(assertFailsWith<AssemblerException> { Assembler.assemble(big) }.message!!.contains("block too large"))
    }

    @Test
    fun `includes are read from the include folder`() {
        val dir = Files.createTempDirectory("inc")
        Files.writeString(dir.resolve("other.sc"), "remapblock\nA B\nendblock\n")
        assertContentEquals(Assembler.assemble("remapblock\nA B\nendblock\n"), Assembler.assemble("include other.sc\n", dir))
    }

    @Test
    fun `every key name gives the same code as the original`() {
        OriginalScas.assume()
        for (chunk in HidCodes.all.filter { it.code != null }.chunked(100)) {
            assertSameAsOriginal("remapblock\n" + chunk.joinToString("") { "A ${it.name}\n" } + "endblock\n")
        }
    }

    @Test
    fun `hand written configs give the same bytes as the original`() {
        OriginalScas.assume()
        listOf(
            "force set3\nremapblock\nlayer 8\nA B\nendblock\nremapblock\nC D\nendblock\n",
            "ifset set3\nremapblock\nA B\nendblock\nifset set1 set2ext\nremapblock\nA B\nendblock\nifset any\nremapblock\nA B\nendblock\n",
            "ifselect 3\nifkeyboard 1234\nremapblock\nA B\nendblock\nifkeyboard any\nifselect any\nremapblock\nA B\nendblock\n",
            "layerblock\nFN1 1\nFN1 FN3 7\nFN8 8\nendblock\n",
            "remapblock\na b # comment\nendblock\n",
            "macroblock\nmacro A LCTRL -RSHIFT\nPRESS B\nonbreak\nPRESS C\nendmacro\nmacro B lctrl\nonbreak norestoremeta\nendmacro\nendblock\n",
            "macroblock\nmacro A\nNOP\nMAKE B\nBREAK B\nASSIGN_META LCTRL RGUI\nSET_META ctrl\nCLEAR_META all\nTOGGLE_META shift\nPOP_META\n" +
                "POP_ALL_META\nDELAY 255\nCLEAR_ALL\nBOOT\nPUSH_META SET_META lalt\nPUSH_META PRESS A\nPUSH_META DELAY 5\nPUSH_META NOP\nendmacro\nendblock\n",
            "macroblock\nmacro A\nDELAY 256\nendmacro\nendblock\n",
            "macroblock\nmacro A\nPUSH_META\nendmacro\nendblock\n",
            "macroblock\nendblock\nlayerblock\nendblock\n",
            "macroblock\nmacro F1\n" + "PRESS A\n".repeat(63) + "endmacro\nendblock\n",
            "macroblock\nmacro F1\n" + "PRESS A\n".repeat(64) + "endmacro\nendblock\n",
            "macroblock\n" + (1..2).joinToString("") { "macro F$it\n" + "PRESS A\n".repeat(61) + "endmacro\n" } + "endblock\n",
            "ifset set2\nifkeyboard ab\nmacroblock\n" + (1..4).joinToString("") { "macro F$it\n" + "PRESS A\n".repeat(30) + "endmacro\n" } + "endblock\n",
        ).forEach(::assertSameAsOriginal)
    }

    @Test
    fun `random configs give the same bytes as the original`() {
        OriginalScas.assume()
        val configs = RandomConfigs(1)
        repeat(300) { assertSameAsOriginal(ConfigWriter.write(configs.next())) }
    }
}
