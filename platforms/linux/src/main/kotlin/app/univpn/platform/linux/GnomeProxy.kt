package app.univpn.platform.linux

import app.univpn.platform.SystemProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

/**
 * GNOME's proxy setting. The previous values are written to [journal] first. A small shell process then
 * waits until UniVPN closes its input, which also happens in a crash, and puts them back. After a power
 * failure [recover] does the same from the journal.
 */
class GnomeProxy(
    private val journal: Path,
    private val desktop: String? = System.getenv("XDG_CURRENT_DESKTOP"),
    /** Added for the programs this starts, so tests can use settings of their own. */
    private val environment: Map<String, String> = emptyMap(),
) : SystemProxy {
    override val unavailableReason: String?
        get() = when {
            desktop.orEmpty().split(':').none { it in SUPPORTED } -> "UniVPN can change the system's proxy setting only on GNOME and related desktops. Set up your programs by hand."
            !Files.isExecutable(GSETTINGS) -> "The program gsettings is missing, so the system's proxy setting wasn't changed. Set up your programs by hand."
            else -> null
        }

    override suspend fun use(port: Int): AutoCloseable = withContext(Dispatchers.IO) {
        recover()
        val before = KEYS.map { (schema, key) -> "$schema $key ${gsettings("get", schema, key)}" }
        val mine = listOf("$port") + before
        Files.write(journal, mine, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC, StandardOpenOption.WRITE)
        val guard = restorer(mine).start()
        try {
            for (kind in listOf("socks", "http", "https")) {
                gsettings("set", "$SCHEMA.$kind", "host", "'127.0.0.1'")
                gsettings("set", "$SCHEMA.$kind", "port", "$port")
            }
            gsettings("set", SCHEMA, "mode", "'manual'")
        } catch (e: IOException) {
            finish(guard)
            throw e
        }
        AutoCloseable { finish(guard) }
    }

    override suspend fun recover() = withContext(Dispatchers.IO) {
        if (Files.exists(journal) && unavailableReason == null) finish(restorer(Files.readAllLines(journal)).start())
    }

    /** Restores only while the setting is still ours, so a change the user made meanwhile stays. */
    private fun restorer(lines: List<String>): ProcessBuilder {
        val values = lines.drop(1).map { it.split(' ', limit = 3) }.filter { it.size == 3 && (it[0] to it[1]) in KEYS }.flatten()
        return ProcessBuilder(listOf("/bin/sh", "-c", RESTORE, "sh", "$GSETTINGS", "$journal", lines.firstOrNull().orEmpty()) + values)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment() += environment }
    }

    private fun finish(guard: Process) {
        guard.outputStream.close()
        if (!guard.waitFor(5, TimeUnit.SECONDS)) throw IOException("The proxy setting was not restored in time")
    }

    private fun gsettings(vararg arguments: String): String {
        val process = ProcessBuilder("$GSETTINGS", *arguments).redirectErrorStream(true).apply { environment() += environment }.start()
        process.outputStream.close()
        val text = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() != 0) throw IOException("gsettings failed: $text")
        return text
    }

    private companion object {
        val GSETTINGS: Path = Path.of("/usr/bin/gsettings")
        const val SCHEMA = "org.gnome.system.proxy"
        val SUPPORTED = setOf("GNOME", "Unity", "Budgie", "X-Cinnamon", "Cinnamon", "Pantheon")

        /** The mode comes first, so programs stop using the local port before anything else changes. */
        val KEYS = listOf(SCHEMA to "mode") + listOf("socks", "http", "https").flatMap { listOf("$SCHEMA.$it" to "host", "$SCHEMA.$it" to "port") }
        val RESTORE = """
            trap '' INT HUP
            cat >/dev/null
            tool=${'$'}1; journal=${'$'}2; port=${'$'}3; shift 3
            if [ "${'$'}("${'$'}tool" get $SCHEMA.socks host) ${'$'}("${'$'}tool" get $SCHEMA.socks port)" = "'127.0.0.1' ${'$'}port" ]; then
              while [ ${'$'}# -ge 3 ]; do "${'$'}tool" set "${'$'}1" "${'$'}2" "${'$'}3"; shift 3; done
            fi
            rm -f "${'$'}journal"
        """.trimIndent()
    }
}
