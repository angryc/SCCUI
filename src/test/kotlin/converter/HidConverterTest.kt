package converter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Runs on every CI system: hidapi must load there, and without a converter attached open() says so. */
class HidConverterTest {
    @Test
    fun `hidapi loads and no converter is found`() {
        val e = assertFailsWith<ConverterException> { HidConverter.open() }
        assertEquals("No converter found. Is it connected?", e.message)
    }
}
