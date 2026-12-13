package config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConfigValidatorTest {
    private fun warnings(text: String) = ConfigValidator.validate(ConfigParser.parse(text.trimIndent()).config)

    @Test
    fun `clean config has no warnings`() {
        assertEquals(
            emptyList(),
            warnings(
                """
                layerblock
                  FN1 1
                endblock
                remapblock
                  CAPS_LOCK FN1
                  SCROLL_LOCK SELECT_1
                endblock
                remapblock
                  layer 1
                  H LEFT
                endblock
                macroblock
                  macro F1 LSHIFT LCTRL
                    PRESS A
                  endmacro
                  macro F1 LSHIFT
                    PRESS B
                  endmacro
                endblock
                ifselect 1
                remapblock
                  A B
                endblock
                """
            )
        )
    }

    @Test
    fun `finds likely mistakes`() {
        val w = warnings(
            """
            layerblock
              FN2 1
            endblock
            remapblock
              layer 3
              A B
              A C
            endblock
            remapblock
              F12 SELECT_2
            endblock
            macroblock
              macro F1 LSHIFT
                PRESS B
              endmacro
              macro F1 LSHIFT LCTRL
                PRESS A
              endmacro
            endblock
            ifselect 4
            """
        )
        assertEquals(6, w.size, w.joinToString("\n"))
        listOf("FN2 selects", "Layer 3", "A is remapped", "never runs", "SELECT_2 is used", "ifselect 4").forEach { part ->
            assertTrue(w.any { it.contains(part) }, "missing '$part' in $w")
        }
    }

    @Test
    fun `include disables checks that depend on other files`() {
        assertEquals(emptyList(), warnings("include more.sc\nlayerblock\n  FN1 1\nendblock"))
    }
}
