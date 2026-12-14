package converter

import config.Assembler
import config.AssemblerException
import config.Disassembler
import config.DisassemblerException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Outcome of one command line tool run. */
data class ToolRun(val tool: String, val exitCode: Int, val output: String) {
    val ok: Boolean get() = exitCode == 0
}

class ConverterToolException(message: String, val run: ToolRun? = null) : Exception(message)

/** Largest config the converter accepts, from scwr's "settings length check: max=1018" (docs/tools.html). */
const val MAX_SETTINGS_BYTES = 1018L
private const val BINARY_HEADER_BYTES = 2L

/**
 * Assembles configs and talks to the converter, all in Kotlin: [Assembler] and [Disassembler] replace
 * scas and scdis, and [ConverterSession] over USB HID ([usb], by default [HidConverter]) replaces
 * scrd, scwr, scinfo and scboot.
 *
 * If the converter cannot be opened over USB HID (for example a missing system library, or no access
 * on Linux), the bundled command line tools are tried instead. Every tool call waits for it to finish, reports its output and exit code, and fails with a
 * [ConverterToolException] instead of carrying on with a missing or stale file. Temporary files go to
 * [workDir], never into the (possibly read-only) app resources folder.
 *
 * On 64-bit Linux the app also ships a 64-bit sctool built from https://github.com/thentenaar/sctools in
 * [nativeDir], whose read/write/info/boot commands replace scrd/scwr/scinfo/scboot. Of the tools it is
 * tried first. If it cannot start (for example a missing library, exit code 127), the app falls back to the
 * original 32-bit tools for the rest of the session.
 */
class ConverterTools(
    private val toolsDir: Path,
    private val workDir: Path = Files.createTempDirectory("sccui"),
    private val timeoutSeconds: Long = 30,
    private val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("win"),
    private val nativeDir: Path? = defaultNativeDir(toolsDir),
    private val usb: (() -> HidChannel)? = HidConverter::open,
) {
    @Volatile
    private var useNative: Boolean = nativeDir != null && Files.exists(nativeDir.resolve("sctool"))

    @Volatile
    private var usedUsb = usb != null

    /** Why the last USB HID attempt could not open the converter, if it could not. */
    @Volatile
    private var usbError: String? = null

    /** Which way the last converter command went, for showing to the user. */
    val toolsName: String get() = when {
        usedUsb -> "USB (built in)"
        useNative -> "sctool (64-bit)"
        else -> "Soarer's tools"
    }

    /**
     * Runs [op] over USB HID. Returns null when the converter cannot be opened that way, so the caller
     * can try the command line tools; an error during the transfer itself is thrown.
     */
    private suspend fun <T> overUsb(op: ConverterSession.() -> T): T? = withContext(Dispatchers.IO) {
        val open = usb ?: return@withContext null
        val channel = try {
            open()
        } catch (e: ConverterException) {
            usbError = e.message; null
        } catch (e: Throwable) { // e.g. UnsatisfiedLinkError when hidapi cannot load
            usbError = "USB HID is not available: ${e.message ?: e.javaClass.simpleName}"; null
        } ?: return@withContext null
        usedUsb = true
        usbError = null
        try {
            channel.use { ConverterSession(it).op() }
        } catch (e: ConverterException) {
            throw ConverterToolException(e.message ?: "USB transfer failed.", ToolRun("usb", 1, e.message.orEmpty()))
        }
    }

    /** Runs the command line tools after USB HID could not open the converter; keeps the USB reason in errors. */
    private suspend fun <T> withTools(op: suspend () -> T): T {
        usedUsb = false
        return try {
            op()
        } catch (e: ConverterToolException) {
            val reason = usbError ?: throw e
            throw ConverterToolException("$reason (the bundled tools did not work either: ${e.message})", e.run)
        }
    }

    /**
     * Assembles config text into a binary with [Assembler] (the Kotlin replacement for scas).
     * Included files are looked up in [includeDir]. Returns the path of the binary.
     */
    suspend fun assemble(configText: String, includeDir: Path? = null): Path = withContext(Dispatchers.IO) {
        val bytes = try {
            Assembler.assemble(configText, includeDir)
        } catch (e: AssemblerException) {
            throw ConverterToolException("The config cannot be assembled: ${e.message}")
        }
        val bin = workDir.resolve("config.scb")
        Files.write(bin, bytes)
        bin
    }

    /**
     * Size of the settings in a binary made by scas, as scwr counts it: the file minus its 2-byte header.
     * The converter's EEPROM holds at most [MAX_SETTINGS_BYTES] of them.
     */
    suspend fun settingsSize(binary: Path): Long = withContext(Dispatchers.IO) { (Files.size(binary) - BINARY_HEADER_BYTES).coerceAtLeast(0) }

    /** Writes a binary config to the converter (over USB HID, else scwr or sctool write). */
    suspend fun write(binary: Path): ToolRun {
        overUsb { Files.readAllBytes(binary).also { write(it) } }
            ?.let { return ToolRun("usb", 0, "Transfer complete (${it.size - 2} bytes)") }
        return withTools { writeWithTools(binary) }
    }

    private suspend fun writeWithTools(binary: Path): ToolRun {
        val run = requireDevice(requireOk(runEither(listOf("scwr", binary.toString()), listOf("sctool", "write", binary.toString()))))
        if (run.tool == "sctool" && !run.output.contains("Transfer complete")) {
            throw ConverterToolException("sctool failed: ${lastLine(run)}", run)
        }
        return run
    }

    /** Reads the config from the converter (sctool or scrd) and disassembles it to text with [Disassembler]. */
    suspend fun read(): String {
        val bytes = overUsb { read() } ?: withTools { readWithTools() }
        return try {
            Disassembler.disassembleToText(bytes)
        } catch (e: DisassemblerException) {
            throw ConverterToolException("The config read from the converter cannot be understood: ${e.message}")
        }
    }

    private suspend fun readWithTools(): ByteArray {
        val bin = workDir.resolve("read.scb")
        withContext(Dispatchers.IO) { Files.deleteIfExists(bin) }
        val read = requireDevice(requireOk(runEither(listOf("scrd", bin.toString()), listOf("sctool", "read", bin.toString()))))
        if (!Files.exists(bin)) throw ConverterToolException("${read.tool} did not save the config. Is the converter connected?", read)
        return withContext(Dispatchers.IO) { Files.readAllBytes(bin) }
    }

    /** Shows information about the connected converter (over USB HID, else scinfo). */
    suspend fun info(): ToolRun = overUsb { info() }?.let { ToolRun("usb", 0, it.describe()) }
        ?: withTools { requireDevice(requireOk(runEither(listOf("scinfo"), listOf("sctool", "info")))) }

    /** Puts the converter into bootloader mode (over USB HID, else scboot). */
    suspend fun boot(): ToolRun = overUsb { boot() }?.let { ToolRun("usb", 0, "Converter restarts into its bootloader") }
        ?: withTools { requireDevice(requireOk(runEither(listOf("scboot"), listOf("sctool", "boot")))) }

    fun isAvailable(tool: String): Boolean = executable(toolsDir, tool).exists()

    /** Runs one of the original tools from [toolsDir]. */
    suspend fun run(tool: String, vararg args: String): ToolRun = runIn(toolsDir, tool, *args)

    /** Runs [native] (an sctool command) from [nativeDir] while it works, otherwise [legacy] from [toolsDir]. */
    private suspend fun runEither(legacy: List<String>, native: List<String>): ToolRun {
        if (useNative && nativeDir != null) {
            val run = try {
                runIn(nativeDir, native.first(), *native.drop(1).toTypedArray())
            } catch (e: ConverterToolException) {
                if (e.run != null) throw e // it started, so this is a real error such as a timeout
                null
            }
            if (run != null && run.exitCode != EXIT_CANNOT_LOAD) return run
            useNative = false
        }
        return run(legacy.first(), *legacy.drop(1).toTypedArray())
    }

    private suspend fun runIn(dir: Path, tool: String, vararg args: String): ToolRun = withContext(Dispatchers.IO) {
        val exe = runnable(dir, tool)
        val process = try {
            ProcessBuilder(listOf(exe.path) + args)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            throw ConverterToolException("Could not start $tool: ${e.message}")
        }
        // Read output on this thread; the tools print little, and reading prevents a full pipe from blocking them.
        val output = StringBuilder()
        val reader = Thread { output.append(process.inputStream.bufferedReader().readText()) }.apply { start() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            throw ConverterToolException("$tool did not finish within $timeoutSeconds seconds.", ToolRun(tool, -1, output.toString()))
        }
        reader.join(5000)
        ToolRun(tool, process.exitValue(), output.toString().trim())
    }

    private fun requireOk(run: ToolRun): ToolRun {
        if (!run.ok) throw ConverterToolException("${run.tool} failed: ${lastLine(run)}", run)
        return run
    }

    /** sctool exits with 0 when it finds no converter, so look at what it printed. */
    private fun requireDevice(run: ToolRun): ToolRun {
        if (run.output.contains("No devices found") || run.output.contains("Unable to open device")) {
            throw ConverterToolException("${run.tool}: no converter found. Is it connected, and may this user access it?", run)
        }
        return run
    }

    private fun lastLine(run: ToolRun) = run.output.lines().lastOrNull { it.isNotBlank() } ?: "exit code ${run.exitCode}"

    /**
     * Returns a file that can be run. Installers do not always keep the executable bit, and the
     * installed copy may not be writable, so such a tool is copied into [workDir] and marked executable there.
     */
    private fun runnable(dir: Path, tool: String): File {
        val exe = executable(dir, tool)
        if (!exe.exists()) throw ConverterToolException("$tool is not available for this system (${exe.path}).")
        if (isWindows || exe.canExecute() || exe.setExecutable(true)) return exe
        val copy = workDir.resolve("bin").resolve(if (dir == toolsDir) "orig" else "native").resolve(exe.name).toFile()
        copy.parentFile.mkdirs()
        exe.copyTo(copy, overwrite = true)
        if (!copy.setExecutable(true)) throw ConverterToolException("Cannot make $tool executable.")
        return copy
    }

    private fun executable(dir: Path, tool: String): File = dir.resolve(if (isWindows) "$tool.exe" else tool).toFile()

    companion object {
        /** What a shell or the dynamic loader returns when a program or one of its libraries is missing. */
        private const val EXIT_CANNOT_LOAD = 127

        /** The 64-bit tools sit in "x64" next to the original ones, on 64-bit x86 Linux only. */
        fun defaultNativeDir(toolsDir: Path): Path? {
            val os = System.getProperty("os.name").lowercase()
            val arch = System.getProperty("os.arch").lowercase()
            return if (os.contains("linux") && (arch == "amd64" || arch == "x86_64")) toolsDir.resolve("x64") else null
        }
    }
}
