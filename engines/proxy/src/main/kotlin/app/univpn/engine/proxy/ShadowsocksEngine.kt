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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Runs an installed Shadowsocks client as a separate program and forwards connections to it.
 * The password never gets into its command line.
 */
class ShadowsocksEngine(systemProxy: SystemProxy, private val clients: ShadowsocksClients, tick: Duration = TICK) : TunnelEngine(systemProxy, tick) {
    override val id = "shadowsocks"
    override val displayName = "Shadowsocks"
    override val protocols = setOf(VpnProtocol.SHADOWSOCKS)

    override suspend fun checkAvailability(): EngineAvailability = if (clients.program() != null) EngineAvailability.Available(null) else clients.missing

    override fun validate(profile: VpnProfile): List<String> = super.validate(profile) + buildList {
        clients.problem?.let(::add)
        if (endpoint(profile.options[FieldKeys.SHADOWSOCKS_TEST]) == null) add("Enter a test address, such as example.com:80.")
        if (profile.options[FieldKeys.SHADOWSOCKS_CIPHER].orEmpty().startsWith("2022-") && clients.program()?.fileName?.toString() == "ss-local") {
            add("This encryption needs shadowsocks-rust. The installed shadowsocks-libev doesn't support it.")
        }
    }

    override suspend fun open(profile: VpnProfile, credentials: CredentialSource): Upstream {
        val server = checkNotNull(profile.server)
        val program = checkNotNull(clients.program())
        val password = credentials.password()
        val port = ServerSocket(0, 1, LocalProxy.LOOPBACK).use { it.localPort }
        val files = RuntimeFiles(clients.runtime)
        try {
            val process = clients.start(program, password, files) { secret ->
                """{"server":${json(server.host)},"server_port":${server.port},"local_address":"127.0.0.1","local_port":$port,""" +
                    """"method":${json(profile.options.getValue(FieldKeys.SHADOWSOCKS_CIPHER))},"password":${json(secret)},"timeout":300}"""
            }
            return ShadowsocksServer(process, clients::stop, port, checkNotNull(endpoint(profile.options[FieldKeys.SHADOWSOCKS_TEST]))).checked()
        } finally {
            password.fill('\u0000')
            files.close()
        }
    }

    private fun json(text: String) = text.asSequence().joinToString("", "\"", "\"") { c ->
        if (c == '"' || c == '\\' || c < ' ') "\\u%04x".format(c.code) else "$c"
    }
}

private class ShadowsocksServer(private val process: Process, private val stop: (Process) -> Unit, port: Int, private val target: ServerAddress) : Upstream {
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

    override fun close() = stop(process)

    private companion object {
        const val ANSWER_MILLIS = 15_000L
        const val START_TRIES = 25
        const val START_PAUSE = 200L
    }
}
