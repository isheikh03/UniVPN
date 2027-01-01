package app.univpn.platform.linux

import app.univpn.platform.UpdateException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With a folder in place of the system, and small scripts in place of its programs. */
class LinuxUpdateTest {
    @TempDir
    lateinit var root: Path
    private val calls get() = root.resolve("calls")
    private val launcher get() = root.resolve("opt/univpn/bin/UniVPN")
    private val me = ProcessHandle.current().pid()

    private fun script(file: Path, text: String): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, "#!/bin/sh\n$text\n")
        return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private fun program(name: String, text: String = "exit 0") = script(root.resolve("usr/bin/$name"), text)
    private fun file(name: String) = Files.writeString(root.resolve(name), "new")

    private fun waitFor(text: String) {
        val end = System.nanoTime() + 10_000_000_000
        while (!Files.exists(calls) || Files.readString(calls) != text) {
            check(System.nanoTime() < end) { "Expected $text but got ${if (Files.exists(calls)) Files.readString(calls) else "nothing"}" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `a package is installed by the system's package manager, and then UniVPN starts again`() = runBlocking<Unit> {
        program("pkexec", "echo \"\$@\" > $calls")
        program("apt-get")
        script(launcher, "echo \"started \$@\" > $calls")
        Files.createDirectories(root.resolve("var/lib/dpkg/info"))
        Files.createFile(root.resolve("var/lib/dpkg/info/univpn.list"))
        val update = LinuxUpdate(launcher, null, root)
        assertEquals("_amd64.deb", update.ending)
        val last = update.install(file("a.deb"))
        waitFor("--disable-internal-agent $root/usr/bin/apt-get -y -o DPkg::Lock::Timeout=60 install $root/a.deb\n")
        last.run()
        waitFor("started --after $me\n")
    }

    @Test
    fun `dnf and zypper are known`() = runBlocking<Unit> {
        program("pkexec", "echo \"\$@\" > $calls")
        script(launcher, "")
        assertNull(LinuxUpdate(launcher, null, root).ending)
        program("zypper")
        LinuxUpdate(launcher, null, root).let { assertEquals(".x86_64.rpm", it.ending); it.install(file("a.rpm")) }
        waitFor("--disable-internal-agent $root/usr/bin/zypper --non-interactive install --allow-unsigned-rpm $root/a.rpm\n")
        program("dnf")
        LinuxUpdate(launcher, null, root).install(file("a.rpm"))
        waitFor("--disable-internal-agent $root/usr/bin/dnf -y install $root/a.rpm\n")
    }

    @Test
    fun `a refusal and a failure are told apart`() = runBlocking<Unit> {
        program("dnf")
        script(launcher, "")
        for ((code, words) in mapOf(126 to "permission", 127 to "permission", 1 to "couldn't install")) {
            program("pkexec", "exit $code")
            assertTrue(words in assertFailsWith<UpdateException> { LinuxUpdate(launcher, null, root).install(file("a.rpm")) }.message)
        }
    }

    @Test
    fun `an AppImage is exchanged in its place`() = runBlocking<Unit> {
        val image = script(root.resolve("apps/UniVPN.AppImage"), "old")
        val next = script(root.resolve("next"), "echo \"new \$APPIMAGE \$@\" > $calls")
        val update = LinuxUpdate(launcher, image, root)
        assertEquals("-x86_64.AppImage", update.ending)
        val last = update.install(next)
        assertTrue("old" in Files.readString(image))
        last.run()
        waitFor("new  --after $me\n")
        assertEquals(listOf(image), Files.list(image.parent).use { it.toList() })
    }

    @Test
    fun `as a service of systemd, UniVPN gives the new one a place of its own`() = runBlocking<Unit> {
        Files.writeString(Files.createDirectories(root.resolve("proc/self")).resolve("cgroup"), "0::/app.slice/run-1.service\n")
        val image = script(root.resolve("apps/UniVPN.AppImage"), "old")
        val next = script(root.resolve("next"), "echo \"new \$@\" > $calls; sleep 1")
        program("systemd-run", "while [ \"\${1#--}\" != \"\$1\" ]; do shift; done; echo \"scope \$@\" > $calls.scope; mkdir $root/proc/\$\$; echo scope > $root/proc/\$\$/cgroup; exec \"\$@\"")
        LinuxUpdate(launcher, image, root).install(next).run()
        waitFor("new --after $me\n")
        assertEquals("scope $image --after $me\n", Files.readString(root.resolve("calls.scope")))

        // Without an answer from systemd it is started in the plain way.
        Files.delete(calls)
        program("systemd-run", "exit 1")
        LinuxUpdate(launcher, image, root).install(next).run()
        waitFor("new --after $me\n")
    }

    @Test
    fun `other copies are left alone`() {
        program("pkexec"); program("dnf")
        assertNull(LinuxUpdate(null, null, root).ending)
        assertNull(LinuxUpdate(root.resolve("home/UniVPN"), null, root).ending)
    }
}
