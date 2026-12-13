package converter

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

/**
 * Runs Soarer's command line tools (scas, scdis, scwr, scrd, scinfo, scboot) bundled with the app.
 *
 * Every call waits for the tool to finish, reports its output and exit code, and fails with a
 * [ConverterToolException] instead of carrying on with a missing or stale file. Temporary files go to
 * [workDir], never into the (possibly read-only) app resources folder.
 */
/** Largest config the converter accepts, from scwr's "settings length check: max=1018" (docs/tools.html). */
const val MAX_SETTINGS_BYTES = 1018L
private const val BINARY_HEADER_BYTES = 2L

class ConverterTools(
    private val toolsDir: Path,
    private val workDir: Path = Files.createTempDirectory("sccui"),
    private val timeoutSeconds: Long = 30,
    private val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("win"),
) {
    /** Assembles config text into a binary with scas. Returns the path of the binary. */
    suspend fun assemble(configText: String): Path {
        val txt = workDir.resolve("config.sc")
        val bin = workDir.resolve("config.scb")
        withContext(Dispatchers.IO) {
            Files.writeString(txt, configText)
            Files.deleteIfExists(bin)
        }
        requireOk(run("scas", txt.toString(), bin.toString()))
        if (!Files.exists(bin)) throw ConverterToolException("scas did not create a binary.")
        return bin
    }

    /**
     * Size of the settings in a binary made by scas, as scwr counts it: the file minus its 2-byte header.
     * The converter's EEPROM holds at most [MAX_SETTINGS_BYTES] of them.
     */
    suspend fun settingsSize(binary: Path): Long = withContext(Dispatchers.IO) { (Files.size(binary) - BINARY_HEADER_BYTES).coerceAtLeast(0) }

    /** Writes a binary config to the converter with scwr. */
    suspend fun write(binary: Path): ToolRun = requireOk(run("scwr", binary.toString()))

    /** Reads the config from the converter (scrd) and disassembles it to text (scdis). */
    suspend fun read(): String {
        val bin = workDir.resolve("read.scb")
        val txt = workDir.resolve("read.sc")
        withContext(Dispatchers.IO) {
            Files.deleteIfExists(bin)
            Files.deleteIfExists(txt)
        }
        requireOk(run("scrd", bin.toString()))
        if (!Files.exists(bin)) throw ConverterToolException("scrd did not save the config. Is the converter connected?")
        requireOk(run("scdis", bin.toString(), txt.toString()))
        return withContext(Dispatchers.IO) { Files.readString(txt) }
    }

    /** Shows information about the connected converter (scinfo). */
    suspend fun info(): ToolRun = requireOk(run("scinfo"))

    /** Puts the converter into bootloader mode (scboot), if the tool exists for this platform. */
    suspend fun boot(): ToolRun = requireOk(run("scboot"))

    fun isAvailable(tool: String): Boolean = executable(tool).exists()

    suspend fun run(tool: String, vararg args: String): ToolRun = withContext(Dispatchers.IO) {
        val exe = runnable(tool)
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
        if (!run.ok) {
            val detail = run.output.lines().lastOrNull { it.isNotBlank() } ?: "exit code ${run.exitCode}"
            throw ConverterToolException("${run.tool} failed: $detail", run)
        }
        return run
    }

    /**
     * Returns a file that can be run. Installers do not always keep the executable bit, and the
     * installed copy may not be writable, so such a tool is copied into [workDir] and marked executable there.
     */
    private fun runnable(tool: String): File {
        val exe = executable(tool)
        if (!exe.exists()) throw ConverterToolException("$tool is not available for this system (${exe.path}).")
        if (isWindows || exe.canExecute() || exe.setExecutable(true)) return exe
        val copy = workDir.resolve("bin").resolve(exe.name).toFile()
        copy.parentFile.mkdirs()
        exe.copyTo(copy, overwrite = true)
        if (!copy.setExecutable(true)) throw ConverterToolException("Cannot make $tool executable.")
        return copy
    }

    private fun executable(tool: String): File = toolsDir.resolve(if (isWindows) "$tool.exe" else tool).toFile()
}
