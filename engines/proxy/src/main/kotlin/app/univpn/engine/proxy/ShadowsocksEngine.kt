package app.univpn.engine.proxy

import app.univpn.domain.FieldKeys
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.platform.RuntimeFiles
import app.univpn.platform.SystemProxy
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Runs an installed Shadowsocks client as a separate program and forwards connections to it.
 * The password reaches it through a private file, never through its command line.
 */
class ShadowsocksEngine(
    systemProxy: SystemProxy,
    private val folders: List<Path> = System.getenv("PATH").orEmpty().split(':').filter { it.startsWith("/") }.map(Path::of),
    private val runtime: Path? = System.getenv("XDG_RUNTIME_DIR")?.let(Path::of),
    tick: Duration = TICK,
) : TunnelEngine(systemProxy, tick) {
    override val id = "shadowsocks"
    override val displayName = "Shadowsocks"
    override val protocols = setOf(VpnProtocol.SHADOWSOCKS)

    /** `sslocal` is shadowsocks-rust, `ss-local` is shadowsocks-libev. */
    private fun program(): Path? = listOf("sslocal", "ss-local").firstNotNullOfOrNull { name -> folders.map { it.resolve(name) }.firstOrNull(Files::isExecutable) }

    override suspend fun checkAvailability(): EngineAvailability =
        if (program() != null) EngineAvailability.Available(null)
        else EngineAvailability.Missing("Shadowsocks isn't installed", "Install the package shadowsocks-libev, or shadowsocks-rust if your distribution has it.", installable = true)

    override fun validate(profile: VpnProfile): List<String> = super.validate(profile) + buildList {
        if (!RuntimeFiles(runtime).isAvailable) add("Your session has no private runtime folder (XDG_RUNTIME_DIR), which UniVPN needs to hand over the password safely.")
        if (endpoint(profile.options[FieldKeys.SHADOWSOCKS_TEST]) == null) add("Enter a test address, such as example.com:80.")
        if (profile.options[FieldKeys.SHADOWSOCKS_CIPHER].orEmpty().startsWith("2022-") && program()?.fileName?.toString() == "ss-local") {
            add("This encryption needs shadowsocks-rust. The installed shadowsocks-libev doesn't support it.")
        }
    }

    override suspend fun open(profile: VpnProfile, credentials: CredentialSource): Upstream {
        val server = checkNotNull(profile.server)
        val program = checkNotNull(program())
        val password = credentials.password()
        val port = ServerSocket(0, 1, LocalProxy.LOOPBACK).use { it.localPort }
        val files = RuntimeFiles(runtime)
        try {
            val config = """{"server":${json(server.host)},"server_port":${server.port},"local_address":"127.0.0.1","local_port":$port,""" +
                """"method":${json(profile.options.getValue(FieldKeys.SHADOWSOCKS_CIPHER))},"password":${json(String(password))},"timeout":300}"""
            val file = files.write("shadowsocks.json", config.toByteArray())
            // The shell stops the client when UniVPN closes its input or disappears.
            val process = ProcessBuilder("/bin/sh", "-c", GUARD, "sh", "$program", "-c", "$file")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val upstream = ShadowsocksServer(process, port, checkNotNull(endpoint(profile.options[FieldKeys.SHADOWSOCKS_TEST])))
            return upstream.checked()
        } finally {
            password.fill('\u0000')
            files.close()
        }
    }

    private fun json(text: String) = text.asSequence().joinToString("", "\"", "\"") { c ->
        if (c == '"' || c == '\\' || c < ' ') "\\u%04x".format(c.code) else "$c"
    }

    private companion object {
        const val GUARD = "\"\$@\" & child=\$!; cat >/dev/null; kill \$child"
    }
}

private class ShadowsocksServer(private val process: Process, port: Int, private val target: ServerAddress) : Upstream {
    override val checkEvery: Duration = 5.minutes
    override val isAlive: Boolean get() = process.isAlive
    private val local = Socks5Server(ServerAddress("127.0.0.1", port), login = null)

    override fun open(host: String, port: Int) = local.open(host, port)

    /** The server never answers a wrong password, so only a reply from a website proves that it works. */
    override fun check() {
        waitForClient()
        try {
            open(target.host, checkNotNull(target.port)).use { channel ->
                val timer = Thread.ofVirtual().start {
                    try { Thread.sleep(ANSWER_MILLIS); channel.close() } catch (_: InterruptedException) { }
                }
                try {
                    channel.output.write("HEAD / HTTP/1.1\r\nHost: ${target.host}\r\nConnection: close\r\n\r\n".toByteArray())
                    channel.output.flush()
                    channel.input.byte()
                } finally {
                    timer.interrupt()
                }
            }
        } catch (_: IOException) {
            throw SessionEnded(EndReason.UNREACHABLE, "Nothing came back through the server. It may be offline or blocked, or the password or encryption may be wrong.")
        }
    }

    private fun waitForClient() {
        repeat(START_TRIES) {
            try { return local.check() } catch (_: SessionEnded) { Thread.sleep(START_PAUSE) }
        }
        throw SessionEnded(EndReason.SYSTEM, "The Shadowsocks program on this computer didn't start.")
    }

    override fun close() {
        process.outputStream.close()
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroy()
    }

    private companion object {
        const val ANSWER_MILLIS = 15_000L
        const val START_TRIES = 25
        const val START_PAUSE = 200L
    }
}
