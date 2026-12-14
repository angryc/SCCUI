package converter

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A simulated converter that follows the protocol the way the firmware does for Soarer's tools v1.14,
 * so the Kotlin replacements for scrd, scwr, scinfo and scboot can be tested without hardware.
 */
class FakeConverter(var eeprom: ByteArray = ByteArray(0), private val eepromSize: Int = 1024) : HidChannel {
    private val outbox = ArrayDeque<ByteArray>()
    val log = mutableListOf<String>()
    var booted = false
    var settingsMax = 1 to 1
    private var state: State = State.Idle

    private sealed class State {
        object Idle : State()
        class Reading(var pos: Int) : State()
        class Writing(val length: Int, val data: java.io.ByteArrayOutputStream = java.io.ByteArrayOutputStream()) : State()
    }

    private fun reply(code: Int, vararg bytes: Int) {
        val p = ByteArray(64); p[0] = code.toByte()
        bytes.forEachIndexed { i, b -> p[i + 1] = b.toByte() }
        outbox.add(p)
    }

    override fun send(packet: ByteArray): Boolean {
        assertEquals(64, packet.size)
        val code = packet[0].toInt() and 0xFF
        log.add("host %02x".format(code))
        when (val s = state) {
            is State.Idle -> when (code) {
                ConverterProtocol.RQ_INFO -> reply(
                    ConverterProtocol.RC_OK,
                    ConverterProtocol.IC_CODE_VERSION, 1, 12,
                    ConverterProtocol.IC_PROTOCOL_VERSION, 1, 0,
                    ConverterProtocol.IC_CONFIG_MAX_VERSION, settingsMax.first, settingsMax.second,
                    ConverterProtocol.IC_EEPROM_SIZE, eepromSize and 0xFF, eepromSize shr 8,
                    ConverterProtocol.IC_END,
                )
                ConverterProtocol.RQ_READ -> {
                    reply(ConverterProtocol.RC_OK, eeprom.size and 0xFF, eeprom.size shr 8)
                    state = State.Reading(0)
                }
                ConverterProtocol.RQ_WRITE -> {
                    val len = (packet[1].toInt() and 0xFF) or ((packet[2].toInt() and 0xFF) shl 8)
                    reply(ConverterProtocol.RC_OK)
                    reply(ConverterProtocol.RC_READY)
                    state = State.Writing(len)
                }
                ConverterProtocol.RQ_BOOT -> { booted = true; reply(ConverterProtocol.RC_OK) }
                else -> reply(ConverterProtocol.RC_ERROR)
            }
            is State.Reading -> when (code) {
                ConverterProtocol.RC_READY -> {
                    val chunk = ByteArray(64)
                    eeprom.copyInto(chunk, 0, s.pos, minOf(eeprom.size, s.pos + 64))
                    s.pos += 64
                    outbox.add(chunk)
                }
                ConverterProtocol.RC_OK -> {}
                ConverterProtocol.RC_COMPLETED -> state = State.Idle
            }
            is State.Writing -> {
                assertEquals(ConverterProtocol.RQ_WRITE or ConverterProtocol.RQ_CONTINUATION, code)
                val n = packet[1].toInt() and 0xFF
                val offset = (packet[2].toInt() and 0xFF) or ((packet[3].toInt() and 0xFF) shl 8)
                assertEquals(4 + s.data.size(), offset, "offset of the data in the EEPROM")
                assertTrue(n in 1..60)
                s.data.write(packet, 4, n)
                reply(ConverterProtocol.RC_OK)
                if (s.data.size() >= s.length) {
                    eeprom = s.data.toByteArray()
                    reply(ConverterProtocol.RC_COMPLETED)
                    state = State.Idle
                } else {
                    reply(ConverterProtocol.RC_READY)
                }
            }
        }
        return true
    }

    override fun receive(timeoutMs: Int): ByteArray? = outbox.removeFirstOrNull()
    override fun close() {}
}

class ConverterSessionTest {
    private fun settings(n: Int) = ByteArray(n) { (it * 7 + 1).toByte() }.also { it[0] = 1; it[1] = 1 }

    @Test
    fun `write then read gives the same file`() {
        for (size in listOf(4, 59, 60, 61, 64, 65, 128, 300, 1018)) {
            val converter = FakeConverter()
            val file = byteArrayOf('S'.code.toByte(), 'C'.code.toByte()) + settings(size)
            ConverterSession(converter).write(file)
            assertContentEquals(file.copyOfRange(2, file.size), converter.eeprom, "size $size")
            assertContentEquals(file, ConverterSession(converter).read(), "size $size")
        }
    }

    @Test
    fun `info is decoded`() {
        val info = ConverterSession(FakeConverter()).info()
        assertEquals(1 to 12, info.codeVersion)
        assertEquals(1024, info.eepromSize)
        assertEquals(1018, info.maxSettingsBytes)
        assertTrue(info.describe().contains("Code Version: v1.12"), info.describe())
    }

    @Test
    fun `write checks size and settings version first`() {
        val tooBig = byteArrayOf('S'.code.toByte(), 'C'.code.toByte()) + settings(1019)
        assertTrue(assertFailsWith<ConverterException> { ConverterSession(FakeConverter()).write(tooBig) }.message!!.contains("at most 1018"))
        val old = FakeConverter().apply { settingsMax = 1 to 0 }
        assertFailsWith<ConverterException> { ConverterSession(old).write(byteArrayOf(0x53, 0x43) + settings(10)) }
        assertEquals(listOf("host 01"), old.log, "nothing is written after a failed check")
    }

    @Test
    fun `boot and a silent converter`() {
        val c = FakeConverter()
        ConverterSession(c).boot()
        assertTrue(c.booted)
        val silent = object : HidChannel {
            override fun send(packet: ByteArray) = true
            override fun receive(timeoutMs: Int): ByteArray? = null
            override fun close() {}
        }
        assertFailsWith<ConverterException> { ConverterSession(silent).info() }
    }
}
