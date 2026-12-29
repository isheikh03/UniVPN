package app.univpn.engine.windowsclients

import app.univpn.engine.KillSwitchException
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.NetworkDevice
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.Openings
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private class FakeFilters : Filters {
    var now: Openings? = null
    var marked = false
    var refuse = false
    override fun apply(openings: Openings) {
        assertTrue(marked, "The sign comes before the block")
        if (refuse) throw WindowsException("Setting up the kill switch", 5)
        now = openings
    }
    override fun isComplete() = now != null
    override fun remove() { now = null }
    override fun announce(blocking: Boolean) { if (!blocking) assertNull(now, "The sign goes after the block"); marked = blocking }
}

class KillSwitchForWindowsTest {
    private fun adapter(name: String, kind: DeviceKind, addresses: List<String>, gateways: List<String> = emptyList(), state: DeviceState = DeviceState.CONNECTED) =
        Adapter(NetworkDevice(name, kind, state, addresses, gateways), emptyList(), null, 1)

    private var adapters = listOf(
        adapter("Wi-Fi", DeviceKind.WIFI, listOf("192.168.1.20/24", "2001:db8:1:2:0:0:0:20/64"), listOf("192.168.1.1")),
        adapter("vEthernet (WSL)", DeviceKind.VIRTUAL, listOf("172.20.0.1/20")),
        adapter("UniVPN", DeviceKind.TUNNEL, listOf("10.8.0.2/24")),
        adapter("Ethernet", DeviceKind.ETHERNET, listOf("10.9.0.2/24"), state = DeviceState.DISCONNECTED),
    )
    private val filters = FakeFilters()
    private val helper = KillSwitchHelper(filters, { adapters }, { it == 77L })
    private var starts = 0
    private var allowed = true
    private var leak = false
    private fun control() = object : FilterControl { override fun send(order: String) = helper.answer(order) }
    private fun killSwitch() = KillSwitchForWindows({ starts++; if (allowed) control() else null }, { filters.marked }, { leak || filters.now == null }, { if (it == "UniVPN") 77L else null }, 50.milliseconds)

    @Test
    fun `blocks, lets the VPN through and opens again, with one question`() = runBlocking {
        val guard = killSwitch()
        repeat(2) {
            val found = guard.enable(listOf("192.0.2.7", "2001:db8::7"), listOf("10.5.0.0/16"))
            assertTrue(guard.blocking.value)
            assertEquals("192.0.2.7", found.resolve("192.0.2.7"))
            assertEquals(listOf("192.0.2.7", "2001:db8::7"), filters.now?.servers)
            assertEquals(listOf("10.5.0.0/16"), filters.now?.exclude)
            assertNull(filters.now?.tunnel)
            found.through("UniVPN")
            assertEquals(77L, filters.now?.tunnel)
            guard.disable()
            assertFalse(guard.blocking.value)
            assertNull(filters.now)
        }
        assertEquals(1, starts)
    }

    @Test
    fun `without the permission nothing is claimed`() = runBlocking {
        allowed = false
        val guard = killSwitch()
        assertTrue("permission" in assertFailsWith<KillSwitchException> { guard.enable(listOf("192.0.2.7"), emptyList()) }.message)
        assertFalse(guard.blocking.value)
    }

    @Test
    fun `a block that lets something out is refused and removed`() = runBlocking {
        leak = true
        val guard = killSwitch()
        assertFailsWith<KillSwitchException> { guard.enable(listOf("192.0.2.7"), emptyList()) }
        assertFalse(guard.blocking.value || filters.marked)
        assertNull(filters.now)
    }

    @Test
    fun `what Windows refuses leaves nothing behind`() = runBlocking {
        filters.refuse = true
        val guard = killSwitch()
        assertTrue("error 5" in assertFailsWith<KillSwitchException> { guard.enable(listOf("192.0.2.7"), emptyList()) }.message)
        assertFalse(guard.blocking.value || filters.marked)
    }

    @Test
    fun `a block of an earlier UniVPN is found, and stays when the user says no`() = runBlocking {
        helper.answer("block 192.0.2.7 -")
        val guard = killSwitch()
        guard.find()
        assertTrue(guard.blocking.value)
        allowed = false
        guard.disable()
        assertTrue(guard.blocking.value)
        assertFailsWith<KillSwitchException> { guard.enable(listOf("192.0.2.7"), emptyList()) }
        assertTrue(guard.blocking.value, "Only the user may open it")
        allowed = true
        guard.disable()
        assertFalse(guard.blocking.value)
    }

    @Test
    fun `the part with the rights takes nothing but its three orders`() {
        for (wrong in listOf("", "block", "block - -", "block vpn.example.com -", "block 192.0.2.7 everything", "block 192.0.2.7 - more", "close")) {
            assertTrue(helper.answer(wrong).startsWith("failed"), wrong)
        }
        assertTrue(helper.answer("through 77").startsWith("failed"), "There is no block yet")
        assertEquals("done", helper.answer("block 192.0.2.7 -"))
        for (wrong in listOf("through", "through Wi-Fi", "through 12", "through 77 12")) assertTrue(helper.answer(wrong).startsWith("failed"), wrong)
        assertNull(filters.now?.tunnel)
        assertEquals("done", helper.answer("through 77"))
    }

    @Test
    fun `follows the computer to another network`() {
        helper.answer("block 192.0.2.7 -")
        helper.answer("through 77")
        assertEquals(listOf("172.20.0.0/20"), filters.now?.inner)
        assertTrue("192.168.1.0/24" in filters.now!!.local)
        assertFalse(filters.now!!.local.any { it.startsWith("10.") }, "Neither the VPN's own network nor one that isn't connected")
        adapters = listOf(adapter("Wi-Fi", DeviceKind.WIFI, listOf("192.168.44.5/24"), listOf("192.168.44.1")))
        helper.follow()
        assertEquals(listOf("192.168.44.0/24"), filters.now?.local)
        assertEquals(77L, filters.now?.tunnel)
        // An administrator removed it.
        filters.now = null
        helper.follow()
        assertFalse(filters.marked)
    }

    @Test
    fun `a network can't call half of the internet local`() {
        fun local(vararg addresses: String) = Neighbours.of(listOf(adapter("Wi-Fi", DeviceKind.WIFI, addresses.toList()))).local
        assertEquals(emptyList(), local("10.0.0.2/1", "8.8.8.8/8", "0.0.0.0/0", "2001:db8::1/32"))
        assertEquals(listOf("10.0.0.0/8", "198.51.100.0/24"), local("10.0.0.2/8", "198.51.100.7/24"))
    }

    @Test
    fun `the block stays when UniVPN is gone`() {
        ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1")).use { server ->
            val serving = Thread.ofVirtual().start { try { server.accept().use(helper::serve) } catch (_: IOException) { } }
            Socket(server.inetAddress, server.localPort).use { line ->
                line.getOutputStream().apply { write("block 192.0.2.7 -\n".toByteArray()); flush() }
                assertEquals("done", line.getInputStream().bufferedReader().readLine())
            }
            serving.join()
        }
        assertTrue(filters.marked)
        assertEquals(listOf("192.0.2.7"), filters.now?.servers)
    }
}
