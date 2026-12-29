package app.univpn.platform.linux

import app.univpn.platform.CheckStatus
import kotlinx.coroutines.test.runTest
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LinuxPlatformTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `reads the distribution`() {
        val release = dir.resolve("os-release").also { Files.writeString(it, "# c\nNAME=\"Ubuntu\"\nVERSION_ID='26.04'\n") }
        val info = LinuxPlatformProbe(release, environment = mapOf("XDG_CURRENT_DESKTOP" to "ubuntu:GNOME")).platformInfo()
        assertEquals(listOf("Ubuntu", "26.04", "GNOME"), listOf(info.osName, info.osVersion, info.desktop))
        assertEquals("Linux", LinuxPlatformProbe(dir.resolve("none")).platformInfo().osName)
    }

    @Test
    fun `reports a missing tunnel device with guidance`() = runTest {
        val check = LinuxPlatformProbe(tunDevice = dir.resolve("no-tun")).checks().single { it.id == "tun" }
        assertEquals(CheckStatus.MISSING, check.status)
        assertNotNull(check.guidance)
    }

    @Test
    fun `understands nested portal values`() {
        assertEquals(true, PortalThemeSource.interpret(Variant(Variant(UInt32(1)))))
        assertEquals(false, PortalThemeSource.interpret(Variant(UInt32(2))))
        assertEquals(null, PortalThemeSource.interpret(Variant(UInt32(0))))
    }

    @Test
    fun `autostart entry is created and removed`() = runTest {
        val autostart = XdgAutostart(dir, Path.of("/opt/uni vpn/bin/univpn"))
        autostart.setEnabled(true)
        assertTrue(autostart.isEnabled())
        assertTrue("Exec=\"/opt/uni vpn/bin/univpn\"" in Files.readString(dir.resolve("autostart/univpn.desktop")))
        autostart.setEnabled(false)
        assertEquals(false, autostart.isEnabled())
        val development = XdgAutostart(dir, null)
        assertNotNull(development.unavailableReason)
        assertFailsWith<IllegalStateException> { development.setEnabled(true) }
    }
}
