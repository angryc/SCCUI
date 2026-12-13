package window

import SCCUIApplicationState
import config.ConfigParser
import config.IfSelect
import config.Include
import config.MacroBlock
import config.RemapBlock
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opening a config in the UI and writing it out again must not lose anything. */
class WindowStateConfigTest {

    private val text = """
        # my config
        force set2

        layerblock
          FN1 1
        endblock
        remapblock
          CAPS_LOCK FN1
          LANG_4 ESC
        endblock
        remapblock
          layer 1
          H LEFT
        endblock
        macroblock
          macro F1 LCTRL  # Simple
            CLEAR_META all
            PRESS A
          endmacro
          macro F2
            PRESS B
            DELAY 100
          endmacro
        endblock
        ifselect 1
        include "colemak.sc"
        remapblock
          A B
        endblock
        ifselect any
    """.trimIndent()

    private fun open(keyboard: Int): SCCUIWindowState {
        val file = Files.createTempFile("cfg", ".sc")
        Files.writeString(file, text)
        val state = SCCUIWindowState(SCCUIApplicationState(), file) {}
        state.readSettings()
        if (keyboard != 0) {
            state.keyboard = keyboard
            state.initKeyboard(keyboard)
        }
        state.run()
        return state
    }

    @Test
    fun `nothing is lost with and without a keyboard`() {
        for (keyboard in listOf(0, 4)) {
            val state = open(keyboard)
            val out = ConfigParser.parse(state.output)
            assertEquals(emptyList(), out.issues, state.output)
            val items = out.config.items
            val remaps = out.config.itemsOf<RemapBlock>()
            assertTrue(remaps.any { b -> b.layer == null && b.remaps.map { it.from to it.to }.containsAll(listOf("CAPS_LOCK" to "FN1", "LANG_4" to "ESC")) }, state.output)
            assertTrue(remaps.any { b -> b.layer == 1 && b.remaps.single().to == "LEFT" }, state.output)
            val macros = out.config.itemsOf<MacroBlock>().single().macros
            assertEquals(listOf("F1", "F2"), macros.map { it.trigger })
            assertEquals("Simple", macros[0].comment)
            assertEquals(listOf("PRESS", "DELAY"), macros[1].commands.map { it.name })
            // conditional part stays at the end, in order
            val tail = items.dropWhile { it !is IfSelect }
            assertEquals(IfSelect(1), tail[0])
            assertEquals(Include("colemak.sc"), tail[1])
            assertTrue(tail[2] is RemapBlock)
            assertEquals(IfSelect(null), tail[3])
            assertTrue(state.output.startsWith("# my config\r\nforce set2\r\n"), state.output)
            assertEquals(false, state.isChanged)
        }
    }

    @Test
    fun `switching keyboard keeps the mappings`() {
        val state = open(4)
        val before = state.output
        state.keyboard = 3
        state.initKeyboard(3)
        assertEquals(ConfigParser.parse(before).config.itemsOf<RemapBlock>().flatMap { it.remaps }.toSet(),
            ConfigParser.parse(state.output).config.itemsOf<RemapBlock>().flatMap { it.remaps }.toSet())
    }
}
