package app.univpn.engine.macclients

import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.platform.macos.AdministratorLine
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(20)
class VpnHelperTest {
    private val tunnels = FakeTunnels()
    private var line: AdministratorLine? = null
    private var asked = 0
    private val helper = MacHelper(null) { asked++; line(tunnels).also { line = it } }
    private val nobody = FlowCollector<EngineEvent> { }

    @Test
    fun `asks for the permission once, and ends with UniVPN`() = runBlocking {
        repeat(3) { assertNull(helper.prepare(nobody)) }
        assertEquals(1, asked)
        assertEquals("utun5 0", helper.ask("wireguard", listOf("address 10.0.0.2/32")))
        line!!.close()
        while (tunnels.running) Thread.sleep(10)
        assertContains(tunnels.calls, "stop")
        assertFailsWith<HelperException> { while (true) helper.ask("counters") }
        assertNull(helper.prepare(nobody))
        assertEquals(2, asked)
    }

    @Test
    fun `a helper that takes no more orders isn't used again, even before its answers end`() = runBlocking {
        val silent = PipedInputStream(PipedOutputStream())
        val gone = object : OutputStream() { override fun write(b: Int) = throw IOException("gone") }
        var started = 0
        val helper = MacHelper(null) { started++; AdministratorLine(silent, gone) { } }
        assertNull(helper.prepare(nobody))
        assertFailsWith<HelperException> { helper.ask("counters") }
        assertNull(helper.prepare(nobody))
        assertEquals(2, started)
    }

    @Test
    fun `without the permission nothing is set up`() = runBlocking {
        val end = MacHelper(null) { null }.prepare(nobody)
        assertEquals(EndReason.PERMISSION, assertNotNull(end).reason)
    }

    @Test
    fun `takes no orders that aren't on its list`() = runBlocking {
        helper.prepare(nobody)
        val key = "a".repeat(64)
        val wrong = listOf(
            "set private_key=xyz", "set fwmark=1", "set endpoint=vpn.example.com:1", "set public_key=$key\u0001", "address 10.0.0.2", "address localhost/8",
            "network 10.0.0.0/33", "network 0/0", "mtu 9", "mtu many",
        )
        for (one in wrong) assertContains(assertFailsWith<HelperException>(one) { helper.ask("wireguard", listOf(one)) }.message!!, "Not allowed")
        for (one in listOf("dns en0 10.0.0.1 *", "dns utun5 name.example *", "dns utun5 10.0.0.1 a/b", "dns utun5 10.0.0.1", "wireguard", "wireguard -1", "run /bin/sh", "")) {
            assertContains(assertFailsWith<HelperException>(one) { helper.ask(one) }.message!!, "Not allowed")
        }
        assertEquals(emptyList(), tunnels.calls.toList())
        helper.ask("dns utun5 10.0.0.1,fd00::1 *,corp.example")
        assertEquals("dns utun5 [10.0.0.1, fd00::1] [, corp.example]", tunnels.calls.single())
    }

    @Test
    fun `OpenVPN's line goes both ways, and a password can't become an order`() = runBlocking {
        helper.prepare(nobody)
        val control = helper.openVpn("client\nremote a.example 1194\n")
        assertEquals(listOf(">HOLD:Waiting"), control.lines.receiveAsFlow().toList())
        control.answer("password", "Auth", "pä\"ss\nstop".toCharArray())
        helper.ask("dns utun5 10.0.0.1 *")
        assertContains(tunnels.calls, "control password \"Auth\" \"pä\\\"ss stop\"")
        assertTrue("stop" !in tunnels.calls)
    }

    @Test
    fun `only the installed UniVPN can ask`() {
        assertNotNull(MacHelper.missing(null))
        assertNotNull(MacHelper.missing(Path.of("/Volumes/UniVPN/UniVPN.app/Contents/MacOS/UniVPN")))
        assertNotNull(MacHelper.missing(Path.of("/private/var/folders/x/T/AppTranslocation/1/d/UniVPN.app/Contents/MacOS/UniVPN")))
        assertNull(MacHelper.missing(Path.of("/Applications/UniVPN.app/Contents/MacOS/UniVPN")))
    }
}
