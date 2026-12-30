package app.univpn.engine.windowsclients

import app.univpn.engine.EndReason
import app.univpn.engine.clients.Block
import app.univpn.platform.windows.AdapterPlan
import app.univpn.platform.windows.WindowsException
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenConnectForWindowsTest {
    @TempDir
    lateinit var dir: Path

    private fun request(
        protocol: String = "fortinet", gateway: String = "https://vpn.example.com:10443/", resolve: String? = "vpn.example.com:192.0.2.9", cookie: String = "SVPNCOOKIE=abc; x=1",
        all: Boolean = true, stopIpv6: Boolean = false, include: List<String> = emptyList(), exclude: List<String> = emptyList(), dns: List<String> = emptyList(),
    ) = OpenConnectRequest(protocol, gateway, "pin-sha256:abc+/=", resolve, cookie, all, stopIpv6, include, exclude, dns)

    private val offer = mapOf(
        "TUNIDX" to "12", "VPNGATEWAY" to "192.0.2.9", "INTERNAL_IP4_ADDRESS" to "10.9.0.5", "INTERNAL_IP4_NETMASKLEN" to "24", "INTERNAL_IP4_MTU" to "1400",
        "INTERNAL_IP4_DNS" to "10.9.0.1 10.9.0.2", "CISCO_DEF_DOMAIN" to "corp.example.com",
        "CISCO_SPLIT_INC" to "1", "CISCO_SPLIT_INC_0_ADDR" to "10.20.0.0", "CISCO_SPLIT_INC_0_MASKLEN" to "16",
    )

    /** Names no networks. */
    private val everything = offer.filterKeys { !it.startsWith("CISCO_SPLIT_INC") }

    private fun carries(plan: AdapterPlan, address: String): Boolean {
        val target = Block.of(address)
        return plan.networks.map(Block::of).any { it.size == target.size && it.without(target) != listOf(it) }
    }

    @Test
    fun `the request arrives as it was, and the secret is never an argument`() {
        val sent = request(include = listOf("10.0.0.0/8"), dns = listOf("9.9.9.9"))
        val lines = sent.lines().iterator()
        val read = assertNotNull(OpenConnectRequest.read { if (lines.hasNext()) lines.next() else null })
        assertEquals(sent.lines(), read.lines())
        assertNull(read.problem)
        assertFalse(read.arguments("network.js").any { "SVPNCOOKIE" in it })
        assertNull(OpenConnectRequest.read { null })
    }

    @Test
    fun `nothing that could be an option or a command gets through`() {
        listOf(
            request(protocol = "nc"), request(gateway = "--script=C:\\bad.js"), request(gateway = "http://vpn.example.com/"), request(gateway = "https://a b/"),
            request(resolve = "a:1.2.3.4 --script=x"), request(cookie = "a\nb"), request(cookie = ""), request(include = listOf("vpn.example.com")), request(dns = listOf("1.1.1.1&calc")),
        ).forEach { assertNotNull(it.problem) }
        val plan = request().plan(offer + mapOf("INTERNAL_IP4_DNS" to "10.9.0.1&calc 10.9.0.2", "CISCO_DEF_DOMAIN" to "a\"&calc"))
        assertEquals(listOf("10.9.0.2"), plan.dns)
        assertNull(plan.domain)
        assertFailsWith<IllegalArgumentException> { request().plan(offer + ("INTERNAL_IP4_ADDRESS" to "10.9.0.5 & calc")) }
        assertFailsWith<IllegalArgumentException> { request().plan(offer - "VPNGATEWAY") }
    }

    @Test
    fun `all traffic goes in, except to the server and what the user keeps outside`() {
        val plan = request(exclude = listOf("10.200.0.0/16")).plan(everything)
        assertTrue(carries(plan, "1.1.1.1/32") && carries(plan, "192.0.2.8/32") && carries(plan, "10.9.0.1/32"))
        assertFalse(carries(plan, "192.0.2.9/32"))
        assertFalse(carries(plan, "10.200.3.4/32"))
        assertFalse(plan.networks.any { ':' in it || it.endsWith("/0") })
        assertEquals(listOf("10.9.0.5"), plan.addresses)
        assertEquals(1400, plan.mtu)
        assertEquals("corp.example.com", plan.domain)
        assertTrue(carries(request(stopIpv6 = true).plan(everything), "2001:db8::1/128"))
    }

    @Test
    fun `a server that names its own networks doesn't get the internet`() {
        val plan = request(stopIpv6 = true, exclude = listOf("10.20.7.0/24")).plan(offer)
        assertFalse(request().carriesInternet(offer))
        assertTrue(carries(plan, "10.20.1.1/32") && carries(plan, "10.9.0.1/32"))
        listOf("1.1.1.1/32", "10.20.7.1/32", "2001:db8::1/128").forEach { assertFalse(carries(plan, it), it) }
        // This is how OpenConnect writes that a FortiGate takes everything.
        for (more in listOf(mapOf("INTERNAL_IP4_NETMASKLEN" to "0"), mapOf("CISCO_SPLIT_INC_0_ADDR" to "0.0.0.0", "CISCO_SPLIT_INC_0_MASKLEN" to "0"))) {
            assertTrue(request().carriesInternet(offer + more))
            assertTrue(carries(request().plan(offer + more), "1.1.1.1/32"))
            assertFalse(request(all = false).carriesInternet(offer + more))
        }
        val both = request().plan(offer + mapOf("INTERNAL_IP6_NETMASK" to "2001:db8:9::5/64", "INTERNAL_IP6_ADDRESS" to "2001:db8:9::5"))
        assertTrue(carries(both, "2001:db8:1::1/128") && !carries(both, "1.1.1.1/32"))
    }

    @Test
    fun `only the networks of the vpn go in when the user wants that`() {
        val plan = request(all = false, include = listOf("172.16.0.0/12")).plan(offer + ("INTERNAL_IP4_DNS" to "10.77.0.1"))
        assertEquals(setOf("10.9.0.0/24", "10.20.0.0/16", "172.16.0.0/12", "10.77.0.1/32"), plan.networks.toSet())
        val all = request(all = false).plan(offer + mapOf("CISCO_SPLIT_INC_0_ADDR" to "0.0.0.0", "CISCO_SPLIT_INC_0_MASKLEN" to "0"))
        assertFalse(carries(all, "1.1.1.1/32"))
    }

    /** A script plays OpenConnect and Windows' script program. */
    private fun helper(script: String, request: OpenConnectRequest = request(), apply: (Int, AdapterPlan) -> Unit = { _, _ -> }, talk: (Socket, List<String>) -> Unit): List<String> {
        val files = Files.createDirectories(dir.resolve("files"))
        val folder = Files.createDirectories(dir.resolve("folder"))
        Files.writeString(files.resolve("openconnect.exe"), "#!/bin/sh\necho \"\$@\" > '${dir.resolve("arguments")}'\nread -r cookie\n$script\n").toFile().setExecutable(true)
        val heard = CopyOnWriteArrayList<String>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val helper = thread { Socket(server.inetAddress, server.localPort).use { OpenConnectHelper(files, apply, adopt = {}, stop = { it.destroy(); it.waitFor() }).serve(it, folder) } }
            server.accept().use { line ->
                line.getOutputStream().apply { write((request.lines().joinToString("\n") + "\n").toByteArray()); flush() }
                val reader = thread { line.getInputStream().bufferedReader().forEachLine(heard::add) }
                talk(line, heard)
                reader.join(10_000)
            }
            helper.join(10_000)
            assertFalse(helper.isAlive)
        }
        return heard
    }

    private fun await(heard: List<String>, line: String) {
        repeat(200) { if (line in heard) return else Thread.sleep(50) }
        error("$line is missing in $heard")
    }

    private val connected = "{ ${offer.entries.joinToString("; ") { "echo '${it.key}=${it.value}'" }}; } | iconv -t UTF-16 > \"\$UNIVPN_FOLDER/new\"; mv \"\$UNIVPN_FOLDER/new\" \"\$UNIVPN_FOLDER/connect\""

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `sets up the adapter, says so, and ends with UniVPN`() {
        val applied = CopyOnWriteArrayList<Pair<Int, AdapterPlan>>()
        val heard = helper("echo \"got \$cookie\"\n$connected\nexec sleep 60", apply = { index, plan -> applied += index to plan }) { line, heard ->
            await(heard, "up own")
            line.shutdownOutput()
        }
        assertEquals(12, applied.single().first)
        assertTrue("say got SVPNCOOKIE=abc; x=1" in heard)
        assertEquals("ended", heard.last())
        assertFalse("SVPNCOOKIE" in Files.readString(dir.resolve("arguments")))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `says why it failed`() {
        val refused = helper("$connected\nexec sleep 60", apply = { _, _ -> throw WindowsException("Adding a route", 5) }) { _, heard -> await(heard, "ended") }
        assertTrue("failed Adding a route, error 5" in refused && refused.none { it.startsWith("up") })
        val rejected = helper("echo 'Cookie was rejected by server; exiting.'; exit 2") { _, heard -> await(heard, "ended") }
        assertEquals(listOf("say Cookie was rejected by server; exiting.", "ended"), rejected)
        assertEquals(listOf("failed request gateway"), helper("exit 0", request(gateway = "https://a b/")) { _, heard -> await(heard, "failed request gateway") })
    }

    @Test
    fun `explains OpenConnect's words`() {
        assertEquals(EndReason.LOST, OpenConnectForWindows.explain(listOf("x", "Cookie was rejected by server; exiting."))?.reason)
        assertEquals(EndReason.SYSTEM, OpenConnectForWindows.explain(listOf("Could not create Wintun adapter 'UniVPN': Access is denied."))?.reason)
        assertNull(OpenConnectForWindows.explain(listOf("Using Wintun device 'UniVPN', index 12", "WARNING: Support for Wintun is experimental and may be unstable. If you")))
    }
}
