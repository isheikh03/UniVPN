package app.univpn.platform.windows

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsProxyTest {
    @TempDir
    lateinit var dir: Path

    private class Memory(var now: ProxySettings, private val keeps: Boolean = true) : ProxyStore {
        override fun read() = now
        override fun write(settings: ProxySettings) { if (keeps) now = settings }
    }

    private val company = ProxySettings(0x5, "proxy.example.com:8080", "<local>", "https://example.com/proxy.pac")
    private val journal by lazy { dir.resolve("system-proxy") }
    private val registry = MemoryRegistry()

    /** Stands in for the second copy of UniVPN: any program that runs for a while. */
    private fun sleeper() = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version").start()

    private fun proxy(store: ProxyStore, computer: MemoryRegistry = MemoryRegistry(), ready: Boolean = true) = WindowsProxy(journal, Path.of("/apps/UniVPN.exe"), store, registry, computer) {
        assertEquals(company, store.read(), "Nothing may change before the guard is ready")
        if (ready) Files.write(WindowsProxy.ready(journal), byteArrayOf())
        sleeper()
    }

    @Test
    fun `uses the local port and puts everything back`() = runBlocking {
        val store = Memory(company)
        val session = proxy(store).use(4321)
        assertEquals("127.0.0.1:4321", store.now.server)
        assertEquals(0x3, store.now.flags, "The company's script would win over the server")
        assertTrue(registry.values.values.single().toString().endsWith("UniVPN.exe\" --restore-proxy"))
        session.close()
        assertEquals(company, store.now)
        assertTrue(registry.values.isEmpty())
        assertFalse(Files.exists(journal))
    }

    @Test
    fun `leaves a setting alone that the user changed meanwhile`() = runBlocking {
        val store = Memory(company)
        val session = proxy(store).use(4321)
        val chosen = ProxySettings(0x1, "", "", "")
        store.now = chosen
        session.close()
        assertEquals(chosen, store.now)
    }

    @Test
    fun `changes nothing without a guard or when Windows refuses`() = runBlocking {
        val store = Memory(company)
        assertFailsWith<IOException> { proxy(store, ready = false).use(4321) }
        assertEquals(company, store.now)
        assertFailsWith<IOException> { proxy(Memory(company, keeps = false)).use(4321) }
        assertTrue(registry.values.isEmpty())
        assertFalse(Files.exists(journal))
    }

    @Test
    fun `the guard restores after a crash, and only its own session`() {
        val store = Memory(ProxySettings(0x3, "127.0.0.1:4321", "", ""))
        Files.write(journal, WindowsProxy.Entry("one", "4321", company).lines())
        val gone = sleeper().also { it.waitFor() }
        assertEquals(0, WindowsProxy.run(listOf("${gone.pid()}"), journal, store, registry, pause = 10))
        assertEquals(company, store.now)

        store.now = ProxySettings(0x3, "127.0.0.1:5555", "", "")
        Files.delete(WindowsProxy.ready(journal))
        Files.write(journal, WindowsProxy.Entry("one", "5555", company).lines())
        val guard = thread { WindowsProxy.run(listOf("${ProcessHandle.current().pid()}"), journal, store, registry, pause = 10) }
        while (!Files.exists(WindowsProxy.ready(journal)) || Files.size(journal) == 0L) Thread.sleep(10)
        Files.write(journal, WindowsProxy.Entry("two", "5555", company).lines())
        guard.join(5_000)
        assertFalse(guard.isAlive)
        assertEquals("127.0.0.1:5555", store.now.server, "The newer session is still going on")
        assertEquals(0, WindowsProxy.run(emptyList(), journal, store, registry), "At the next sign-in")
        assertEquals(company, store.now)
    }

    @Test
    fun `says why it can't`() {
        assertNull(proxy(Memory(company)).unavailableReason)
        val managed = MemoryRegistry(mutableMapOf("SOFTWARE\\Policies\\Microsoft\\Windows\\CurrentVersion\\Internet Settings|ProxySettingsPerUser" to 0))
        assertTrue("organization" in assertNotNull(proxy(Memory(company), managed).unavailableReason))
        assertNotNull(WindowsProxy(journal, launcher = null).unavailableReason)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `reads the setting of this computer`() {
        assertTrue(WindowsProxyStore.read().flags and ProxySettings.DIRECT != 0)
    }
}
