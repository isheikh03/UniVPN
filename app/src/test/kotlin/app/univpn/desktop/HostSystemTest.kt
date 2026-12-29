package app.univpn.desktop

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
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
        assertSame(MacHost, HostSystem.detect("Mac OS X"))
        assertNull(HostSystem.detect("FreeBSD"), "Nothing pretends to work on other systems")
        assertEquals(dir.resolve("UniVPN"), AppPaths.forWindows(mapOf("LOCALAPPDATA" to "$dir")).data)
        assertEquals(dir.resolve("Library/Application Support/UniVPN"), AppPaths.forMac(dir).data)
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

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun `a Mac uses the Command key`() {
        fun press(key: Key, mac: Boolean, command: Boolean): String {
            var done = "nothing"
            handleShortcut(
                KeyEvent(key, KeyEventType.KeyDown, isMetaPressed = command, isCtrlPressed = !command),
                { done = it.name }, { done = "quit" }, { done = "close" }, mac,
            )
            return done
        }
        assertEquals(listOf("quit", "close", "ADD", "PROFILES"), listOf(Key.Q, Key.W, Key.N, Key.Two).map { press(it, mac = true, command = true) })
        assertEquals(listOf("quit", "nothing", "ADD", "PROFILES"), listOf(Key.Q, Key.W, Key.N, Key.Two).map { press(it, mac = false, command = false) })
        assertEquals("nothing", press(Key.Q, mac = true, command = false), "Control belongs to the system there")
        assertEquals("nothing", press(Key.Q, mac = false, command = true))
    }

    /** On a Mac the kill switch must not even seem to work. */
    @Test
    fun `there is no kill switch on a Mac yet`() = runTest {
        assertFailsWith<KillSwitchException> { NoKillSwitch.enable(listOf("vpn.example.com"), emptyList()) }
        assertFalse(NoKillSwitch.blocking.value)
    }

    @Test
    fun `the tray icon keeps its colors and transparency`() {
        val pixels = Pixels(2, byteArrayOf(0, 0, 0, 0, -1, 1, 2, 3, 127, 9, 9, 9, -1, 0, 0, 0))
        val image = AwtShell.image(listOf(pixels)).let { (it as java.awt.image.MultiResolutionImage).resolutionVariants.single() as BufferedImage }
        assertEquals(listOf(0, 0xFF010203.toInt(), 0x7F090909, 0xFF000000.toInt()), listOf(image.getRGB(0, 0), image.getRGB(1, 0), image.getRGB(0, 1), image.getRGB(1, 1)))
    }
}
