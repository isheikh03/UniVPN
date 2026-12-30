package app.univpn.engine.windowsclients

import app.univpn.platform.windows.UserRegistry
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class HelperServiceTest {
    private val account = "S-1-5-21-1-2-3-1001"

    @Test
    fun `the step with rights works only for an installed UniVPN, and takes nothing but an account`(@TempDir disk: Path) {
        val computer = object : UserRegistry {
            override fun text(key: String, name: String) = "${disk.resolve("Program Files")}"
            override fun number(key: String, name: String) = null
            override fun bytes(key: String, name: String) = null
            override fun setText(key: String, name: String, value: String) = error("Changes nothing")
            override fun remove(key: String, name: String) = error("Changes nothing")
        }
        fun place(folder: String): Path {
            val service = disk.resolve("$folder/service/univpn-service.exe")
            Files.createDirectories(service.parent)
            Files.write(service, byteArrayOf(1))
            return disk.resolve("$folder/UniVPN.exe")
        }
        val installed = disk.resolve("Program Files/UniVPN/UniVPN.exe")
        assertEquals(87, HelperService.run(listOf(account), installed, computer), "It has no service program")
        assertEquals(87, HelperService.run(listOf(account), place("Downloads/UniVPN"), computer))
        assertEquals(87, HelperService.run(listOf(account), null, computer))
        place("Program Files/UniVPN")
        for (wrong in listOf(emptyList(), listOf(account, "more"))) assertEquals(87, HelperService.run(wrong, installed, computer), "$wrong")
    }

    @Test
    fun `each account has services of its own, whose programs know the same options`() {
        assertEquals("${WireGuardService.tunnel(account)}-vpn", HelperService.name(account, Helper.COMPANY_VPN))
        assertEquals(Helper.entries.size, Helper.entries.map { HelperService.name(account, it) }.distinct().size)
        assertEquals("\"C:\\Program Files\\UniVPN\\service\\univpn-service.exe\" block", HelperService.command(Path.of("C:\\Program Files\\UniVPN\\service\\univpn-service.exe"), Helper.KILL_SWITCH))
        val source = Files.readString(Path.of("../../packaging/windows/service/univpn-service.c"))
        Helper.entries.forEach { assertContains(source, "wcscmp(line, L\"${it.word}\") == 0) option = L\"${it.option}\"") }
    }

    @Test
    fun `a helper that nobody was asked for listens only to UniVPN itself`() {
        for (wrong in listOf(listOf("1", "2", "other"), listOf("1", "2", "service", "more"), listOf("0", "2"), listOf("1"))) {
            assertEquals(87, ElevatedPart.serve(wrong, null) { error("It must not work") }, "$wrong")
        }
    }
}
