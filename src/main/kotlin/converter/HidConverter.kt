package converter

import org.hid4java.HidDevice
import org.hid4java.HidManager
import org.hid4java.HidServicesSpecification
import org.hid4java.ScanMode

/**
 * Finds and opens Soarer's Converter over USB HID with hid4java (MIT), which bundles hidapi for
 * Windows, macOS and Linux. On Linux a normal user needs read/write access to the converter's
 * /dev/hidraw device, for example through a udev rule for 16c0:047d.
 */
object HidConverter {
    private val services by lazy {
        val spec = HidServicesSpecification().apply {
            setAutoStart(false)
            setAutoShutdown(true)
            setAutoDataRead(false)
            setScanMode(ScanMode.NO_SCAN)
        }
        HidManager.getHidServices(spec)
    }

    /** Opens the converter's raw HID interface. */
    fun open(): HidChannel {
        val devices = try {
            services.attachedHidDevices
        } catch (e: Throwable) {
            throw ConverterException("USB HID is not available on this system: ${e.message ?: e.javaClass.simpleName}")
        }
        val candidates = devices.filter { it.vendorId == ConverterProtocol.VENDOR_ID && it.productId == ConverterProtocol.PRODUCT_ID }
        if (candidates.isEmpty()) throw ConverterException("No converter found. Is it connected?")
        val device = candidates.firstOrNull { it.usagePage == ConverterProtocol.USAGE_PAGE && it.usage == ConverterProtocol.USAGE }
            ?: candidates.firstOrNull { it.usagePage == 0 && it.interfaceNumber == ConverterProtocol.INTERFACE }
            ?: throw ConverterException("The converter was found, but not its configuration interface.")
        if (!device.open()) {
            throw ConverterException("The converter was found but cannot be opened (${device.lastErrorMessage ?: "no access"}). On Linux, this user may need a udev rule for 16c0:047d.")
        }
        return Channel(device)
    }

    private class Channel(private val device: HidDevice) : HidChannel {
        override fun send(packet: ByteArray): Boolean =
            device.write(packet, ConverterProtocol.PACKET_LEN, 0.toByte()) >= ConverterProtocol.PACKET_LEN

        override fun receive(timeoutMs: Int): ByteArray? {
            val buf = ByteArray(ConverterProtocol.PACKET_LEN)
            val n = device.read(buf, timeoutMs)
            return if (n >= ConverterProtocol.PACKET_LEN) buf else null
        }

        override fun close() = device.close()
    }
}
