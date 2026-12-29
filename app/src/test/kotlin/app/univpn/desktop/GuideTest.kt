package app.univpn.desktop

import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ImportResult
import app.univpn.desktop.model.GuideGroup
import app.univpn.desktop.model.Guides
import app.univpn.domain.FieldKind
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileValidator
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The guide must not promise fields, values or files that the application refuses. */
class GuideTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val ways = Guides.ALL.flatMap { guide -> guide.ways.map { guide.id to it } }

    @Test
    fun `examples use the real fields and pass the real checks`() {
        val examples = ways.filter { it.second.example.isNotEmpty() }
        assertTrue(examples.size > 10)
        examples.forEach { (id, way) ->
            val fields = ProtocolForm.fields(way.protocol)
            val entered = way.example.filter { it.first != "Name" }.associate { (label, value) ->
                val field = assertNotNull(fields.firstOrNull { it.label == label }, "$id: ${way.protocol} has no field \"$label\"")
                // Text in parentheses describes a value.
                field to if (value.startsWith("(")) (if (field.kind == FieldKind.WIREGUARD_KEY) key else "something") else value
            }
            assertEquals(fields.filter { it in entered }, entered.keys.toList(), "$id: the example must follow the order of the form")
            val (secrets, values) = entered.entries.partition { it.key.kind.isSecret }
            val draft = ProfileDraft(
                way.example.first { it.first == "Name" }.second, way.protocol, values = fields.mapNotNull { f -> f.default?.let { f.key to it } }.toMap() + values.associate { it.key.key to it.value },
                secrets = secrets.associate { SecretName(it.key.key) to SecretValue.of(it.value) },
            )
            assertEquals(emptyList(), ProfileValidator.validate(draft), "$id: ${way.protocol}")
        }
    }

    @Test
    fun `sample files can be imported once the placeholders are filled in`() {
        val certificate = checkNotNull(javaClass.getResource("/fixtures/ca.crt")).readText().trim()
        val service = ConfigImportService()
        val companions = CompanionFiles { name -> (if (name.endsWith(".key")) "-----BEGIN PRIVATE KEY-----\nX\n-----END PRIVATE KEY-----" else certificate).toByteArray() }
        ways.mapNotNull { (id, way) -> way.sample?.let { Triple(id, way.protocol, it) } }.also { assertTrue(it.size > 6) }.forEach { (id, protocol, sample) ->
            val text = sample.lines().joinToString("\n") { line ->
                when {
                    line == "(your private key)" -> "-----BEGIN PRIVATE KEY-----\nX\n-----END PRIVATE KEY-----"
                    line.startsWith("(") -> certificate
                    else -> line.replace(Regex("= \\(.*\\)"), "= $key")
                }
            }
            val name = if (protocol == VpnProtocol.OPENVPN) "a.ovpn" else "a.conf"
            val imported = assertIs<ImportResult.Success>(service.parse(name, text.toByteArray(), companions), id).imported
            assertEquals(protocol, imported.protocol)
            assertTrue(imported.blocked.isEmpty(), id)
        }
    }

    @Test
    fun `every VPN type has a guide, and every link leads somewhere`() {
        VpnProtocol.entries.forEach { protocol ->
            val guide = Guides.of(protocol)
            if (protocol !in setOf(VpnProtocol.PPTP, VpnProtocol.HTTP_PROXY, VpnProtocol.HTTPS_PROXY)) assertTrue(guide.ways.any { it.protocol == protocol }, "$protocol")
        }
        Guides.START.forEach { (given, id) -> assertNotNull(Guides.find(id), given) }
        assertEquals(Guides.ALL.size, Guides.ALL.map { it.id }.toSet().size)
        GuideGroup.entries.forEach { group -> assertTrue(Guides.ALL.any { it.group == group }) }
        // A way without steps, or one that offers something insecure, helps nobody.
        ways.forEach { (id, way) -> assertTrue(way.steps.size >= 3 && !way.protocol.isLegacyInsecure, id) }
    }

    @Test
    fun `people find guides by the names they know`() {
        mapOf(
            "sophos" to "sophos", "FortiClient" to "forticlient", "fortigate vpn" to "forticlient", "open vpn" to "openvpn", "anyconnect" to "cisco", "aws" to "aws",
            "nordvpn" to "service", "globalprotect" to "unsupported", "psk" to "l2tp",
        ).forEach { (query, id) -> assertTrue(Guides.ALL.filter { it.matches(query) }.any { it.id == id }, query) }
        assertTrue(Guides.ALL.none { it.matches("zzz") })
    }
}
