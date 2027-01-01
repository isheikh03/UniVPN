package app.univpn.desktop

import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol
import app.univpn.engine.networkmanager.OpenConnectEngine
import app.univpn.engine.networkmanager.OpenVpnEngine
import app.univpn.engine.networkmanager.PluginEngine
import app.univpn.engine.networkmanager.RouteGuard
import app.univpn.engine.networkmanager.WireGuardEngine
import app.univpn.platform.linux.LinuxPlatformProbe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val SERVER = "vpn.lab.test"
private const val VPN = "10.71.2.10"
private const val DIRECT = "10.71.1.10"
private const val SITE = "http://site.lab.test/"
private const val SITE_ADDRESS = "http://10.71.2.20/"
private const val SECOND_ADDRESS = "http://10.71.2.21/"
private const val SITE6 = "http://[fd71:2::20]/"
private val out = Path.of("/out")
private val PSK = mapOf(SecretName.PRESHARED_KEY to "lab shared key")
private val KILL = mapOf(FieldKeys.KILL_SWITCH to FieldKeys.KILL_ON)

private fun output(vararg command: String): String = ProcessBuilder(*command).redirectErrorStream(true).start().let { p -> p.inputStream.bufferedReader().readText().also { p.waitFor() } }

/** The address the website saw, or null when it can't be reached. */
private fun visit(url: String): String? = output("curl", "-s", "-m", "4", url).takeIf { it.isNotBlank() }
private fun router(command: String) = output("curl", "-s", "-S", "-m", "20", "http://10.71.1.2:8080/$command").also { check("curl:" !in it) { "$command: $it" } }
private fun server(command: String) = output("curl", "-s", "-m", "20", "http://$VPN:8080/$command")

/**
 * Everything a VPN could change. Left out: the empty interface that the OpenConnect plugin leaves behind (also without
 * UniVPN), and the rule for an empty table that strongSwan's service keeps while it runs.
 */
private fun system() = listOf("ip rule", "ip -6 rule", "ip route", "ip -6 route", "ip -br link", "resolvectl dns", "resolvectl domain", "nmcli -t -f NAME connection show")
    .associateWith { command -> output(*command.split(" ").toTypedArray()).lines().map { it.replace(Regex(" expires \\d+sec| hoplimit \\d+"), "").trim() }.filter { it.isNotEmpty() && !Regex("\\bvpn\\d\\b").containsMatchIn(it) && "lookup 210" !in it }.sorted() }

private fun same(before: Map<String, List<String>>, after: Map<String, List<String>>) {
    val changes = before.keys.flatMap { k -> (after.getValue(k) - before.getValue(k).toSet()).map { "$k: + $it" } + (before.getValue(k) - after.getValue(k).toSet()).map { "$k: - $it" } }
    assertEquals(emptyList(), changes, "The system must look like before")
}

/** One VPN server of the lab, and what a client of it can expect. */
private class Kind(
    val name: String, val inside: String, val ipv6: String? = null, val file: String? = null, val protocol: VpnProtocol = VpnProtocol.OPENVPN,
    val values: Map<String, String> = emptyMap(), val secrets: Map<SecretName, String> = emptyMap(), val password: Boolean = true,
) {
    override fun toString() = name
}

private val certificate by lazy { Files.readString(out.resolve("ca.crt")) }
private val kinds by lazy {
    val sam = mapOf(FieldKeys.HOST to SERVER, FieldKeys.USERNAME to "sam")
    listOf(
        Kind("IKEv2", "10.99.1.", ipv6 = "fd71:2::10", protocol = VpnProtocol.IKEV2, values = sam + (FieldKeys.CA_CERTIFICATE to certificate)),
        Kind("IPsec", "10.99.2.", protocol = VpnProtocol.IPSEC, values = sam + (FieldKeys.IPSEC_GROUP to "office"), secrets = PSK),
        Kind("L2TP", "10.99.3.", protocol = VpnProtocol.L2TP, values = sam, secrets = PSK),
        Kind("AnyConnect", "10.99.5.", ipv6 = "fd71:2::10", protocol = VpnProtocol.ANYCONNECT, values = sam + mapOf(FieldKeys.PORT to "4443", FieldKeys.CA_CERTIFICATE to certificate)),
        Kind("Fortinet", "10.99.9.", protocol = VpnProtocol.FORTINET, values = sam + mapOf(FieldKeys.PORT to "4445", FieldKeys.CA_CERTIFICATE to certificate)), // Simulated: see fortinet.py.
        Kind("OpenVPN", "10.99.7.", file = "openvpn.ovpn", values = mapOf(FieldKeys.USERNAME to "sam")),
        Kind("WireGuard", "10.99.8.", ipv6 = "fd71:2::10", file = "wireguard.conf", password = false),
    )
}
private fun kind(name: String) = kinds.first { it.name == name }

private class Session(val dir: Path) {
    val probe = LinuxPlatformProbe()
    val live = LiveApp(
        dir, out, "10.99.", WireGuardEngine(probe), OpenVpnEngine(probe), OpenConnectEngine(probe, dir.resolve("trusted_servers")), *PluginEngine.all(probe).toTypedArray(), killSwitch = RouteGuard(),
    )

    fun profile(kind: Kind, extra: Map<String, String> = emptyMap(), secrets: Map<SecretName, String> = emptyMap(), password: String = "right-Pass1"): ProfileId {
        val all = kind.secrets + (if (kind.password) mapOf(SecretName.PASSWORD to password) else emptyMap()) + secrets
        return if (kind.file != null) live.profile(kind.file, kind.values + extra, all) else live.profile(kind.protocol, kind.values + extra, all)
    }

    fun connect(kind: Kind, extra: Map<String, String> = emptyMap()): ConnectionState.Connected {
        live.connect(profile(kind, extra))
        return live.await<ConnectionState.Connected>(70)
    }

    fun until(what: String, seconds: Int = 60, condition: (ConnectionState) -> Boolean): ConnectionState = runBlocking {
        try {
            withTimeout(seconds.seconds) { live.connections.state.first(condition) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Expected $what, still ${live.connections.state.value}", e)
        }
    }

    fun answer(values: Map<SecretName, String>) = live.connections.answer(values.mapValues { SecretValue.of(it.value) }, false)
}

/**
 * Connects to every kind of server in the closed network of scripts/vpn-lab with all traffic in the tunnel, and records
 * on the router what leaves the client. Runs inside the lab's client; see lab.sh.
 */
@EnabledIfEnvironmentVariable(named = "UNIVPN_LAB", matches = "container")
class LabTest {
    private fun test(name: String, body: Session.() -> Unit) = DynamicTest.dynamicTest(name) {
        router("allow")
        val dir = Files.createTempDirectory("lab")
        val before = system()
        val session = Session(dir)
        var problem: Throwable? = null
        try {
            session.body()
        } catch (e: Throwable) {
            problem = e
        }
        try {
            router("allow")
            session.live.close()
            var after = system()
            val end = System.nanoTime() + 10_000_000_000
            while (after != before && System.nanoTime() < end) { Thread.sleep(300); after = system() }
            same(before, after)
            assertEquals(DIRECT, visit(SITE))
        } catch (e: Throwable) {
            if (problem == null) problem = e else problem.addSuppressed(e)
        }
        problem?.let { throw it }
    }

    private fun each(what: String, chosen: List<Kind> = kinds, body: Session.(Kind) -> Unit) = chosen.map { kind -> test("$kind: $what") { body(kind) } }

    @TestFactory
    fun tests(): List<DynamicTest> = (connections() + refusals() + killSwitch() + options())
        .filter { t -> Lab.filter.isEmpty() || Lab.filter.any { it.lowercase() in t.displayName.lowercase() } }

    private fun connections() = each("carries everything and leaves nothing behind") { kind ->
        assertEquals(DIRECT, visit(SITE))
        val connected = connect(kind)
        // First show that the recording works.
        router("capture")
        output("ping", "-c", "1", "-W", "1", "-I", "eth0", "10.71.2.20")
        assertTrue("10.71.2.20" in router("leaked"))
        router("capture")
        println("      ${connected.tunnel}")
        assertTrue(connected.tunnel.addresses.any { it.startsWith(kind.inside) })
        assertTrue(connected.tunnel.carriesInternet)
        assertFalse(connected.tunnel.ipv6Bypasses)
        assertEquals(listOf("10.99.0.1"), connected.tunnel.dns)
        assertEquals(VPN, visit(SITE))
        assertEquals(kind.ipv6, visit(SITE6), "IPv6 goes through the VPN or nowhere")
        assertEquals("", router("leaked"), "Nothing goes around the VPN")
        until("traffic counters") { it is ConnectionState.Connected && (it.stats?.receivedBytes ?: 0) > 0 && (it.stats?.sentBytes ?: 0) > 0 }
        live.disconnect()
        assertEquals(DIRECT, visit(SITE))
        assertEquals(ConnectionOutcome.COMPLETED, live.history().single().outcome)
    } + test("OpenVPN: a file in Sophos's format, with the code right after the password") {
        live.connect(live.profile("sophos.ovpn", mapOf(FieldKeys.USERNAME to "sam"), emptyMap()))
        live.await<ConnectionState.NeedsInput>()
        answer(mapOf(SecretName.PASSWORD to "right-Pass1"))
        until("the sign-in again") { it is ConnectionState.NeedsInput && it.prompt.rejected }
        answer(mapOf(SecretName.PASSWORD to "right-Pass1123456"))
        assertTrue(live.await<ConnectionState.Connected>().tunnel.addresses.any { it.startsWith("10.99.10.") })
        assertEquals(VPN, visit(SITE))
    } + test("OpenVPN: a server that only offers its own network gets nothing else") {
        live.app.websites = { visit(SITE) != null }
        live.connect(live.profile("office.ovpn", mapOf(FieldKeys.USERNAME to "sam"), mapOf(SecretName.PASSWORD to "right-Pass1")))
        val first = live.await<ConnectionState.Connected>().tunnel.also { println("      $it") }
        assertTrue(first.carriesInternet && first.ownNetworks, "NetworkManager sends everything there at first")
        assertNull(visit(SITE_ADDRESS))
        val began = System.nanoTime()
        val tunnel = (until("the change") { it is ConnectionState.Connected && !it.tunnel.carriesInternet } as ConnectionState.Connected).tunnel
        println("      changed after ${(System.nanoTime() - began) / 1_000_000_000} s: $tunnel")
        assertEquals(DIRECT, visit(SITE))
        assertEquals(DIRECT, visit(SITE_ADDRESS))
        assertTrue(live.ping("10.99.12.1"), "Its own network is reached through the VPN")
        // What NetworkManager's check for internet access does: calls into the tunnel that nobody answers.
        repeat(6) { output("curl", "-s", "-m", "4", "--interface", checkNotNull(tunnel.device), SITE_ADDRESS) }
        assertEquals(true, (live.connections.state.value as ConnectionState.Connected).stats?.responding)
        assertFalse(live.app.models.dashboard.state.value.noWebsites)

        // From now on it is right from the start.
        live.disconnect()
        live.connect(live.app.models.profiles.state.value.all.single().id)
        assertFalse(live.await<ConnectionState.Connected>().tunnel.carriesInternet)
    } + test("OpenVPN: refuses a server that isn't the firewall in Sophos's file") {
        val changed = Files.createTempDirectory("sophos").resolve("other.ovpn")
        Files.writeString(changed, Files.readString(out.resolve("sophos.ovpn")).replace("CN=Appliance_Certificate", "CN=Somebody"))
        live.connect(live.profile(changed.toString(), mapOf(FieldKeys.USERNAME to "sam"), mapOf(SecretName.PASSWORD to "right-Pass1123456")))
        println("      " + (until("a failure", 90) { it is ConnectionState.Connected || it is ConnectionState.NeedsInput || it is ConnectionState.Failed } as ConnectionState.Failed).reason)
        assertEquals(DIRECT, visit(SITE))
    } + test("AnyConnect: asks for a one-time code, and again after a wrong one") {
        live.connect(profile(kind("AnyConnect"), mapOf(FieldKeys.PORT to "4444")))
        val name = live.await<ConnectionState.NeedsInput>().prompt.also { println("      ${it.message} ${it.fields}") }.fields.single().name
        answer(mapOf(name to "000000"))
        until("the sign-in again") { it is ConnectionState.NeedsInput && it.prompt.rejected }
        answer(mapOf(SecretName.PASSWORD to "right-Pass1"))
        until("the second code") { it is ConnectionState.NeedsInput && !it.prompt.rejected }
        answer(mapOf(name to code()))
        live.await<ConnectionState.Connected>()
        assertEquals(VPN, visit(SITE))
    } + test("Fortinet: asks for a one-time code, and again after a wrong one") {
        live.connect(profile(kind("Fortinet"), mapOf(FieldKeys.FORTINET_REALM to "code")))
        val name = live.await<ConnectionState.NeedsInput>().prompt.also { println("      ${it.message} ${it.fields}") }.fields.single().name
        answer(mapOf(name to "000000"))
        until("the sign-in again") { it is ConnectionState.NeedsInput && it.prompt.rejected }
        answer(mapOf(SecretName.PASSWORD to "right-Pass1"))
        until("the second code") { it is ConnectionState.NeedsInput && !it.prompt.rejected }
        answer(mapOf(name to "123456"))
        live.await<ConnectionState.Connected>()
        assertEquals(VPN, visit(SITE))
    } + test("Fortinet: a certificate nobody vouches for must be confirmed once") {
        val unknown = mapOf(FieldKeys.CA_CERTIFICATE to "")
        val id = profile(kind("Fortinet"), unknown)
        live.connect(id)
        val prompt = live.await<ConnectionState.NeedsInput>().prompt.also { println("      ${it.message}") }
        assertEquals("Is this the right server?", prompt.question)
        assertNull(visit(SITE)?.takeIf { it != DIRECT })
        answer(emptyMap())
        live.await<ConnectionState.Connected>()
        assertEquals(VPN, visit(SITE))
        live.connections.disconnect()
        until("the end") { !it.isActive }

        // The code comes after the certificate, whose problem openconnect mentions again. That must not look like a refusal.
        live.connect(profile(kind("Fortinet"), unknown + (FieldKeys.FORTINET_REALM to "code")))
        val name = live.await<ConnectionState.NeedsInput>().prompt.also { assertNull(it.question, it.message) }.fields.single().name
        answer(mapOf(name to "123456"))
        live.await<ConnectionState.Connected>()
        live.connections.disconnect()
        until("the end") { !it.isActive }

        val trusted = dir.resolve("trusted_servers")
        Files.writeString(trusted, Files.readString(trusted).replace(Regex("sha256:.*"), "sha256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        live.connect(id)
        val failed = until("a refusal") { it is ConnectionState.Failed || it is ConnectionState.NeedsInput || it is ConnectionState.Connected }
        println("      ${(failed as ConnectionState.Failed).reason}")
        assertTrue("has changed" in failed.reason)
    } + test("Fortinet: a gateway that only offers some networks leaves the rest alone") {
        val tunnel = connect(kind("Fortinet"), mapOf(FieldKeys.FORTINET_REALM to "split")).tunnel
        println("      $tunnel")
        println(output("sh", "-c", "ip rule; ip route; ip -6 route; resolvectl dns; resolvectl domain"))
        assertTrue(!tunnel.carriesInternet)
        assertEquals("", output("sh", "-c", "ip route get 10.99.9.1 | grep -q 10.99.9.40 || echo elsewhere").trim())
        assertEquals(DIRECT, visit(SITE))
        assertEquals(DIRECT, visit(SITE_ADDRESS))
    } + test("Fortinet: uses the realm") {
        assertEquals(listOf("10.99.9.20"), connect(kind("Fortinet"), mapOf(FieldKeys.FORTINET_REALM to "office")).tunnel.addresses)
    }

    private fun code(): String {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec("12345678901234567890".toByteArray(), "HmacSHA1")) }
        val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(Instant.now().epochSecond / 30).array())
        return "%06d".format((ByteBuffer.wrap(hash).getInt(hash.last().toInt() and 15) and Int.MAX_VALUE) % 1_000_000)
    }

    private fun refusals() = each("asks again after a wrong password", kinds.filter { it.password }) { kind ->
        live.connect(profile(kind, password = "wrong"))
        val prompt = live.await<ConnectionState.NeedsInput>(70).prompt
        assertTrue(prompt.rejected)
        println("      ${prompt.message}")
        answer(mapOf(SecretName.PASSWORD to "right-Pass1"))
        live.await<ConnectionState.Connected>(70)
        assertEquals(VPN, visit(SITE))
    } + each("a server that can't be reached") { kind ->
        router("drop")
        live.connect(profile(kind))
        println("      " + (until("a failure", 90) { it is ConnectionState.Connected || it is ConnectionState.NeedsInput || it is ConnectionState.Failed } as ConnectionState.Failed).reason)
        assertNull(visit(SITE)?.takeIf { it != DIRECT })
    } + each("an untrusted certificate", kinds.filter { FieldKeys.CA_CERTIFICATE in it.values }) { kind ->
        live.connect(profile(kind, mapOf(FieldKeys.CA_CERTIFICATE to Files.readString(out.resolve("other.crt")))))
        neverConnected(kind)
    } + each("a certificate for another name", kinds.filter { FieldKeys.CA_CERTIFICATE in it.values }) { kind ->
        val values = if (kind.protocol == VpnProtocol.IKEV2) mapOf(FieldKeys.REMOTE_ID to "other.lab.test") else mapOf(FieldKeys.HOST to "other.lab.test")
        live.connect(profile(kind, values))
        neverConnected(kind)
    } + each("a wrong shared key", kinds.filter { SecretName.PRESHARED_KEY in it.secrets }) { kind ->
        live.connect(profile(kind, secrets = mapOf(SecretName.PRESHARED_KEY to "wrong")))
        neverConnected(kind)
    }

    /** The IKEv2 and IPsec plugins report a wrong certificate or shared key like a wrong password, so the user is asked again. */
    private fun Session.neverConnected(kind: Kind) {
        val end = until("an end", 90) { it is ConnectionState.Connected || it is ConnectionState.NeedsInput || it is ConnectionState.Failed }
        println("      " + ((end as? ConnectionState.Failed)?.reason ?: (end as ConnectionState.NeedsInput).prompt.message))
        assertTrue(end is ConnectionState.Failed || kind.name in listOf("IKEv2", "IPsec"))
    }

    private fun killSwitch() = each("the kill switch holds when the VPN ends") { kind ->
        router("capture")
        val connected = connect(kind, KILL)
        assertTrue(connected.tunnel.killSwitch && connected.tunnel.carriesInternet)
        assertEquals(VPN, visit(SITE))
        assertEquals(kind.ipv6, visit(SITE6))
        // Someone turns the VPN off outside UniVPN.
        output("nmcli", "connection", "down", "UniVPN: ${live.app.models.profiles.state.value.all.single().name}")
        until("the end") { !it.isActive }
        for (url in listOf(SITE, SITE_ADDRESS, SITE6)) assertNull(visit(url), url)
        assertEquals("", output("curl", "-s", "-m", "3", "http://10.71.1.2:8080/nothing").removePrefix("unknown"), "The own network stays reachable")
        assertTrue(live.connections.internetBlocked.value)
        val leaks = router("leaked").lines().filter { it.isNotBlank() && !(SERVER in it && "10.71.1.2.53" in it) }
        assertEquals(emptyList(), leaks, "Only the server's own name was looked up outside")

        live.connect(live.app.models.profiles.state.value.all.single().id)
        until("the VPN again", 70) { it is ConnectionState.Connected || it is ConnectionState.Failed }
        assertEquals(VPN, visit(SITE))
        output("nmcli", "connection", "down", "UniVPN: ${live.app.models.profiles.state.value.all.single().name}")
        until("the end") { !it.isActive }
        runBlocking { live.connections.unblock() }
        assertEquals(DIRECT, visit(SITE))
    } + each("the kill switch holds while the server is gone, and the VPN comes back") { kind ->
        connect(kind, KILL)
        assertEquals(VPN, visit(SITE))
        router("capture")
        if (kind.name !in listOf("L2TP", "AnyConnect", "Fortinet")) {
            // These wait for the server, or make a new session themselves.
            router("drop")
            val end = System.nanoTime() + 40_000_000_000
            while (System.nanoTime() < end && (live.connections.state.value as? ConnectionState.Connected)?.stats?.responding != false) visit(SITE)
        } else {
            // The server says goodbye, and can't be reached when the client tries again.
            server("hangup")
            until("reconnecting") { it.phase == ConnectionPhase.RECONNECTING }
            router("drop")
        }
        for (url in listOf(SITE, SITE_ADDRESS, SITE6)) assertNull(visit(url), url)
        assertTrue(live.connections.internetBlocked.value)
        router("allow")
        val end = System.nanoTime() + 120_000_000_000
        var seen: String? = null
        while (seen == null && System.nanoTime() < end) { seen = visit(SITE); Thread.sleep(500) }
        assertEquals(VPN, seen)
        assertEquals("", router("leaked"))
    } + test("the kill switch survives a crash until the user unblocks") {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "app.univpn.desktop.LiveCrashKt", "$out/wireguard.conf", "kill-switch")
            .redirectErrorStream(true).start()
        try {
            assertTrue(process.inputStream.bufferedReader().lineSequence().any { it == "CONNECTED" })
            assertEquals(VPN, visit(SITE))
            router("capture")
        } finally {
            process.destroyForcibly().waitFor()
        }
        Thread.sleep(2_000)
        for (url in listOf(SITE, SITE_ADDRESS, SITE6)) assertNull(visit(url), url)
        assertEquals("", router("leaked"))
        runBlocking { live.connections.recover() }
        assertTrue(live.connections.internetBlocked.value, "The next start finds it")
        runBlocking { live.connections.unblock() }
        assertEquals(DIRECT, visit(SITE))
    } + test("replacing the kill switch many times doesn't upset NetworkManager") {
        val before = output("pidof", "NetworkManager")
        assertTrue(before.isNotBlank())
        val guard = RouteGuard()
        runBlocking {
            repeat(100) {
                guard.enable(listOf(VPN), emptyList())
                assertNull(visit(SITE_ADDRESS))
            }
            guard.disable()
        }
        assertEquals(before, output("pidof", "NetworkManager"))
        assertEquals("", output("sh", "-c", "nmcli -t -f DEVICE device | grep univpn"))
    } + test("a first attempt that fails doesn't leave the internet blocked") {
        router("drop")
        live.connect(profile(kind("WireGuard"), KILL))
        until("a failure", 90) { it is ConnectionState.Failed }
        assertFalse(live.connections.internetBlocked.value)
        assertEquals(DIRECT, visit(SITE_ADDRESS))
    }

    private fun options() = each("networks outside the VPN") { kind ->
        for (extra in listOf(emptyMap(), KILL)) {
            connect(kind, extra + (FieldKeys.NET_EXCLUDE to "10.71.2.21"))
            assertEquals(VPN, visit(SITE_ADDRESS))
            assertEquals(DIRECT, visit(SECOND_ADDRESS))
            live.disconnect()
        }
    } + each("only chosen networks in the VPN", kinds.filter { it.name != "WireGuard" }) { kind ->
        val connected = connect(kind, mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY, FieldKeys.NET_INCLUDE to "10.71.2.21"))
        assertFalse(connected.tunnel.carriesInternet)
        assertEquals(DIRECT, visit(SITE_ADDRESS))
        assertEquals(VPN, visit(SECOND_ADDRESS))
        assertEquals("fd71:1::10", visit(SITE6))
    } + each("own DNS servers", kinds.filter { it.name != "WireGuard" }) { kind ->
        val connected = connect(kind, mapOf(FieldKeys.NET_DNS to "10.71.2.21"))
        router("capture")
        assertEquals(listOf("10.71.2.21"), connected.tunnel.dns)
        assertEquals(VPN, visit("http://custom.lab.test/"), "Only this server knows the name")
        assertEquals("", router("leaked"))
    } + each("IPv6 outside the VPN if the user wants that", kinds.filter { it.ipv6 == null }) { kind ->
        assertTrue(connect(kind, mapOf(FieldKeys.NET_IPV6 to FieldKeys.IPV6_ALLOW)).tunnel.ipv6Bypasses)
        assertEquals("fd71:1::10", visit(SITE6))
    } + test("WireGuard: IPv6 is blocked if the VPN has none") {
        assertFalse(connect(Kind("WireGuard", "10.99.8.", file = "wireguard4.conf", password = false)).tunnel.ipv6Bypasses)
        assertNull(visit(SITE6))
    }
}

/** SSTP needs a kernel module, so this runs in a small virtual machine next to the lab. */
@EnabledIfEnvironmentVariable(named = "UNIVPN_LAB", matches = "vm")
class LabSstpTest {
    private val host = "sstp.lab.test"
    private fun kind(authority: String = "ca.crt") = Kind(
        "SSTP", "10.99.4.", protocol = VpnProtocol.SSTP, values = mapOf(FieldKeys.HOST to host, FieldKeys.USERNAME to "sam", FieldKeys.CA_CERTIFICATE to Files.readString(out.resolve(authority))),
    )

    private fun test(name: String, body: Session.() -> Unit) = DynamicTest.dynamicTest(name) {
        val before = system()
        val session = Session(Files.createTempDirectory("lab"))
        try {
            session.body()
        } finally {
            session.live.close()
        }
        Thread.sleep(1_000)
        same(before, system())
    }

    @TestFactory
    fun tests() = listOf(
        test("SSTP: carries everything and leaves nothing behind") {
            val direct = visit(SITE)
            val connected = connect(kind())
            println("      ${connected.tunnel}")
            assertTrue(connected.tunnel.carriesInternet)
            assertTrue(connected.tunnel.addresses.any { it.startsWith("10.99.4.") })
            assertEquals("10.71.2.11", visit(SITE_ADDRESS))
            live.disconnect()
            assertEquals(direct, visit(SITE))
        },
        test("SSTP: asks again after a wrong password") {
            live.connect(profile(kind(), password = "wrong"))
            assertTrue(live.await<ConnectionState.NeedsInput>(70).prompt.rejected)
            answer(mapOf(SecretName.PASSWORD to "right-Pass1"))
            live.await<ConnectionState.Connected>(70)
        },
        test("SSTP: refuses an untrusted certificate") {
            live.connect(profile(kind("other.crt")))
            println("      " + (until("a failure", 90) { it is ConnectionState.Connected || it is ConnectionState.NeedsInput || it is ConnectionState.Failed } as ConnectionState.Failed).reason)
        },
        test("SSTP: refuses a certificate for another name") {
            live.connect(profile(kind(), mapOf(FieldKeys.HOST to "10.71.2.11")))
            val end = until("a failure", 90) { it is ConnectionState.Connected || it is ConnectionState.NeedsInput || it is ConnectionState.Failed }
            println("      " + (end as ConnectionState.Failed).reason)
        },
        test("SSTP: a server that can't be reached") {
            live.connect(profile(kind(), mapOf(FieldKeys.PORT to "4")))
            val end = until("a failure", 90) { it is ConnectionState.Connected || it is ConnectionState.NeedsInput || it is ConnectionState.Failed }
            println("      " + (end as ConnectionState.Failed).reason)
        },
        test("SSTP: networks outside the VPN") {
            val direct = visit(SITE)
            connect(kind(), mapOf(FieldKeys.NET_EXCLUDE to "10.71.2.21"))
            assertEquals("10.71.2.11", visit(SITE_ADDRESS))
            assertEquals(direct, visit(SECOND_ADDRESS))
        },
    )
}
