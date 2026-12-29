package app.univpn.desktop

import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol
import app.univpn.persistence.SqliteGroupRepository
import app.univpn.persistence.SqliteProfileRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

const val SEEDS = 4
const val MANY = 24

fun seed(app: TestApp) = runBlocking {
    val service = ProfileService(SqliteProfileRepository(app.database), SqliteGroupRepository(app.database), app.vault)
    listOf(
        Triple("Office", VpnProtocol.FORTINET, "vpn.example.com"),
        Triple("Berlin datacenter", VpnProtocol.IKEV2, "berlin.example.net"),
        Triple("Home router", VpnProtocol.L2TP, "home.example.org"),
        Triple("Jump host", VpnProtocol.SSH, "bastion.example.com"),
    ).forEach { (name, protocol, host) ->
        val defaults = ProtocolForm.fields(protocol).mapNotNull { f -> f.default?.let { f.key to it } }.toMap()
        val draft = ProfileDraft(
            name, protocol, values = defaults + mapOf(FieldKeys.HOST to host, FieldKeys.USERNAME to "sam"),
            secrets = mapOf(SecretName.PASSWORD to SecretValue.of("pw")) + if (protocol == VpnProtocol.L2TP) mapOf(SecretName.PRESHARED_KEY to SecretValue.of("key")) else emptyMap(),
        )
        check(service.create(draft) is Outcome.Ok) { name }
    }
}

/** A company with many branches: a group, two favorites, and passwords that [ScriptedEngine] accepts. */
fun seedMany(app: TestApp) = runBlocking {
    val service = ProfileService(SqliteProfileRepository(app.database), SqliteGroupRepository(app.database), app.vault)
    check(service.saveGroup(null, "Branches") is Outcome.Ok)
    val group = service.observeGroups().first().single().id
    val defaults = ProtocolForm.fields(VpnProtocol.FORTINET).mapNotNull { f -> f.default?.let { f.key to it } }.toMap()
    for (i in 1..MANY) {
        val name = "Branch %02d".format(i)
        val draft = ProfileDraft(
            name, VpnProtocol.FORTINET, group, defaults + mapOf(FieldKeys.HOST to "vpn%02d.example.com".format(i), FieldKeys.USERNAME to "sam"),
            mapOf(SecretName.PASSWORD to SecretValue.of("right")),
        )
        val saved = service.create(draft)
        check(saved is Outcome.Ok) { name }
        if (i == 5 || i == 12) check(service.setFavorite(saved.value.id, true) is Outcome.Ok)
    }
}
