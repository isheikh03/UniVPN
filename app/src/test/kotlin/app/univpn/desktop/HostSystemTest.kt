package app.univpn.desktop

import app.univpn.engine.KillSwitchException
import app.univpn.platform.Pixels
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HostSystemTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `each system gets its own parts`() {
        assertSame(LinuxHost, HostSystem.detect("Linux"))
        assertSame(WindowsHost, HostSystem.detect("Windows 11"))
        assertSame(WindowsHost, HostSystem.detect("Windows Server 2025"))
        assertNull(HostSystem.detect("Mac OS X"), "Nothing pretends to work on a Mac")
        assertEquals(dir.resolve("UniVPN"), AppPaths.forWindows(mapOf("LOCALAPPDATA" to "$dir")).data)
    }

    @Test
    fun `what Windows can't do yet never seems to work`() = runTest {
        assertTrue("yet" in ManualProxy.unavailableReason)
        assertFailsWith<KillSwitchException> { NoKillSwitch.enable(listOf("vpn.example.com"), emptyList()) }
        assertFalse(NoKillSwitch.blocking.value)
    }

    @Test
    fun `a second start reaches the running copy`() {
        assertFalse(SecondStart.request(dir, waitMillis = 100), "Nobody has ever listened")
        val opened = CountDownLatch(2)
        SecondStart.listen(dir, opened::countDown).use {
            assertTrue(SecondStart.request(dir))
            assertTrue(SecondStart.request(dir))
            assertTrue(opened.await(5, TimeUnit.SECONDS))
        }
        assertFalse(SecondStart.request(dir, waitMillis = 200), "Nobody listens any more")
        assertEquals(0, Files.list(dir.resolve("requests")).use { it.count() })
    }

    @Test
    fun `the tray icon keeps its colors and transparency`() {
        val pixels = Pixels(2, byteArrayOf(0, 0, 0, 0, -1, 1, 2, 3, 127, 9, 9, 9, -1, 0, 0, 0))
        val image = AwtShell.image(listOf(pixels)).let { (it as java.awt.image.MultiResolutionImage).resolutionVariants.single() as BufferedImage }
        assertEquals(listOf(0, 0xFF010203.toInt(), 0x7F090909, 0xFF000000.toInt()), listOf(image.getRGB(0, 0), image.getRGB(1, 0), image.getRGB(0, 1), image.getRGB(1, 1)))
    }
}
