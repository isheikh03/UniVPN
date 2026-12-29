package app.univpn.platform.linux

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SCHEMA = "org.gnome.system.proxy"
private fun environment(dir: Path) = mapOf("GSETTINGS_BACKEND" to "keyfile", "XDG_CONFIG_HOME" to "$dir")
private fun proxy(dir: Path) = GnomeProxy(dir.resolve("journal"), "ubuntu:GNOME", environment(dir))

/** Changes the setting and waits to be killed. Started as its own process by [GnomeProxyTest]. */
fun main(arguments: Array<String>) {
    val held = runBlocking { proxy(Path.of(arguments.single())).use(1080) }
    println("CHANGED")
    Thread.sleep(60_000)
    held.close()
}

/** Uses the real gsettings program with a private settings file. The desktop's own setting is not touched. */
class GnomeProxyTest {
    @TempDir
    lateinit var dir: Path

    @BeforeTest
    fun prepare() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/gsettings")) && runCatching { get(SCHEMA, "mode") }.isSuccess, "GNOME's settings are not installed")
        // What a company computer may have before UniVPN changes anything.
        set(SCHEMA, "mode", "'auto'")
        set("$SCHEMA.http", "host", "'proxy.corp.example'")
        set("$SCHEMA.http", "port", "3128")
    }

    private fun gsettings(vararg arguments: String): String {
        val process = ProcessBuilder("/usr/bin/gsettings", *arguments).redirectErrorStream(true).apply { environment() += environment(dir) }.start()
        val text = process.inputStream.bufferedReader().readText().trim()
        check(process.waitFor() == 0) { text }
        return text
    }

    private fun get(schema: String, key: String) = gsettings("get", schema, key)
    private fun set(schema: String, key: String, value: String) = assertEquals("", gsettings("set", schema, key, value))
    private fun all() = listOf("mode").map { get(SCHEMA, it) } + listOf("socks", "http", "https").flatMap { listOf(get("$SCHEMA.$it", "host"), get("$SCHEMA.$it", "port")) }

    @Test
    fun `previous values come back`() {
        val before = all()
        val held = runBlocking { proxy(dir).use(1080) }
        assertEquals(listOf("'manual'") + List(3) { listOf("'127.0.0.1'", "1080") }.flatten(), all())
        held.close()
        assertEquals(before, all())
        assertFalse(Files.exists(dir.resolve("journal")))
    }

    @Test
    fun `a change the user makes meanwhile stays`() {
        val held = runBlocking { proxy(dir).use(1080) }
        set("$SCHEMA.socks", "host", "'other.example'")
        set(SCHEMA, "mode", "'none'")
        held.close()
        assertEquals("'none'" to "'other.example'", get(SCHEMA, "mode") to get("$SCHEMA.socks", "host"))
    }

    @Test
    fun `a killed process does not leave the setting behind`() {
        val before = all()
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "app.univpn.platform.linux.GnomeProxyTestKt", "$dir").redirectErrorStream(true).start()
        try {
            assertTrue(process.inputStream.bufferedReader().lineSequence().any { it == "CHANGED" })
            assertEquals("'manual'", get(SCHEMA, "mode"))
        } finally {
            process.destroyForcibly().waitFor()
        }
        val deadline = System.nanoTime() + 10_000_000_000
        while (Files.exists(dir.resolve("journal")) && System.nanoTime() < deadline) Thread.sleep(50)
        assertEquals(before, all())
    }

    @Test
    fun `after a power failure the next start restores it`() {
        val before = all()
        val held = runBlocking { proxy(dir).use(1080) }
        val journal = Files.readString(dir.resolve("journal"))
        held.close()
        // As if the process that restores had been killed as well.
        listOf("socks", "http", "https").forEach { set("$SCHEMA.$it", "host", "'127.0.0.1'"); set("$SCHEMA.$it", "port", "1080") }
        set(SCHEMA, "mode", "'manual'")
        Files.writeString(dir.resolve("journal"), journal)
        runBlocking { proxy(dir).recover() }
        assertEquals(before, all())
        assertFalse(Files.exists(dir.resolve("journal")))
    }

    @Test
    fun `other desktops are not touched`() {
        assertNotNull(GnomeProxy(dir.resolve("journal"), "KDE").unavailableReason)
        assertNotNull(GnomeProxy(dir.resolve("journal"), null).unavailableReason)
        assertNull(proxy(dir).unavailableReason)
    }
}
