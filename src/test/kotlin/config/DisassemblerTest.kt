package config

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DisassemblerTest {

    private fun roundTrip(text: String) {
        val bin = Assembler.assemble(text)
        val back = Disassembler.disassembleToText(bin)
        assertContentEquals(bin, Assembler.assemble(back), back)
    }

    @Test
    fun `conditions are written whenever they change`() {
        val text = "ifset set3\nremapblock\nQ W\nendblock\nifset any\nremapblock\nZ Y\nendblock\n"
        val back = Disassembler.disassembleToText(Assembler.assemble(text))
        assertEquals("ifset set3\nremapblock\n  layer 0\n  Q W\nendblock\nifset any\nremapblock\n  layer 0\n  Z Y\nendblock\n", back)
    }

    @Test
    fun `macros and metas round trip`() {
        roundTrip(
            "force set2\nmacroblock\nmacro A LCTRL -RSHIFT\nPRESS B\nonbreak\nPRESS C\nendmacro\nmacro B lctrl\nonbreak norestoremeta\nendmacro\n" +
                "macro C SHIFT -LSHIFT\nPUSH_META CLEAR_META lctrl rctrl rshift\nendmacro\nmacro D -CTRL -SHIFT -ALT -GUI\nSET_META all\nendmacro\nendblock\n"
        )
    }

    @Test
    fun `random configs round trip`() {
        val configs = RandomConfigs(2)
        repeat(500) { roundTrip(ConfigWriter.write(configs.next())) }
    }

    @Test
    fun `configs from the original scas round trip`() {
        OriginalScas.assume()
        val configs = RandomConfigs(3)
        repeat(200) {
            val (bin, _) = OriginalScas.assemble(ConfigWriter.write(configs.next()))
            if (bin != null) assertContentEquals(bin, Assembler.assemble(Disassembler.disassembleToText(bin)))
        }
    }

    @Test
    fun `broken data is an error`() {
        assertFailsWith<DisassemblerException> { Disassembler.disassemble(byteArrayOf(1, 2, 3)) }
        assertFailsWith<DisassemblerException> { Disassembler.disassemble(byteArrayOf(0x53, 0x43, 1, 1, 0, 0, 9, 1, 0)) }
    }
}
