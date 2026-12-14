package converter

/**
 * Soarer's Converter raw HID protocol, as used by Soarer's scrd, scwr, scinfo and scboot (v1.14).
 *
 * Every packet is 64 bytes in both directions. The host sends a request code in byte 0; the converter
 * answers with a response code in byte 0.
 * - info: send INFO, get OK followed by (item, low, high) triples up to END.
 * - read: send READ, get OK with the length in bytes 1-2 (low, high); then for each 64-byte chunk send
 *   READY, receive the chunk, send OK; finally send COMPLETED. The file is "SC" plus the data.
 * - write: after an info check, send WRITE with the length (file minus "SC") in bytes 1-2 and get OK;
 *   then for each chunk of up to 60 bytes wait for READY, send WRITE|CONTINUATION, length, offset
 *   (low, high, counted from 4) and the data, and get OK; finally wait for COMPLETED.
 * - boot: send BOOT, get OK, and the converter restarts into its bootloader.
 */
object ConverterProtocol {
    const val VENDOR_ID = 0x16C0
    const val PRODUCT_ID = 0x047D
    const val USAGE_PAGE = 0xFF99
    const val USAGE = 0x2468
    /** The raw HID interface, for systems that do not report usage pages. */
    const val INTERFACE = 3
    const val PACKET_LEN = 64

    const val RQ_INFO = 1
    const val RQ_WRITE = 2
    const val RQ_READ = 3
    const val RQ_BOOT = 4
    const val RQ_CONTINUATION = 0x80

    const val RC_ERROR = 1
    const val RC_OK = 2
    const val RC_READY = 3
    const val RC_COMPLETED = 4

    const val IC_END = 0
    const val IC_CODE_VERSION = 1
    const val IC_CONFIG_MAX_VERSION = 2
    const val IC_PROTOCOL_VERSION = 3
    const val IC_CONFIG_VERSION = 4
    const val IC_RAM_SIZE = 5
    const val IC_EEPROM_SIZE = 6
    const val IC_RAM_FREE = 7
    const val IC_EEPROM_FREE = 8

    const val PROTOCOL_MAJOR = 1
    const val PROTOCOL_MINOR = 0
    /** Bytes of each write packet left for data after code, length and offset. */
    const val WRITE_DATA_LEN = PACKET_LEN - 4

    /** How long the original tools wait for an answer, and for data or the end of a transfer. */
    const val REPLY_TIMEOUT_MS = 220
    const val DATA_TIMEOUT_MS = 2000
}

/** One open raw HID connection to the converter. */
interface HidChannel : AutoCloseable {
    /** Sends one 64-byte packet; returns false if it could not be sent. */
    fun send(packet: ByteArray): Boolean
    /** Receives one packet, or null if none came within [timeoutMs]. */
    fun receive(timeoutMs: Int): ByteArray?
}

class ConverterException(message: String) : Exception(message)

/** What the converter reports about itself. Versions are (major, minor). */
data class ConverterInfo(
    val codeVersion: Pair<Int, Int>?,
    val protocolVersion: Pair<Int, Int>?,
    val maxSettingsVersion: Pair<Int, Int>?,
    val settingsVersion: Pair<Int, Int>?,
    val ramSize: Int?,
    val ramFree: Int?,
    val eepromSize: Int?,
    val eepromFree: Int?,
) {
    /** Largest settings the EEPROM holds (file size minus "SC"). */
    val maxSettingsBytes: Int? get() = eepromSize?.let { it - 6 }

    /** Text like scinfo prints. */
    fun describe(): String = buildList {
        fun v(p: Pair<Int, Int>?) = p?.let { "v%d.%02d".format(it.first, it.second) }
        v(codeVersion)?.let { add("Code Version: $it") }
        v(protocolVersion)?.let { add("Protocol Version: $it") }
        v(maxSettingsVersion)?.let { add("Max Settings Version: $it") }
        v(settingsVersion)?.let { add("Current Settings Version: $it") }
        ramSize?.let { add("SRAM Size: $it bytes") }
        ramFree?.let { add("SRAM Free: $it bytes") }
        eepromSize?.let { add("EEPROM Size: $it bytes") }
        eepromFree?.let { add("EEPROM Free: $it bytes") }
    }.joinToString("\n")
}

/** The commands of scinfo, scrd, scwr and scboot over a [HidChannel]. */
class ConverterSession(private val hid: HidChannel) {
    private fun u(b: Byte) = b.toInt() and 0xFF

    private fun send(code: Int, vararg bytes: Int) {
        val p = ByteArray(ConverterProtocol.PACKET_LEN)
        p[0] = code.toByte()
        bytes.forEachIndexed { i, b -> p[i + 1] = b.toByte() }
        sendPacket(p)
    }

    private fun sendPacket(p: ByteArray) {
        if (!hid.send(p)) throw ConverterException("Could not send to the converter.")
    }

    private fun receive(timeoutMs: Int, what: String): ByteArray =
        hid.receive(timeoutMs)?.takeIf { it.size >= ConverterProtocol.PACKET_LEN }
            ?: throw ConverterException("The converter did not answer ($what).")

    private fun expect(code: Int, timeoutMs: Int, what: String): ByteArray {
        val r = receive(timeoutMs, what)
        if (u(r[0]) != code) {
            val got = when (u(r[0])) {
                ConverterProtocol.RC_ERROR -> "an error"
                else -> "code ${u(r[0])}"
            }
            throw ConverterException("The converter answered $got instead of ${name(code)} ($what).")
        }
        return r
    }

    private fun name(code: Int) = when (code) {
        ConverterProtocol.RC_OK -> "OK"
        ConverterProtocol.RC_READY -> "READY"
        ConverterProtocol.RC_COMPLETED -> "COMPLETED"
        else -> "code $code"
    }

    fun info(): ConverterInfo {
        send(ConverterProtocol.RQ_INFO)
        val r = expect(ConverterProtocol.RC_OK, ConverterProtocol.REPLY_TIMEOUT_MS, "info")
        val items = mutableMapOf<Int, Pair<Int, Int>>()
        var i = 1
        while (i + 2 < ConverterProtocol.PACKET_LEN && u(r[i]) != ConverterProtocol.IC_END) {
            items[u(r[i])] = u(r[i + 1]) to u(r[i + 2])
            i += 3
        }
        fun size(code: Int) = items[code]?.let { it.first + 256 * it.second }
        return ConverterInfo(
            items[ConverterProtocol.IC_CODE_VERSION], items[ConverterProtocol.IC_PROTOCOL_VERSION],
            items[ConverterProtocol.IC_CONFIG_MAX_VERSION], items[ConverterProtocol.IC_CONFIG_VERSION],
            size(ConverterProtocol.IC_RAM_SIZE), size(ConverterProtocol.IC_RAM_FREE),
            size(ConverterProtocol.IC_EEPROM_SIZE), size(ConverterProtocol.IC_EEPROM_FREE),
        )
    }

    /** Reads the settings; returns them as a file ("SC" + data). */
    fun read(): ByteArray {
        send(ConverterProtocol.RQ_READ)
        val r = expect(ConverterProtocol.RC_OK, ConverterProtocol.REPLY_TIMEOUT_MS, "read request")
        val length = u(r[1]) or (u(r[2]) shl 8)
        val data = java.io.ByteArrayOutputStream()
        data.write('S'.code); data.write('C'.code)
        var remaining = length
        while (remaining > 0) {
            send(ConverterProtocol.RC_READY)
            val chunk = receive(ConverterProtocol.DATA_TIMEOUT_MS, "data")
            val n = minOf(remaining, ConverterProtocol.PACKET_LEN)
            data.write(chunk, 0, n)
            remaining -= n
            send(ConverterProtocol.RC_OK)
        }
        send(ConverterProtocol.RC_COMPLETED)
        return data.toByteArray()
    }

    /** Writes a settings file ("SC" + data) after checking that the converter can take it. */
    fun write(file: ByteArray) {
        if (file.size < 6 || file[0] != 'S'.code.toByte() || file[1] != 'C'.code.toByte()) {
            throw ConverterException("Not a converter config file.")
        }
        val length = file.size - 2
        val info = info()
        val protocol = info.protocolVersion
        if (protocol == null || protocol.first != ConverterProtocol.PROTOCOL_MAJOR || protocol.second < ConverterProtocol.PROTOCOL_MINOR) {
            throw ConverterException("The converter uses protocol ${protocol?.let { "${it.first}.${it.second}" } ?: "?"}, which this app does not support.")
        }
        val maxVersion = info.maxSettingsVersion
        val fileVersion = u(file[2]) to u(file[3])
        if (maxVersion == null || maxVersion.first != fileVersion.first || maxVersion.second < fileVersion.second) {
            throw ConverterException("The converter takes settings up to version ${maxVersion?.let { "${it.first}.${it.second}" } ?: "?"}, the config is ${fileVersion.first}.${fileVersion.second}. Update the converter's firmware.")
        }
        val max = info.maxSettingsBytes ?: throw ConverterException("The converter did not report its EEPROM size.")
        if (length > max) throw ConverterException("The config is $length bytes, the converter holds at most $max.")

        send(ConverterProtocol.RQ_WRITE, length and 0xFF, length shr 8)
        expect(ConverterProtocol.RC_OK, ConverterProtocol.REPLY_TIMEOUT_MS, "write request")
        var pos = 2
        while (pos < file.size) {
            expect(ConverterProtocol.RC_READY, ConverterProtocol.DATA_TIMEOUT_MS, "ready for data")
            val n = minOf(file.size - pos, ConverterProtocol.WRITE_DATA_LEN)
            val p = ByteArray(ConverterProtocol.PACKET_LEN)
            val offset = pos + 2
            p[0] = (ConverterProtocol.RQ_WRITE or ConverterProtocol.RQ_CONTINUATION).toByte()
            p[1] = n.toByte()
            p[2] = (offset and 0xFF).toByte()
            p[3] = (offset shr 8).toByte()
            file.copyInto(p, 4, pos, pos + n)
            sendPacket(p)
            pos += n
            expect(ConverterProtocol.RC_OK, ConverterProtocol.REPLY_TIMEOUT_MS, "data")
        }
        expect(ConverterProtocol.RC_COMPLETED, ConverterProtocol.DATA_TIMEOUT_MS, "end of write")
    }

    fun boot() {
        send(ConverterProtocol.RQ_BOOT)
        expect(ConverterProtocol.RC_OK, ConverterProtocol.REPLY_TIMEOUT_MS, "boot")
    }
}
