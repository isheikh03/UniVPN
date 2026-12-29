package app.univpn.engine.windowsclients

import app.univpn.domain.ProfileId
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.platform.windows.Elevation
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal fun openVpnProfile(config: String) = VpnProfile(
    ProfileId.new(), "Office", VpnProtocol.OPENVPN, null, "tester", null, false, false, emptyMap(), config, emptySet(), Instant.EPOCH, Instant.EPOCH, null,
)

class OpenVpnServiceTest {
    @Test
    fun `the service's answers are understood`() {
        assertEquals(0x1a2b, OpenVpnService.pid("0x00000000\n0x00001a2b\nProcess ID\u0000"))
        assertTrue(assertFailsWith<OpenVpnStartException> {
            OpenVpnService.pid("0x20000001\nValidateOptions\nYou have specified options that may be used only by members of the \"OpenVPN Administrators\" group")
        }.needsPermission)
        assertFalse(assertFailsWith<OpenVpnStartException> { OpenVpnService.pid("0x00000002\nCreateProcess\nnot found") }.needsPermission)
        assertFailsWith<OpenVpnStartException> { OpenVpnService.pid("") }
    }

    @Test
    fun `asks the service again while it is busy`() {
        val folder = Files.createTempDirectory("pipe")
        val pipe = folder.resolve("later/pipe")
        fun start() = assertFailsWith<OpenVpnStartException> { OpenVpnService(pipe = "$pipe").start(folder, emptyList(), "") }.message
        try {
            assertTrue("isn't running" in start())
            Thread.ofVirtual().start { Thread.sleep(300); Files.createDirectory(pipe.parent) }
            // An ordinary file takes the request, but has no answer.
            assertTrue("couldn't start" in start())
        } finally {
            Files.deleteIfExists(pipe)
            Files.deleteIfExists(pipe.parent)
            Files.delete(folder)
        }
    }

    @Test
    fun `a text that the service wouldn't take is explained`() {
        val folder = Files.createTempDirectory("pipe")
        try {
            val message = assertFailsWith<OpenVpnStartException> { OpenVpnService(pipe = "${folder.resolve("pipe")}").start(folder, emptyList(), "x".repeat(4_096)) }.message
            assertTrue("too long" in message, message)
        } finally {
            Files.deleteIfExists(folder.resolve("pipe"))
            Files.delete(folder)
        }
    }

    @Test
    fun `options survive a Windows command line`() {
        assertEquals("--verb", Elevation.quoted("--verb"))
        assertEquals("\"C:\\Users\\Sam Doe\\file\"", Elevation.quoted("C:\\Users\\Sam Doe\\file"))
        assertEquals("\"C:\\a b\\\\\"", Elevation.quoted("C:\\a b\\"))
        assertEquals("\"a\\\\\\\"b\"", Elevation.quoted("a\\\"b"))
    }
}
