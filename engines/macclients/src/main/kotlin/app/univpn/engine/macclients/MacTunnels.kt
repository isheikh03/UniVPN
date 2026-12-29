package app.univpn.engine.macclients

import app.univpn.platform.macos.MacException
import app.univpn.platform.macos.TunnelDns
import app.univpn.platform.macos.TunnelPlan
import app.univpn.platform.macos.TunnelSetup
import java.io.IOException
import java.net.InetAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Runs the official WireGuard and OpenVPN with administrator rights. [folder] is only open to the administrator.
 * [wireGuard] comes with UniVPN. OpenVPN is the one that the user installed.
 */
internal class MacTunnels(
    private val folder: Path, private val wireGuard: Path?, private val openVpn: List<Path> = OPENVPN,
    private val lines: Path = Path.of("/var/run/wireguard"),
    private val setUp: (String, TunnelPlan) -> List<String> = TunnelSetup::apply,
) : Tunnels {
    private val names = TunnelDns()
    private val record = folder.resolve("running")
    private val controlLine = folder.resolve("openvpn.sock")
    private var process: Process? = null
    private var device: String? = null
    private var server: InetAddress? = null
    private var conversation: Thread? = null
    @Volatile private var control: SocketChannel? = null

    init {
        endLeftover()
    }

    override fun wireGuard(settings: List<String>, plan: TunnelPlan): Pair<String, List<String>> {
        stop()
        val nameFile = folder.resolve("interface")
        Files.deleteIfExists(nameFile)
        val running = start(listOf("${wireGuard ?: throw IOException("WireGuard is missing")}", "-f", "utun"), mapOf("WG_TUN_NAME_FILE" to "$nameFile", "LOG_LEVEL" to "error")) {
            it.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        }
        try {
            val name = waitFor(running) { if (Files.exists(nameFile)) Files.readString(nameFile).trim().takeIf { it.isNotEmpty() && Files.exists(lines.resolve("$it.sock")) } else null }
                ?: throw IOException("WireGuard didn't start")
            device = name
            if (tell(name, "set=1\n${settings.joinToString("\n")}\n\n")["errno"] != "0") throw IOException("WireGuard didn't accept the settings")
            return name to setUp(name, plan)
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    override fun counters(): Triple<Long, Long, Long> {
        val name = device
        if (name == null || process?.isAlive != true) throw IOException("ended")
        var received = 0L
        var sent = 0L
        var answered = 0L
        tell(name, "get=1\n\n") { (key, value) ->
            when (key) {
                "rx_bytes" -> received += value.toLong()
                "tx_bytes" -> sent += value.toLong()
                "last_handshake_time_sec" -> answered = maxOf(answered, value.toLong())
            }
        }
        return Triple(received, sent, answered)
    }

    /** https://www.wireguard.com/xplatform/ */
    private fun tell(name: String, text: String, each: (Pair<String, String>) -> Unit = {}): Map<String, String> = SocketChannel.open(StandardProtocolFamily.UNIX).use { line ->
        line.connect(UnixDomainSocketAddress.of(lines.resolve("$name.sock")))
        val bytes = ByteBuffer.wrap(text.toByteArray())
        while (bytes.hasRemaining()) line.write(bytes)
        // The answer ends with an empty line. Values that come more than once are only of interest to [each].
        Channels.newInputStream(line).bufferedReader().lineSequence().takeWhile(String::isNotEmpty).map { it.substringBefore('=') to it.substringAfter('=', "") }.onEach(each).toMap()
    }

    override fun openVpn(config: String, say: (String?) -> Unit) {
        stop()
        val program = MacHelper.find(openVpn) ?: throw IOException("OpenVPN is missing")
        Files.deleteIfExists(controlLine)
        // This is all it reads: the settings come through its input, and nothing of them is ever in a file. It may only start
        // what sets up its own interface and routes, and never the script for name servers that some versions bring along.
        val own = "ignore-unknown-option dns-updown\ndns-updown disable\nscript-security 1\nsuppress-timestamps\n" +
            "management \"$controlLine\" unix\nmanagement-hold\nmanagement-query-passwords\nmanagement-signal\nmanagement-up-down\n"
        val running = start(listOf("$program", "--config", "/dev/stdin"), mapOf("PATH" to "/usr/bin:/bin:/usr/sbin:/sbin")) { it.redirectErrorStream(true) }
        try {
            running.outputStream.use { it.write((own + config).toByteArray()) }
        } catch (_: IOException) {
            // It ended before it had read everything. What it wrote says why.
        }
        // What it writes before its control line is open is usually a complaint about the settings. Later the same things come through that line.
        val early = Thread.ofPlatform().daemon().name("openvpn-output").start {
            try {
                running.inputStream.bufferedReader(Charsets.ISO_8859_1).forEachLine { if (control == null) say(">LOG:0,,$it") }
            } catch (_: IOException) {
                // It was ended.
            }
        }
        conversation = Thread.ofPlatform().daemon().name("openvpn-control").start {
            try {
                follow(running, say)
            } catch (_: IOException) {
                // It has ended.
            } finally {
                running.destroy()
                early.join(LAST_WORDS)
                say(null)
            }
        }
    }

    private fun follow(running: Process, say: (String?) -> Unit) {
        val line = waitFor(running) {
            val next = SocketChannel.open(StandardProtocolFamily.UNIX)
            try { next.also { it.connect(UnixDomainSocketAddress.of(controlLine)) } } catch (_: IOException) { next.close(); null }
        } ?: return
        line.use {
            control = line
            Channels.newInputStream(line).bufferedReader().forEachLine { text ->
                // >STATE:time,CONNECTED,SUCCESS,own address,address of the server,…
                if (text.startsWith(">STATE:")) text.split(',').takeIf { it.getOrNull(1) == "CONNECTED" }?.getOrNull(4)?.let { server = literal(it) }
                say(text)
            }
        }
    }

    override fun control(command: ByteArray) {
        try {
            control?.let { line ->
                val bytes = ByteBuffer.wrap(command + '\n'.code.toByte())
                while (bytes.hasRemaining()) line.write(bytes)
                bytes.array().fill(0)
            }
        } catch (_: IOException) {
            // It has ended, which the end of its line says too.
        } finally {
            command.fill(0)
        }
    }

    override fun dns(device: String, servers: List<String>, domains: List<String>) {
        if (process?.isAlive != true) throw IOException("ended")
        names.set(device, servers, domains)
    }

    override fun stop() {
        names.close()
        process?.let { running ->
            running.destroy()
            if (!running.waitFor(PATIENCE, TimeUnit.SECONDS)) {
                running.destroyForcibly().waitFor(PATIENCE, TimeUnit.SECONDS)
                // Everything else has gone with its interface.
                server?.let { try { TunnelSetup.removeRoute(it) } catch (_: MacException) { /* It changes nothing for the user's network. */ } }
            }
        }
        // Its last word has to come before the next VPN says anything.
        conversation?.join()
        device?.let { Files.deleteIfExists(lines.resolve("$it.sock")) }
        Files.deleteIfExists(controlLine)
        Files.deleteIfExists(record)
        process = null
        conversation = null
        device = null
        server = null
        control = null
    }

    private fun start(command: List<String>, variables: Map<String, String>, prepare: (ProcessBuilder) -> Unit): Process {
        val builder = ProcessBuilder(command).directory(folder.toFile()).also(prepare)
        builder.environment().apply { clear(); putAll(variables) }
        return builder.start().also { process = it; Files.writeString(record, identity(it.toHandle())) }
    }

    /** Null when the program ends before, or never gets ready. */
    private fun <T : Any> waitFor(running: Process, ready: () -> T?): T? {
        repeat(TRIES) {
            ready()?.let { return it }
            if (!running.isAlive) return null
            Thread.sleep(PAUSE)
        }
        return null
    }

    /** If this helper was killed, the VPN went on without it. */
    private fun endLeftover() {
        if (Files.notExists(record)) return
        val known = Files.readString(record)
        known.substringBefore(' ').toLongOrNull()?.let(ProcessHandle::of)?.filter { identity(it) == known }?.ifPresent {
            it.destroyForcibly()
            it.onExit().get(PATIENCE, TimeUnit.SECONDS)
        }
        Files.deleteIfExists(record)
    }

    /** macOS gives the numbers of ended programs to new ones, so the time of the start belongs to it. */
    private fun identity(program: ProcessHandle) = "${program.pid()} ${program.info().startInstant().map { it.toEpochMilli() }.orElse(0)}"

    private fun literal(text: String): InetAddress? = try { InetAddress.ofLiteral(text) } catch (_: IllegalArgumentException) { null }

    companion object {
        /** Next to UniVPN's own program file. */
        const val WIREGUARD = "wireguard-go"

        /** Homebrew on both kinds of Mac, and MacPorts. */
        val OPENVPN = listOf("/opt/homebrew/sbin/openvpn", "/usr/local/sbin/openvpn", "/opt/local/sbin/openvpn").map(Path::of)
        private const val TRIES = 200
        private const val PAUSE = 50L
        private const val PATIENCE = 6L
        private const val LAST_WORDS = 1_000L
    }
}
