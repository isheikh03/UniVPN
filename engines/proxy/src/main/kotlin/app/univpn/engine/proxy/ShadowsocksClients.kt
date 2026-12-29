package app.univpn.engine.proxy

import app.univpn.engine.EngineAvailability
import app.univpn.platform.RuntimeFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Finds and runs the Shadowsocks client the way an operating system needs it. */
interface ShadowsocksClients {
    /** The names it can have, best one first. */
    val names: List<String>
    val folders: List<Path>
    val missing: EngineAvailability.Missing

    /** Why the client can't be started here, or null. */
    val problem: String? get() = null

    fun program(): Path? = names.firstNotNullOfOrNull { name -> folders.map { it.resolve(name) }.firstOrNull(Files::isExecutable) }

    /** [config] makes the settings from the text that stands for the password in them. [files] is closed when the client has read them. */
    fun start(program: Path, password: CharArray, files: RuntimeFiles, config: (String) -> String): Process
    fun stop(process: Process)

    /** A private folder for the settings. */
    val runtime: Path?
}

class LinuxShadowsocks(
    override val folders: List<Path> = System.getenv("PATH").orEmpty().split(':').filter { it.startsWith("/") }.map(Path::of),
    override val runtime: Path? = System.getenv("XDG_RUNTIME_DIR")?.let(Path::of),
) : ShadowsocksClients {
    /** `sslocal` is shadowsocks-rust, `ss-local` is shadowsocks-libev. */
    override val names = listOf("sslocal", "ss-local")
    override val missing = EngineAvailability.Missing(
        "Shadowsocks isn't installed", "Install the package shadowsocks-libev, or shadowsocks-rust if your distribution has it.", installable = true,
    )
    override val problem get() =
        if (RuntimeFiles(runtime).isAvailable) null else "Your session has no private runtime folder (XDG_RUNTIME_DIR), which UniVPN needs to hand over the password safely."

    /** The password is in a private file, which this system keeps in memory. */
    override fun start(program: Path, password: CharArray, files: RuntimeFiles, config: (String) -> String): Process {
        val file = files.write("shadowsocks.json", config(String(password)).toByteArray())
        // The shell stops the client when UniVPN closes its input or disappears.
        return quiet(ProcessBuilder("/bin/sh", "-c", "\"\$@\" & child=\$!; cat >/dev/null; kill \$child", "sh", "$program", "-c", "$file"))
    }

    override fun stop(process: Process) {
        process.outputStream.close()
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroy()
    }
}

/** [programs] is where users put the client, as it has no installer. [adopt] makes Windows end it together with UniVPN. */
class WindowsShadowsocks(private val programs: Path, override val runtime: Path, path: String = System.getenv("PATH").orEmpty(), private val adopt: (Process) -> Unit) : ShadowsocksClients {
    override val names = listOf("sslocal.exe")
    override val folders = listOf(programs) + path.split(';').filter { DRIVE.matchesAt(it, 0) }.mapNotNull { runCatching { Path.of(it) }.getOrNull() }
    override val missing get() = EngineAvailability.Missing(
        "Shadowsocks isn't installed",
        "Open github.com/shadowsocks/shadowsocks-rust/releases and download the file whose name ends in \"x86_64-pc-windows-msvc.zip\". Copy sslocal.exe from it into the folder $programs. Then come back here.",
    )

    /** This system has no folder that is kept in memory, so the password is given to the client's environment, and the file only names it. */
    override fun start(program: Path, password: CharArray, files: RuntimeFiles, config: (String) -> String): Process {
        val file = files.write("shadowsocks.json", config("\${$VARIABLE}").toByteArray())
        val process = quiet(ProcessBuilder("$program", "-c", "$file").apply { environment()[VARIABLE] = String(password) })
        try {
            adopt(process)
        } catch (e: Exception) {
            process.destroyForcibly()
            throw e
        }
        return process
    }

    override fun stop(process: Process) {
        process.destroy()
        process.waitFor(3, TimeUnit.SECONDS)
    }

    private companion object {
        const val VARIABLE = "UNIVPN_SHADOWSOCKS_PASSWORD"
        val DRIVE = Regex("[A-Za-z]:[\\\\/]")
    }
}

private fun quiet(program: ProcessBuilder): Process = program.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
