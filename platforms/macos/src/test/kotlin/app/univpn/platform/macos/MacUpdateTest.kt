package app.univpn.platform.macos

import app.univpn.platform.UpdateException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MacUpdateTest {
    @TempDir
    lateinit var dir: Path
    private val app get() = dir.resolve("Applications/UniVPN.app")
    private val program get() = app.resolve("Contents/MacOS/UniVPN")
    private fun apps() = Files.list(app.parent).use { all -> all.map { "${it.fileName}" }.toList() }

    private fun installed(): MacUpdate {
        Files.createDirectories(program.parent)
        Files.writeString(program, "old")
        return MacUpdate(program, "aarch64")
    }

    private fun zip(text: String, path: String = "/UniVPN.app/Contents/MacOS/UniVPN"): Path {
        val zip = dir.resolve("new.zip")
        FileSystems.newFileSystem(URI("jar:${zip.toUri()}"), mapOf("create" to "true", "enablePosixFileAttributes" to "true")).use { inside ->
            Files.createDirectories(inside.getPath(path).parent)
            Files.writeString(inside.getPath(path), text)
            Files.setPosixFilePermissions(inside.getPath(path), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return zip
    }

    @Test
    fun `the program folder is exchanged at the end`() = runBlocking<Unit> {
        val update = installed()
        assertEquals("-mac-arm64.zip", update.ending)
        assertEquals("-mac-x64.zip", MacUpdate(program, "x86_64").ending)
        val called = dir.resolve("called")
        val last = update.install(zip("#!/bin/sh\necho \"\$@\" > $called.part; mv $called.part $called\n"))
        assertEquals("old", Files.readString(program))
        last.run()
        val end = System.nanoTime() + 10_000_000_000
        while (!Files.exists(called) && System.nanoTime() < end) Thread.sleep(20)
        assertEquals("--after ${ProcessHandle.current().pid()}\n", Files.readString(called))
        assertEquals(listOf("UniVPN.app"), apps())
    }

    @Test
    fun `a file without the program changes nothing`() = runBlocking<Unit> {
        val update = installed()
        assertFailsWith<UpdateException> { update.install(zip("x", "/Other.app/x")) }
        assertEquals("old", Files.readString(program))
        assertEquals(listOf("UniVPN.app"), apps())
    }

    @Test
    fun `a program outside of an app is left alone`() = assertNull(MacUpdate(dir.resolve("bin/UniVPN"), "aarch64").ending)
}
