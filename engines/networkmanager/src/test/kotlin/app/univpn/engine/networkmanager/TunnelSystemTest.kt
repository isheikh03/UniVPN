package app.univpn.engine.networkmanager

import app.univpn.platform.RuntimeFiles
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TunnelSystemTest {
    @TempDir
    lateinit var dir: Path

    private fun counters(rxBytes: Long, txBytes: Long, rxPackets: Long, txPackets: Long) {
        val folder = Files.createDirectories(dir.resolve("tun9/statistics"))
        mapOf("rx_bytes" to rxBytes, "tx_bytes" to txBytes, "rx_packets" to rxPackets, "tx_packets" to txPackets)
            .forEach { (name, value) -> folder.resolve(name).writeText("$value\n") }
    }

    @Test
    fun `traffic counts from the start of the session and silence is noticed`() {
        var now = 0L
        counters(1_000, 500, 10, 5)
        val meter = Meter(TunnelSystem(devices = dir), "tun9", nanos = { now })
        counters(1_600, 700, 12, 7)
        with(meter.read()) { assertEquals(listOf(600L, 200L, true), listOf(receivedBytes, sentBytes, responding)) }
        now = 20_000_000_000
        assertTrue(meter.read().responding, "An idle tunnel is not a broken one")
        counters(1_600, 1_700, 12, 20)
        assertFalse(meter.read().responding)
        counters(1_700, 1_700, 13, 20)
        assertTrue(meter.read().responding)
        dir.resolve("tun9").toFile().deleteRecursively()
        assertEquals(700, meter.read().receivedBytes)
    }

    @Test
    fun `silence says nothing about a VPN for its own networks, or one that never had an answer to give`() {
        var now = 0L
        counters(0, 0, 0, 0)
        val own = Meter(TunnelSystem(devices = dir), "tun9", telling = false) { now }
        val empty = Meter(TunnelSystem(devices = dir), "tun9") { now }
        now = 60_000_000_000
        counters(0, 9_000, 0, 120)
        assertTrue(own.read().responding)
        assertTrue(empty.read().responding)
        counters(500, 9_000, 3, 120)
        assertTrue(own.read().responding && empty.read().responding)
        now = 120_000_000_000
        counters(500, 19_000, 3, 240)
        assertTrue(own.read().responding)
        assertFalse(empty.read().responding, "It answered before")
    }

    @Test
    fun `WireGuard's own keepalives do not count as unanswered traffic`() {
        var now = 0L
        counters(92, 148, 1, 1)
        val meter = Meter(TunnelSystem(devices = dir), "tun9", Meter.WIREGUARD_CHATTER) { now }
        now = 60_000_000_000
        counters(92, 148 + 10 * 32, 1, 11)
        assertTrue(meter.read().responding)
        counters(92, 148 + 10 * 32 + 10 * 148, 1, 21)
        assertFalse(meter.read().responding, "Repeated handshake attempts mean the server is gone")
    }

    @Test
    fun `a replaced interface is not the same tunnel`() {
        val system = TunnelSystem()
        val loopback = checkNotNull(system.identify("lo"))
        assertTrue(system.isIntact(loopback))
        assertFalse(system.isIntact(loopback.copy(index = loopback.index + 1000)))
        assertFalse(system.isIntact(loopback.copy(addresses = setOf("192.0.2.1"))))
        assertFalse(system.isIntact(loopback.copy(name = "gone0")))
    }

    @Test
    fun `an interface name is not used twice in a row`() {
        val system = TunnelSystem(devices = dir)
        val names = List(100) { system.freeName("univpn-guard") }
        assertEquals(100, names.toSet().size)
        assertTrue(names.all { it.length <= 15 }, "The kernel allows no more")
        names.drop(1).forEach { Files.createDirectory(dir.resolve(it)) }
        assertEquals(names.first(), system.freeName("univpn-guard"), "The only one that is free")
    }

    @Test
    fun `key files are private and removed`() {
        val files = RuntimeFiles(dir)
        val file = files.write("key", "secret".toByteArray())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent.parent)))
        files.close()
        assertFalse(file.exists())
        RuntimeFiles(dir).write("key", ByteArray(1))
        RuntimeFiles(dir).removeLeftovers()
        assertFalse(dir.resolve("univpn").exists())
        assertFalse(RuntimeFiles(null).isAvailable)
    }
}
