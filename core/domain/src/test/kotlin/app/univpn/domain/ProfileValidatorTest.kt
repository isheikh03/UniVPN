package app.univpn.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProfileValidatorTest {
    private fun fields(draft: ProfileDraft, stored: Set<SecretName> = emptySet()) =
        ProfileValidator.validate(draft, stored).map { it.field }.toSet()

    @Test
    fun `empty form reports every required field`() {
        assertEquals(setOf("name", FieldKeys.HOST, FieldKeys.PORT, FieldKeys.USERNAME, "local-port"), fields(ProfileDraft("", VpnProtocol.SSH)))
    }

    @Test
    fun `defaults satisfy required fields of every manual protocol`() {
        for (protocol in VpnProtocol.entries.filter { it.supportsManualEntry }) {
            val specs = ProtocolForm.fields(protocol)
            assertEquals(specs.size, specs.map { it.key }.toSet().size, "$protocol has duplicate keys")
            val withDefaults = specs.filter { it.default != null }.associate { it.key to it.default!! }
            val bad = ProfileValidator.validate(ProfileDraft("x", protocol, values = withDefaults)).map { it.field }
            assertTrue(bad.none { it in withDefaults }, "$protocol default is invalid: $bad")
        }
    }

    @Test
    fun `a stored secret satisfies a required one`() {
        val draft = ProfileDraft("Office", VpnProtocol.IPSEC, values = mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.IPSEC_GROUP to "office", FieldKeys.USERNAME to "sam"))
        assertEquals(setOf("preshared-key"), fields(draft))
        assertEquals(emptySet(), fields(draft, setOf(SecretName.PRESHARED_KEY)))
    }

    @Test
    fun `rejects line breaks that could smuggle in extra settings`() {
        val draft = ProfileDraft(
            "x", VpnProtocol.SSTP,
            values = mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.PORT to "443", FieldKeys.USERNAME to "me\nup /bin/sh"),
        )
        assertEquals(setOf(FieldKeys.USERNAME), fields(draft))
    }

    @Test
    fun `OpenVPN needs an imported file`() = assertEquals(setOf("config"), fields(ProfileDraft("x", VpnProtocol.OPENVPN)))
}
