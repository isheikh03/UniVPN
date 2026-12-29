package app.univpn.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.univpn.desktop.design.UniColors
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.OS
import java.nio.file.attribute.AclFileAttributeView
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.util.ContextInitializer

class SafetyTest {
    @Test
    fun `log masking hides secrets and keeps the rest`() {
        val key = "q".repeat(42) + "A="
        val hidden = listOf(
            "password=hunter2 user=sam", "Password: hunter2", "{\"token\": \"hunter2\"}", "psk = 'hunter2'",
            "https://sam:hunter2@proxy.example.com", "-----BEGIN RSA PRIVATE KEY-----\nhunter2\n-----END RSA PRIVATE KEY-----", "-----BEGIN PRIVATE KEY-----\nhunter2",
        )
        hidden.forEach { assertFalse("hunter2" in Redactor.redact(it), it) }
        assertFalse(key in Redactor.redact("key $key end"))
        assertEquals("server=vpn.example.com port=443", Redactor.redact("server=vpn.example.com port=443"))
        assertTrue("user=sam" in Redactor.redact(hidden[0]))
    }

    @Test
    fun `log files are masked, exceptions included`(@TempDir dir: Path) {
        Logging.start(dir)
        LoggerFactory.getLogger("app.univpn.Test").error("password=hunter2", IllegalStateException("token=hunter2"))
        val text = Files.readString(dir.resolve("univpn.log"))
        // Windows can't delete a file that is still open.
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        context.reset()
        ContextInitializer(context).autoConfig() // For the tests after this one.
        assertTrue("IllegalStateException" in text)
        assertFalse("hunter2" in text, text)
    }

    @Test
    fun `text colours meet WCAG AA contrast`() {
        fun ratio(a: Color, b: Color): Float {
            val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
            return (light + 0.05f) / (dark + 0.05f)
        }
        for ((theme, c) in mapOf("light" to UniColors.Light, "dark" to UniColors.Dark)) {
            val backgrounds = listOf(c.background, c.surface, c.sidebar)
            val pairs = backgrounds.flatMap { b -> listOf(c.text to b, c.muted to b) } +
                listOf(c.background, c.surface).flatMap { b -> listOf(c.accent to b, c.ok to b, c.bad to b) } + listOf(
                    c.onAccent to c.accent, c.onAccentSoft to c.accentSoft, c.muted to c.accentSoft, c.ok to c.okSoft, c.warn to c.warnSoft,
                    c.bad to c.badSoft, c.onBad to c.bad, c.text to c.okSoft, c.text to c.warnSoft, c.text to c.badSoft,
                )
            pairs.forEachIndexed { i, (ink, fill) -> assertTrue(ratio(ink, fill) >= 4.5f, "$theme pair $i has contrast ${ratio(ink, fill)}") }
        }
    }

    @Test
    fun `data folder is private and only one copy can run`(@TempDir dir: Path) {
        val windows = OS.current() == OS.WINDOWS
        val paths = (if (windows) AppPaths.forWindows(mapOf("LOCALAPPDATA" to "$dir")) else AppPaths.forLinux(mapOf("XDG_DATA_HOME" to "$dir"))).prepare()
        assertEquals(dir.resolve(if (windows) "UniVPN" else "univpn"), paths.data)
        if (windows) {
            val allowed = Files.getFileAttributeView(paths.data, AclFileAttributeView::class.java).acl.map { it.principal().name }
            println("The data folder is open to $allowed")
            assertTrue(allowed.none { name -> listOf("Everyone", "\\Users", "Authenticated Users").any { name.endsWith(it) } }, "$allowed")
        } else {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(paths.data)))
        }
        val first = assertNotNull(InstanceLock.tryAcquire(paths.data))
        assertNull(InstanceLock.tryAcquire(paths.data))
        val leftover = Files.createFile(paths.data.resolve("sqlite-3.55.0.0-0-libsqlitejdbc.so.lck"))
        first.removeLeftovers(paths.data)
        assertTrue(Files.notExists(leftover))
        first.release()
        assertNotNull(InstanceLock.tryAcquire(paths.data)).release()
    }
}
