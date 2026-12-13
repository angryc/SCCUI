package common

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Where the app finds its bundled files and keeps user data. */
object AppPaths {
    private val os = System.getProperty("os.name").lowercase()

    /** Bundled resources (command line tools, fonts). Set by Compose Desktop at runtime. */
    val resourcesDir: Path = Paths.get(System.getProperty("compose.application.resources.dir") ?: "resources")

    /** Per-user folder for settings, outside the app bundle so it is always writable. */
    val userDir: Path by lazy {
        val home = Paths.get(System.getProperty("user.home"))
        val dir = when {
            os.contains("win") -> Paths.get(System.getenv("APPDATA") ?: home.resolve("AppData/Roaming").toString(), "SCCUI")
            os.contains("mac") -> home.resolve("Library/Application Support/SCCUI")
            else -> Paths.get(System.getenv("XDG_CONFIG_HOME") ?: home.resolve(".config").toString(), "sccui")
        }
        Files.createDirectories(dir)
        dir
    }

    val settingsFile: Path get() = userDir.resolve("settings.txt")
}
