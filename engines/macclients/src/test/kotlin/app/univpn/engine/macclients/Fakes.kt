package app.univpn.engine.macclients

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.WaysOut
import app.univpn.platform.macos.AdministratorLine
import app.univpn.platform.macos.TunnelPlan
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Notes what it is asked for and changes nothing. */
internal class FakeTunnels(private val answers: Boolean = true) : Tunnels {
    val calls = CopyOnWriteArrayList<String>()
    @Volatile var plan: TunnelPlan? = null
    @Volatile var settings = emptyList<String>()
    @Volatile var left = emptyList<String>()
    @Volatile var running = false
    private var received = 0L

    override fun wireGuard(settings: List<String>, plan: TunnelPlan): Pair<String, List<String>> {
        calls += "wireguard"
        this.settings = settings
        this.plan = plan
        running = true
        return "utun5" to left
    }

    override fun counters(): Triple<Long, Long, Long> {
        if (!running) throw IOException("ended")
        if (answers) received += 100
        return Triple(received, 200, if (answers) 1_700_000_000 else 0)
    }

    override fun openVpn(config: String, say: (String?) -> Unit) {
        calls += "openvpn $config"
        say(">HOLD:Waiting")
        say(null)
    }

    override fun control(command: ByteArray) { calls += "control ${String(command)}" }
    override fun dns(device: String, servers: List<String>, domains: List<String>) { calls += "dns $device $servers $domains" }
    override fun stop() { calls += "stop"; running = false }
}

/** The two ends of the line that macOS makes, and the helper working at the other one. */
internal fun line(tunnels: Tunnels): AdministratorLine {
    val folder = Files.createTempDirectory("helper")
    val address = UnixDomainSocketAddress.of(folder.resolve("line"))
    val (own, other) = ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
        server.bind(address)
        SocketChannel.open(address) to server.accept()
    }
    Files.delete(address.path)
    Files.delete(folder)
    Thread.ofPlatform().daemon().start { other.use { VpnHelper(Channels.newInputStream(it), Output(it), tunnels).serve() } }
    return AdministratorLine(Channels.newInputStream(own), Output(own)) { own.shutdownOutput() }
}

/** Unlike Java's own stream, this one can write while another thread reads. */
private class Output(private val channel: SocketChannel) : java.io.OutputStream() {
    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val all = java.nio.ByteBuffer.wrap(bytes, offset, length)
        while (all.hasRemaining()) channel.write(all)
    }
}

internal class Stored(private vararg val secrets: Pair<SecretName, String>) : CredentialSource {
    override val rejected = false
    override suspend fun stored(name: SecretName) = secrets.toMap()[name]?.let(SecretValue::of)
    override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
}

internal class FakeProbe(var ways: WaysOut) : PlatformProbe {
    override fun platformInfo() = PlatformInfo("macOS", "26.1", "Apple silicon", null)
    override suspend fun checks() = emptyList<SystemCheck>()
    override suspend fun vpnSupport() = emptyList<SystemCheck>()
    override suspend fun waysOut() = ways
}

internal fun profile(protocol: VpnProtocol, options: Map<String, String> = emptyMap(), config: String? = null, secrets: Set<SecretName> = emptySet()) =
    VpnProfile(ProfileId.new(), "Office", protocol, null, "tester", null, false, false, options, config, secrets, Instant.EPOCH, Instant.EPOCH, null)
