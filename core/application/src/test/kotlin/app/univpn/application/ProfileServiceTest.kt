package app.univpn.application

import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileDraft
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProfileServiceTest {
    private val profiles = FakeProfiles()
    private val vault = FakeVault()
    private val service = ProfileService(profiles, FakeGroups(), vault)

    private fun draft(name: String = "Office", password: String? = "hunter2") = ProfileDraft(
        name, VpnProtocol.SSTP,
        values = mapOf(FieldKeys.HOST to " vpn.example.com ", FieldKeys.PORT to "443", FieldKeys.USERNAME to "sam"),
        secrets = password?.let { mapOf(SecretName.PASSWORD to SecretValue.of(it)) }.orEmpty(),
    )

    private fun <T> Outcome<T>.value(): T = assertIs<Outcome.Ok<T>>(this).value

    @Test
    fun `create stores the secret only in the vault`() = runTest {
        val saved = service.create(draft()).value()
        assertEquals(ServerAddress("vpn.example.com", 443), saved.server)
        assertEquals(setOf(SecretName.PASSWORD), profiles.all().single().secrets)
        assertEquals("hunter2", vault.data[saved.id to SecretName.PASSWORD])
        assertTrue("hunter2" !in profiles.all().toString())
        assertTrue(saved.isDefault, "The first profile becomes the default")
    }

    @Test
    fun `a failed save leaves no orphaned secret`() = runTest {
        profiles.failSaves = true
        assertIs<AppError.Storage>(assertIs<Outcome.Failed>(service.create(draft())).error)
        assertTrue(vault.data.isEmpty())
    }

    @Test
    fun `a locked vault stops the save`() = runTest {
        vault.failing = true
        assertIs<AppError.Vault>(assertIs<Outcome.Failed>(service.create(draft())).error)
        assertTrue(profiles.all().isEmpty())
    }

    @Test
    fun `editing keeps, replaces or forgets the saved password`() = runTest {
        val id = service.create(draft()).value().id
        assertEquals(setOf(SecretName.PASSWORD), service.update(id, draft("Renamed", null)).value().secrets)
        assertEquals("hunter2", vault.data[id to SecretName.PASSWORD])
        service.update(id, draft(password = "new")).value()
        assertEquals("new", vault.data[id to SecretName.PASSWORD])
        assertTrue(service.update(id, draft(password = null), setOf(SecretName.PASSWORD)).value().secrets.isEmpty())
        assertTrue(vault.data.isEmpty())
    }

    @Test
    fun `editing an imported profile keeps its config and import facts`() = runTest {
        val created = service.create(
            ProfileDraft(
                "Imported", VpnProtocol.OPENVPN, config = "client\n",
                values = mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.PORT to "1194", FieldKeys.OVPN_USER_PASS to "true", FieldKeys.USERNAME to "sam"),
            ),
        ).value()
        val edited = service.update(created.id, ProfileDraft("New name", VpnProtocol.OPENVPN, values = mapOf(FieldKeys.USERNAME to "alex"))).value()
        assertEquals("client\n", edited.config)
        assertEquals("true", edited.options[FieldKeys.OVPN_USER_PASS])
        assertEquals(created.server, edited.server)
        assertEquals("alex", edited.username)
        assertIs<Outcome.Failed>(service.update(created.id, ProfileDraft("x", VpnProtocol.OPENVPN)))
    }

    @Test
    fun `duplicate copies secrets and picks a free name`() = runTest {
        val source = service.create(draft()).value()
        val first = service.duplicate(source.id).value()
        val second = service.duplicate(source.id).value()
        assertEquals(listOf("Office (copy)", "Office (copy 2)"), listOf(first.name, second.name))
        assertEquals("hunter2", vault.data[second.id to SecretName.PASSWORD])
        service.delete(source.id).value()
        assertEquals("hunter2", vault.data[first.id to SecretName.PASSWORD])
    }

    @Test
    fun `delete keeps the profile when its secrets cannot be removed`() = runTest {
        val id = service.create(draft()).value().id
        vault.failing = true
        assertIs<Outcome.Failed>(service.delete(id))
        assertEquals(1, profiles.all().size)
    }

    @Test
    fun `reconcile drops references to secrets that are gone`() = runTest {
        val id = service.create(draft()).value().id
        vault.data.clear()
        assertEquals(1, service.reconcileCredentials().value())
        assertEquals(emptySet(), profiles.find(id)?.let(VpnProfile::secrets))
    }
}
