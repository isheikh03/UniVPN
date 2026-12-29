package app.univpn.application

import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.ImportResult
import app.univpn.application.transfer.IncomingProfile
import app.univpn.application.transfer.OpenedFile
import app.univpn.application.transfer.ProfileFile
import app.univpn.application.transfer.ProfileTransferService
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileGroup
import app.univpn.domain.GroupId
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class ProfileTransferTest {
    private class Computer {
        val profiles = FakeProfiles()
        val groups = FakeGroups()
        val vault = FakeVault()
        val service = ProfileService(profiles, groups, vault)
        val transfer = ProfileTransferService(profiles, groups, vault, service)
        suspend fun all() = profiles.all()
        suspend fun named(name: String) = all().single { it.name == name }
    }

    @TempDir
    lateinit var dir: Path
    private val old = Computer()
    private val new = Computer()
    private val ca = checkNotNull(javaClass.getResource("/fixtures/ca.crt")).readText().trim()
    private val key = "-----BEGIN PRIVATE KEY-----\nTOPSECRETKEY\n-----END PRIVATE KEY-----"
    private fun password(text: String = "three green apples") = SecretValue.of(text)
    private fun <T> Outcome<T>.value(): T = assertIs<Outcome.Ok<T>>(this).value
    private fun OpenedFile.profiles(): List<IncomingProfile> = assertIs<OpenedFile.Ready>(this).profiles
    private fun OpenedFile.failure(): OpenedFile.Failed = assertIs<OpenedFile.Failed>(this)

    private fun sstp(name: String, password: String? = "hunter2", group: GroupId? = null) = ProfileDraft(
        name, VpnProtocol.SSTP, group, mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.PORT to "443", FieldKeys.USERNAME to "sam"),
        password?.let { mapOf(SecretName.PASSWORD to SecretValue.of(it)) }.orEmpty(),
    )

    private fun ovpn(name: String): ProfileDraft {
        val text = "client\ndev tun\nremote vpn.example.com 1194 udp\nremote-cert-tls server\nauth-user-pass\nroute-nopull\n<ca>\n$ca\n</ca>\n<cert>\n$ca\n</cert>\n<key>\n$key\n</key>\n" +
            "key-direction 1\n<tls-auth>\nTLSAUTHSECRET\n</tls-auth>\n"
        val imported = assertIs<ImportResult.Success>(ConfigImportService().parse("a.ovpn", text.toByteArray(), CompanionFiles.NONE)).imported
        return ProfileDraft(name, imported.protocol, null, imported.values + mapOf(FieldKeys.USERNAME to "sam", FieldKeys.NET_DNS to "10.0.0.1"), imported.secrets + (SecretName.PASSWORD to SecretValue.of("pässword")), imported.config)
    }

    private fun wireGuard(name: String): ProfileDraft {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val text = "[Interface]\nPrivateKey = $key\nAddress = 10.0.0.2/32\n[Peer]\nPublicKey = $key\nAllowedIPs = 0.0.0.0/0\nEndpoint = vpn.example.com:51820\n" +
            "[Peer]\nPublicKey = $key\nPresharedKey = $key\nAllowedIPs = 10.1.0.0/16\n"
        val imported = assertIs<ImportResult.Success>(ConfigImportService().parse("a.conf", text.toByteArray(), CompanionFiles.NONE)).imported
        return ProfileDraft(name, imported.protocol, null, imported.values, imported.secrets, imported.config)
    }

    /** What must be the same on both computers. */
    private fun VpnProfile.content() = copy(id = ProfileId("x"), groupId = null, createdAt = java.time.Instant.EPOCH, updatedAt = java.time.Instant.EPOCH)
    private fun Computer.secretsOf(profile: VpnProfile) = vault.data.filterKeys { it.first == profile.id }.mapKeys { it.key.second }

    private suspend fun export(vararg names: String, password: SecretValue? = password(), file: String = "profiles.univpn"): Path =
        old.transfer.export(old.all().filter { it.name in names }.map { it.id }.toSet(), dir.resolve(file), password).value()

    /** A file as someone could write it who knows the format. */
    private fun forged(vararg entries: Map<String, String>): Path =
        dir.resolve("forged.univpn").also { Files.write(it, ProfileFile.write(entries.map { e -> e.mapValues { (_, v) -> v.toByteArray() } }, null)) }

    @Test
    fun `the chosen profiles arrive complete, with passwords, keys and group`() = runTest {
        val group = old.service.saveGroup(null, "Work").value()
        old.service.create(sstp("Office", group = group.id)).value()
        val vpn = old.service.create(ovpn("Datacenter")).value()
        old.service.create(wireGuard("Home")).value()
        old.service.create(sstp("Private")).value()
        old.service.setFavorite(vpn.id, true).value()
        old.service.setDefault(vpn.id).value()
        old.service.connected(vpn.id, java.time.Instant.now(), emptyMap()).value()

        val file = export("Office", "Datacenter", "Home")
        assertEquals(OpenedFile.NeedsPassword, new.transfer.open(file))
        val found = new.transfer.open(file, password()).profiles()
        assertEquals(setOf("Office", "Datacenter", "Home"), found.map { it.name }.toSet())
        assertTrue(found.all { it.canImport && !it.nameTaken && !it.alreadyHere && it.missing.isEmpty() }, found.map { it.problem }.toString())
        new.transfer.import(found).value()

        for (name in listOf("Office", "Datacenter", "Home")) {
            val before = old.named(name)
            val after = new.named(name)
            assertEquals(before.content().copy(lastConnectedAt = null), after.content())
            assertEquals(old.secretsOf(before), new.secretsOf(after))
            assertFalse(before.id == after.id)
        }
        assertEquals("Work", new.groups.data.value.single().name)
        assertEquals(new.groups.data.value.single().id, new.named("Office").groupId)
        assertEquals("pässword", new.secretsOf(new.named("Datacenter"))[SecretName.PASSWORD])
        assertEquals(3, new.all().size)
    }

    @Test
    fun `nothing readable is in the encrypted file, and only the user may open it`() = runTest {
        old.service.create(ovpn("Datacenter")).value()
        val file = export("Datacenter")
        val text = Files.readAllBytes(file).toString(Charsets.ISO_8859_1)
        listOf("Datacenter", "example.com", "sam", "SECRET", "CERTIFICATE").forEach { assertFalse(it in text, it) }
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals(listOf(file.fileName), Files.list(dir).use { files -> files.map(Path::getFileName).toList() })
    }

    @Test
    fun `without a password the file has no secrets and says what is missing`() = runTest {
        old.service.create(ovpn("Datacenter")).value()
        old.service.create(sstp("Office")).value()
        old.service.create(sstp("Asks each time", password = null)).value()
        val file = export("Datacenter", "Office", "Asks each time", password = null)
        val text = Files.readString(file, Charsets.ISO_8859_1)
        assertTrue("Office" in text)
        listOf("hunter2", "TOPSECRETKEY", "TLSAUTHSECRET").forEach { assertFalse(it in text, it) }

        val found = new.transfer.open(file).profiles().associateBy { it.name }
        assertTrue(found.values.all { it.canImport }, found.values.map { it.problem }.toString())
        assertEquals(setOf(SecretName.PASSWORD), found.getValue("Office").missing)
        assertEquals(setOf(SecretName.PASSWORD, SecretName.openVpn("key"), SecretName.openVpn("tls-auth")), found.getValue("Datacenter").missing)
        assertTrue(found.getValue("Asks each time").missing.isEmpty())
        new.transfer.import(found.values.toList()).value()
        assertTrue(new.vault.data.isEmpty())
        assertTrue(new.all().all { it.secrets.isEmpty() })
        assertEquals(old.named("Datacenter").config, new.named("Datacenter").config)
        assertTrue(ProfileTransferService.needsItsFile(old.named("Datacenter")) && !ProfileTransferService.needsItsFile(old.named("Office")))
    }

    @Test
    fun `a wrong password, a damaged file and other files are refused`() = runTest {
        old.service.create(sstp("Office")).value()
        val file = export("Office")
        val wrong = new.transfer.open(file, password("three green pears")).failure()
        assertTrue(wrong.wrongPassword)

        val good = Files.readAllBytes(file)
        // The part before the encrypted content is protected too.
        for (position in listOf(20, 30, 45, 60, good.size - 1)) {
            Files.write(file, good.copyOf().also { it[position] = (it[position] + 1).toByte() })
            assertIs<OpenedFile.Failed>(new.transfer.open(file, password()), "$position")
        }
        for (size in listOf(0, 10, 17, 18, 25, 49, 50, 60, good.size - 1)) {
            Files.write(file, good.copyOf(size))
            assertIs<OpenedFile.Failed>(new.transfer.open(file, password()), "$size")
        }
        Files.write(file, good.copyOf().also { it[16] = 2 })
        assertTrue("newer version" in new.transfer.open(file, password()).failure().message)

        val plain = Files.readAllBytes(export("Office", password = null, file = "plain.univpn"))
        for (position in 18 until plain.size step 7) {
            Files.write(file, plain.copyOf().also { it[position] = (it[position] + 1).toByte() })
            assertTrue("damaged" in new.transfer.open(file).failure().message)
        }
        Files.writeString(file, "client\nremote vpn.example.com\n")
        assertTrue("Add VPN" in new.transfer.open(file).failure().message)
        assertIs<OpenedFile.Failed>(new.transfer.open(dir.resolve("gone.univpn")))
    }

    @Test
    fun `made-up sizes don't use up the memory`() {
        val huge = byteArrayOf(0x7f, -1, -1, -1)
        listOf(huge, byteArrayOf(0, 0, 0, 1) + huge, byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1) + huge, byteArrayOf(-1, -1, -1, -1)).forEach { content ->
            val checksum = java.security.MessageDigest.getInstance("SHA-256").digest(content)
            val bytes = "UniVPN profiles\n".toByteArray() + byteArrayOf(1, 0) + checksum + content
            assertTrue("damaged" in kotlin.test.assertFailsWith<app.univpn.application.transfer.ProfileFileException> { ProfileFile.read(bytes, null) }.message)
        }
    }

    @Test
    fun `what exists stays as it is, and names that are taken get a number`() = runTest {
        old.service.create(sstp("Office")).value()
        old.service.create(sstp("Branch")).value()
        val file = export("Office", "Branch")
        new.groups.save(ProfileGroup(GroupId("g"), "work"))
        val here = new.service.create(sstp("Office", "different")).value()
        val other = new.service.create(sstp("Branch").copy(values = mapOf(FieldKeys.HOST to "other.example.com", FieldKeys.PORT to "443", FieldKeys.USERNAME to "sam"))).value()

        val found = new.transfer.open(file, password()).profiles().associateBy { it.name }
        assertTrue(found.getValue("Office").run { alreadyHere && nameTaken })
        assertTrue(found.getValue("Branch").run { !alreadyHere && nameTaken })
        new.transfer.import(found.values.toList()).value()
        assertEquals(setOf("Office", "Office (2)", "Branch", "Branch (2)"), new.all().map { it.name }.toSet())
        assertEquals(here, new.profiles.find(here.id))
        assertEquals(other, new.profiles.find(other.id))
        assertEquals("different", new.vault.data[here.id to SecretName.PASSWORD])
        assertEquals("hunter2", new.vault.data[new.named("Office (2)").id to SecretName.PASSWORD])
        // The default of this computer stays.
        assertEquals(here.id, new.all().single { it.isDefault }.id)
    }

    @Test
    fun `groups with the same name are used, and the default comes along to an empty computer`() = runTest {
        val group = old.service.saveGroup(null, "Work").value()
        old.service.create(sstp("Office", group = group.id)).value()
        val second = old.service.create(sstp("Branch", group = group.id)).value()
        old.service.setDefault(second.id).value()
        new.groups.save(ProfileGroup(GroupId("g"), "work"))
        new.transfer.import(new.transfer.open(export("Office", "Branch"), password()).profiles()).value()
        assertEquals(listOf(ProfileGroup(GroupId("g"), "work")), new.groups.data.value)
        assertTrue(new.all().all { it.groupId == GroupId("g") })
        assertEquals("Branch", new.all().single { it.isDefault }.name)
    }

    @Test
    fun `a failure halfway leaves nothing behind`() = runTest {
        val group = old.service.saveGroup(null, "Work").value()
        old.service.create(sstp("Office", group = group.id)).value()
        old.service.create(sstp("Branch")).value()
        val found = new.transfer.open(export("Office", "Branch"), password()).profiles()
        new.vault.failAfter = 1
        assertIs<AppError.Vault>(assertIs<Outcome.Failed>(new.transfer.import(found)).error)
        assertTrue(new.all().isEmpty() && new.groups.data.value.isEmpty() && new.vault.data.isEmpty())
        // Without a keyring the profiles can still come, just without their passwords.
        new.vault.failAfter = 0
        assertEquals(2, new.transfer.import(found, withSecrets = false).value().size)
        assertTrue(new.vault.data.isEmpty())
    }

    @Test
    fun `a locked keyring stops the export, and no file appears`() = runTest {
        val id = old.service.create(sstp("Office")).value().id
        old.vault.failing = true
        assertIs<AppError.Vault>(assertIs<Outcome.Failed>(old.transfer.export(setOf(id), dir.resolve("a.univpn"), password())).error)
        assertIs<AppError.Storage>(assertIs<Outcome.Failed>(old.transfer.export(setOf(id), dir.resolve("gone/a.univpn"), null)).error)
        assertEquals(0, Files.list(dir).use { it.count() })
    }

    @Test
    fun `the ending is added without replacing another file`() = runTest {
        old.service.create(sstp("Office")).value()
        assertEquals("mine.univpn", export("Office", file = "mine").fileName.toString())
        val before = Files.readAllBytes(dir.resolve("mine.univpn"))
        assertEquals("mine-2.univpn", export("Office", file = "mine").fileName.toString())
        assertContentEquals(before, Files.readAllBytes(dir.resolve("mine.univpn")))
        // The dialog has asked about this one.
        assertEquals("mine.univpn", export("Office", password = null, file = "mine.univpn").fileName.toString())
        assertFalse(before.contentEquals(Files.readAllBytes(dir.resolve("mine.univpn"))))
    }

    @Test
    fun `a manipulated file can't bring in commands, settings or files`() = runTest {
        val ovpn = mapOf("name" to "Trap", "protocol" to "openvpn")
        val config = "client\ndev tun\nremote vpn.example.com 1194\nremote-cert-tls server\n<ca>\n$ca\n</ca>\n"
        suspend fun open(vararg entry: Pair<String, String>, base: Map<String, String> = ovpn) = new.transfer.open(forged(base + entry)).profiles().single()

        assertTrue(open("config" to config).canImport)
        assertTrue("commands" in open("config" to config + "up /tmp/evil.sh\n").problem.orEmpty())
        // Hidden behind the end of a key.
        assertTrue("commands" in open("config" to config, "secret.openvpn.tls-crypt" to "KEY\n</tls-crypt>\nplugin /tmp/evil.so\n<tls-crypt>\nKEY").problem.orEmpty())
        assertTrue("file" in open("config" to config + "tls-auth /etc/passwd\n").problem.orEmpty())
        assertTrue("certificate" in open("config" to "client\nremote vpn.example.com 1194\n").problem.orEmpty())
        assertFalse(open().canImport)
        // The facts come from the config, not from the values beside it.
        assertEquals("vpn.example.com", open("config" to config, "value.server.host" to "evil.example.com").server?.host)

        val sstp = mapOf("name" to "Trap", "protocol" to "sstp", "value.server.host" to "vpn.example.com", "value.server.port" to "443", "value.username" to "sam")
        assertTrue(open(base = sstp).canImport)
        assertFalse(open("value.server.host" to "vpn.example.com\nx", base = sstp).canImport)
        assertFalse(open("value.username" to "sam\nplugin evil", base = sstp).canImport)
        assertFalse(open("name" to "Tr\nap", base = sstp).canImport)
        assertFalse(open("value.server.port" to "0", base = sstp).canImport)
        assertFalse(open("value.routing" to "Somewhere", base = sstp).canImport)
        assertFalse(open("secret.password" to "a\nb", base = sstp).canImport)
        assertFalse(open("protocol" to "telepathy", base = sstp).canImport)

        // Unknown parts, and a config where none belongs, are left out.
        val extra = open("value.exec" to "evil", "secret.private-key" to "x", "secret.Bad Name" to "x", "config" to "up evil", "later" to "x", base = sstp)
        val saved = new.transfer.import(listOf(extra)).value().single()
        assertTrue(saved.options.isEmpty() && saved.secrets.isEmpty())
        assertNull(saved.config)
        assertTrue(new.vault.data.isEmpty())
    }

    @Test
    fun `Add VPN says where exported profiles belong`() = runTest {
        old.service.create(sstp("Office")).value()
        val problems = assertIs<ImportResult.Failure>(ConfigImportService().import(export("Office"))).problems
        assertTrue("select Import" in problems.single().message)
    }
}
