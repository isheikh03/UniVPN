package app.univpn.platform.windows

import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServicesTest {
    @Test
    fun `an account may start and stop, but not change`() {
        val own = Services.rights("S-1-5-21-1-2-3-1001").substringAfterLast('(')
        assertEquals("A;;CCLCSWRPWPLORC;;;S-1-5-21-1-2-3-1001)", own)
        listOf("S-1-1-0", "S-1-5-32-545", "BU)(A;;GA;;;WD", "").forEach { assertFailsWith<IllegalArgumentException> { Services.rights(it) } }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `knows its services, adapters and ports`() {
        assertNull(Services.status("UniVPN-no-such-service", "x"))
        val adapter = Adapters.read().first().device.name
        assertNotNull(Adapters.counters(adapter))
        assertNull(Adapters.counters("UniVPN no such adapter"))
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { assertEquals(ProcessHandle.current().pid(), LocalPorts.listener(it.localPort)) }
        val secret = "a secret".toByteArray()
        assertFalse(String(ProtectedData.encrypt(secret, "name"), Charsets.ISO_8859_1).contains("a secret"))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a helper can be ended`() {
        val process = ProcessBuilder("ping", "-n", "30", "127.0.0.1").redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        ChildProcesses.adopt(process)
        process.destroyForcibly()
        assertTrue(process.waitFor(5, TimeUnit.SECONDS))
    }
}
