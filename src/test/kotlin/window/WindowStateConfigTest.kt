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

class WindowStateScopeTest {
    private val text = """
        remapblock
          SCROLL_LOCK SELECT_1
        endblock
        macroblock
          macro F3 -SHIFT
            MAKE LCTRL
            DELAY 20
          onbreak norestoremeta
            BREAK LCTRL
          endmacro
        endblock
        ifselect 1
        remapblock
          A B
        endblock
        ifselect any
    """.trimIndent()

    private fun open(): SCCUIWindowState {
        val file = Files.createTempFile("cfg", ".sc")
        Files.writeString(file, text)
        val state = SCCUIWindowState(SCCUIApplicationState(), file) {}
        state.readSettings()
        state.keyboard = 4
        state.initKeyboard(4)
        state.run()
        return state
    }

    private fun mapKey(state: SCCUIWindowState, name: String, to: String) {
        val r = state.rows.indexOfFirst { row -> row.any { it.name == name } }
        state.rowTemp = r
        state.columnTemp = state.rows[r].indexOfFirst { it.name == name }
        state.mapToTemp = to
        state.applyMapToButtonPressed()
    }

    @Test
    fun `macro with onbreak survives the UI unchanged`() {
        val state = open()
        val macro = ConfigParser.parse(state.output).config.itemsOf<MacroBlock>().single().macros.single()
        assertEquals(listOf("MAKE", "DELAY"), macro.commands.map { it.name })
        assertEquals(true, macro.onBreak?.noRestoreMeta)
        assertEquals(listOf("BREAK"), macro.onBreak?.commands?.map { it.name })
    }

    @Test
    fun `editing an existing select section`() {
        val state = open()
        state.selectScopeClicked(1)
        // The UI shows the section's remap A -> B
        val a = state.rows.flatten().first { it.name == "A" }
        assertEquals("B", a.mapTo[0])
        mapKey(state, "C", "D")
        state.selectScopeClicked(null)
        val config = ConfigParser.parse(state.output).config
        val sectionBlocks = config.items.dropWhile { it != IfSelect(1) }.takeWhile { it != IfSelect(null) }.filterIsInstance<RemapBlock>()
        assertEquals(setOf("A" to "B", "C" to "D"), sectionBlocks.flatMap { it.remaps }.map { it.from to it.to }.toSet())
        // base config still has SCROLL_LOCK -> SELECT_1 and no A -> B
        val base = config.items.takeWhile { it !is IfSelect }.filterIsInstance<RemapBlock>().flatMap { it.remaps }
        assertEquals(listOf("SCROLL_LOCK" to "SELECT_1"), base.map { it.from to it.to })
        assertTrue(state.isChanged)
    }

    @Test
    fun `new select section is appended`() {
        val state = open()
        state.selectScopeClicked(3)
        mapKey(state, "Q", "W")
        val items = ConfigParser.parse(state.output).config.items
        val i = items.indexOf(IfSelect(3))
        assertTrue(i > 0, state.output)
        assertEquals("Q" to "W", (items[i + 1] as RemapBlock).remaps.single().let { it.from to it.to })
        assertEquals(IfSelect(null), items[i + 2])
    }

    @Test
    fun `force set can be chosen and removed`() {
        val state = open()
        state.forceSetChosen(config.ScanSet.SET3)
        assertTrue(state.output.startsWith("force set3\r\n"), state.output)
        state.forceSetChosen(null)
        assertTrue(!state.output.contains("force"), state.output)
    }

    @Test
    fun `config text can be applied`() {
        val state = open()
        state.openConfigText()
        state.configTextDraft = state.configTextDraft.replace("SCROLL_LOCK SELECT_1", "SCROLL_LOCK SELECT_1\r\n  ESC GRAVE")
        state.applyConfigText()
        assertTrue(state.output.contains("ESC GRAVE"), state.output)
        assertTrue(state.isChanged)
    }
}

class WindowStateRedrawTest {
    @Test
    fun `loading a config signals a redraw`() {
        val file = Files.createTempFile("cfg", ".sc")
        Files.writeString(file, "remapblock\n  A B\nendblock\n")
        val state = SCCUIWindowState(SCCUIApplicationState(), file) {}
        state.readSettings()
        state.keyboard = 4
        state.initKeyboard(4)
        val before = state.configVersion
        state.run()
        assertTrue(state.configVersion > before)
        assertEquals("B", state.rows.flatten().first { it.name == "A" }.mapTo[0])
    }

    @Test
    fun `force set is read from the config`() {
        val file = Files.createTempFile("cfg", ".sc")
        Files.writeString(file, "force set2\nremapblock\n  A B\nendblock\n")
        val state = SCCUIWindowState(SCCUIApplicationState(), file) {}
        state.readSettings()
        state.run()
        assertEquals(config.ScanSet.SET2, state.forceSet)
    }
}
