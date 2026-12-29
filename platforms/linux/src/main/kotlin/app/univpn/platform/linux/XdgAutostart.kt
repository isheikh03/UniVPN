package app.univpn.platform.linux

import app.univpn.platform.AutostartManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readLines

/** Starts UniVPN at login through a standard XDG autostart entry in the user's own configuration. */
class XdgAutostart(private val configHome: Path, private val launcher: Path?) : AutostartManager {
    private val entry = configHome.resolve("autostart/univpn.desktop")

    override val unavailableReason: String? =
        if (launcher == null) "Available when UniVPN is installed from its package." else null

    override suspend fun isEnabled(): Boolean = withContext(Dispatchers.IO) {
        Files.isRegularFile(entry) && entry.readLines().none { it.trim() == "Hidden=true" }
    }

    override suspend fun setEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        if (!enabled) {
            Files.deleteIfExists(entry)
            return@withContext
        }
        val command = checkNotNull(launcher) { "Autostart needs an installed launcher" }.toString()
            .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`").replace("%", "%%")
        Files.createDirectories(entry.parent)
        Files.writeString(
            entry,
            """
            [Desktop Entry]
            Type=Application
            Name=UniVPN
            Comment=Start UniVPN when you sign in
            Exec="$command" $BACKGROUND
            Icon=univpn
            Terminal=false
            """.trimIndent() + "\n",
        )
        Unit
    }

    companion object {
        /** Start without a window if the user allows running in the background. */
        const val BACKGROUND = "--background"

        fun configHome(environment: Map<String, String> = System.getenv()): Path =
            environment["XDG_CONFIG_HOME"]?.takeIf { it.startsWith("/") }?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), ".config")
    }
}
