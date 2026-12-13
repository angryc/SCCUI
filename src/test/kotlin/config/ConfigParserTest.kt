package config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConfigParserTest {

    private fun parseClean(text: String): Config {
        val result = ConfigParser.parse(text)
        assertEquals(emptyList(), result.issues, "unexpected issues")
        return result.config
    }

    /** Writing and parsing again must give the same model, and writing that again the same text. */
    private fun assertRoundTrip(text: String) {
        val first = ConfigParser.parse(text).config
        val written = ConfigWriter.write(first, "\n")
        val second = ConfigParser.parse(written)
        assertEquals(first, second.config, "model changed after write+parse:\n$written")
        assertEquals(written, ConfigWriter.write(second.config, "\n"), "text not stable")
    }

    @Test
    fun `top level commands`() {
        val config = parseClean(
            """
            force set2
            include "colemak layout.sc"
            include qwerty.sc
            ifselect 1
            ifselect any
            ifset set1 set2
            ifset any
            ifkeyboard BABA
            ifkeyboard any
            """.trimIndent()
        )
        assertEquals(
            listOf(
                Force(ScanSet.SET2),
                Include("colemak layout.sc"),
                Include("qwerty.sc"),
                IfSelect(1),
                IfSelect(null),
                IfSet(listOf(ScanSet.SET1, ScanSet.SET2)),
                IfSet(emptyList()),
                IfKeyboard("BABA"),
                IfKeyboard(null),
            ),
            config.items,
        )
    }

    @Test
    fun `remapblock with layer and comments`() {
        val config = parseClean(
            """
            # swap capslock and backspace
            remapblock
                layer 2
                # first
                CAPS_LOCK BACKSPACE
                backspace caps_lock   # lower case works too
            endblock
            """.trimIndent()
        )
        val block = config.items.single() as RemapBlock
        assertEquals(listOf("swap capslock and backspace"), block.comments)
        assertEquals(2, block.layer)
        assertEquals(
            listOf(
                Remap("CAPS_LOCK", "BACKSPACE", comments = listOf("first")),
                Remap("BACKSPACE", "CAPS_LOCK", comment = "lower case works too"),
            ),
            block.remaps,
        )
    }

    @Test
    fun `layerblock`() {
        val block = parseClean(
            """
            layerblock
                FN1 1
                FN2 1
                FN1 FN2 2
            endblock
            """.trimIndent()
        ).items.single() as LayerBlock
        assertEquals(
            listOf(LayerEntry(listOf("FN1"), 1), LayerEntry(listOf("FN2"), 1), LayerEntry(listOf("FN1", "FN2"), 2)),
            block.entries,
        )
    }

    @Test
    fun `macro from the documentation`() {
        val block = parseClean(
            """
            macroblock
              macro SCROLL_LOCK LSHIFT LCTRL -ALT
                PUSH_META CLEAR_META all    # save and clear all metas
                PRESS p                     # press some keys...
                PRESS i
                PRESS N                     # case is ignored - this results in lowercase 'n'
                SET_META lshift             # you have to set modifiers yourself
                PRESS g                     # results in a capital 'G', since shift is set
                POP_ALL_META                # restore metas that were active before
              endmacro
            endblock
            """.trimIndent()
        ).items.single() as MacroBlock
        val macro = block.macros.single()
        assertEquals("SCROLL_LOCK", macro.trigger)
        assertEquals(
            listOf(MetaMatch(Meta.SHIFT, Side.LEFT), MetaMatch(Meta.CTRL, Side.LEFT), MetaMatch(Meta.ALT, Side.ANY, pressed = false)),
            macro.metas,
        )
        assertEquals(7, macro.commands.size)
        assertEquals(MacroCommand("PUSH_META", listOf("CLEAR_META", "all"), comment = "save and clear all metas"), macro.commands[0])
        assertEquals(MacroCommandType.POP_ALL_META, macro.commands.last().type)
        assertEquals(null, macro.onBreak)
    }

    @Test
    fun `onbreak section`() {
        val macro = (parseClean(
            """
            macroblock
              macro F13 -shift
                MAKE LCTRL
                DELAY 50
                # release on key up
              onbreak norestoremeta
                BREAK LCTRL
                BOOT
              endmacro
            endblock
            """.trimIndent()
        ).items.single() as MacroBlock).macros.single()
        assertEquals(listOf(MetaMatch(Meta.SHIFT, Side.ANY, pressed = false)), macro.metas)
        assertEquals(listOf("MAKE", "DELAY"), macro.commands.map { it.name })
        assertEquals(OnBreak(true, listOf(MacroCommand("BREAK", listOf("LCTRL")), MacroCommand("BOOT")), comments = listOf("release on key up")), macro.onBreak)
    }

    @Test
    fun `meta parsing`() {
        assertEquals(MetaMatch(Meta.CTRL, Side.RIGHT), ConfigParser.parseMeta("rcontrol"))
        assertEquals(MetaMatch(Meta.GUI, Side.LEFT, false), ConfigParser.parseMeta("-LGUI"))
        assertEquals(MetaMatch(Meta.SHIFT), ConfigParser.parseMeta("Shift"))
        assertEquals(null, ConfigParser.parseMeta("FOO"))
    }

    @Test
    fun `config as written by SCCUI 1_0`() {
        // Old output: CRLF, "layer 0" inside every remapblock, macro name as trailing comment.
        val text = "layerblock \r\n   FN1 1\r\n  endblock\r\n\r\nremapblock \r\nlayer 0\r\n  CAPS_LOCK FN1\r\nendblock\r\n\r\n" +
            "remapblock \r\nlayer 1\r\n  H LEFT\r\nendblock\r\n\r\n" +
            "macroblock\r\nmacro F1 LCTRL #Test macro\r\n  CLEAR_META all \r\n  PRESS A\r\nendmacro\r\nendblock"
        val config = parseClean(text)
        val remaps = config.itemsOf<RemapBlock>()
        assertEquals(listOf(0, 1), remaps.map { it.layer })
        val macro = config.itemsOf<MacroBlock>().single().macros.single()
        assertEquals("Test macro", macro.comment)
        assertEquals(listOf("CLEAR_META", "PRESS"), macro.commands.map { it.name })
        assertRoundTrip(text)
    }

    @Test
    fun `round trip keeps everything`() {
        assertRoundTrip(
            """
            # Header comment

            # Attached to force
            force set2   # trailing
            ifselect 1
            include "colemak.sc"
            ifselect any
            remapblock
              SCROLL_LOCK SELECT_1
              # before end
            endblock

            layerblock
              FN1 FN2 3
            endblock
            macroblock
              # first macro
              macro A ctrl
                PRESS B
              onbreak
                PRESS C
                # end of onbreak
              endmacro
              # end of block
            endblock
            # final words
            """.trimIndent()
        )
    }

    @Test
    fun `bad input is reported but kept`() {
        val result = ConfigParser.parse(
            """
            frobnicate 1
            ifselect 9
            remapblock
              A
              NOT_A_KEY B
            endblock
            layerblock
              FN9 1
            endblock
            macroblock
              PRESS A
              macro B HYPER
                FOO
                DELAY soon
            endblock
            remapblock
              A B
            """.trimIndent()
        )
        val lines = result.issues.map { it.line }
        assertEquals(listOf(1, 2, 4, 5, 8, 11, 12, 13, 14, 15, 16), lines, result.issues.joinToString("\n"))
        assertEquals(listOf(Unparsed("frobnicate 1"), Unparsed("ifselect 9")), result.config.itemsOf<Unparsed>())
        // The last remapblock still gets its entry although endblock is missing.
        assertEquals(Remap("A", "B"), result.config.itemsOf<RemapBlock>().last().remaps.single())
        assertTrue(ConfigWriter.write(result.config).contains("frobnicate 1"))
    }

    @Test
    fun `writer output`() {
        val config = Config(
            listOf(
                IfSelect(2, comments = listOf("Gaming")),
                RemapBlock(1, listOf(Remap("A", "B", comment = "x"))),
                MacroBlock(listOf(Macro("F1", listOf(MetaMatch(Meta.ALT, Side.RIGHT, false)), listOf(MacroCommand("DELAY", listOf("10")))))),
            )
        )
        assertEquals(
            """
            # Gaming
            ifselect 2
            remapblock
              layer 1
              A B  # x
            endblock
            macroblock
              macro F1 -RALT
                DELAY 10
              endmacro
            endblock

            """.trimIndent(),
            ConfigWriter.write(config, "\n"),
        )
    }

    @Test
    fun `meta aliases printed by scdis become names scas accepts`() {
        val text = "macroblock\nmacro F1\n  CLEAR_META lcontrol rcontrol lwin\n  PUSH_META SET_META control\nendmacro\nendblock\n"
        val result = ConfigParser.parse(text)
        assertEquals(emptyList(), result.issues)
        val commands = result.config.items.filterIsInstance<MacroBlock>().single().macros.single().commands
        assertEquals(listOf("lctrl", "rctrl", "lgui"), commands[0].args)
        assertEquals(listOf("SET_META", "ctrl"), commands[1].args)
    }
}
