package app.univpn.domain

/** What the user entered or imported, before it becomes a [VpnProfile]. */
data class ProfileDraft(
    val name: String,
    val protocol: VpnProtocol,
    val groupId: GroupId? = null,
    val values: Map<String, String> = emptyMap(),
    val secrets: Map<SecretName, SecretValue> = emptyMap(),
    val config: String? = null,
)

data class FieldError(val field: String, val message: String)

object ProfileValidator {
    const val NAME_FIELD = "name"
    private const val REQUIRED = "This is required."
    private const val MAX_NAME = 80
    private const val MAX_VALUE = 32_768
    private val MULTILINE = setOf(FieldKind.CERTIFICATE, FieldKind.CIDR_LIST, FieldKind.DNS_LIST)

    /** [storedSecrets] are already in the vault, so a required secret may be left empty when editing. */
    fun validate(draft: ProfileDraft, storedSecrets: Set<SecretName> = emptySet()): List<FieldError> = buildList {
        validateName(draft.name)?.let { add(FieldError(NAME_FIELD, it)) }
        if (draft.protocol == VpnProtocol.OPENVPN && draft.config == null) {
            add(FieldError("config", "OpenVPN needs an .ovpn file."))
        }
        for (field in ProtocolForm.fields(draft.protocol, draft.values)) {
            validateField(field, draft, storedSecrets)?.let { add(FieldError(field.key, it)) }
        }
    }

    /**
     * Whether a saved profile could have been made with UniVPN's forms. A manipulated backup could contain line breaks that
     * a system program would read as another setting. Certificates and lists may have several lines, and are parsed.
     */
    fun isIntact(profile: VpnProfile): Boolean {
        val lines = ProtocolForm.fields(profile.protocol, profile.options).filter { it.kind in MULTILINE }.map { it.key }.toSet()
        return profile.server?.let { NetworkSyntax.isHost(it.host) } != false &&
            (listOf(profile.name, profile.username.orEmpty()) + profile.options.filterKeys { it !in lines }.values).none { it.any(Char::isISOControl) }
    }

    fun validateName(name: String): String? = when {
        name.isBlank() -> "Enter a name."
        name.trim().length > MAX_NAME -> "Use $MAX_NAME characters or fewer."
        name.any(Char::isISOControl) -> "Remove line breaks and control characters."
        else -> null
    }

    private fun validateField(field: FieldSpec, draft: ProfileDraft, stored: Set<SecretName>): String? {
        val secret = field.secretName
        if (secret != null) {
            val value = draft.secrets[secret]?.takeUnless { it.isBlank }
                ?: return if (field.required && secret !in stored) REQUIRED else null
            return if (field.kind == FieldKind.WIREGUARD_KEY && !value.use { NetworkSyntax.isWireGuardKey(String(it).trim()) }) {
                "This is not a WireGuard key. Keys are 44 characters and end with =."
            } else null
        }
        val value = draft.values[field.key]?.trim().orEmpty()
        if (value.isEmpty()) return if (field.required) REQUIRED else null
        if (value.length > MAX_VALUE) return "This value is too long."
        return syntaxError(field, value)
    }

    private fun syntaxError(field: FieldSpec, value: String): String? {
        if (field.kind !in MULTILINE && value.any(Char::isISOControl)) return "Remove line breaks and control characters."
        val items = NetworkSyntax.splitList(value)
        return when (field.kind) {
            FieldKind.HOST -> "Enter a host name or IP address, without https://.".unless(NetworkSyntax.isHost(value))
            FieldKind.PORT -> "Enter a port from 1 to 65535.".unless(NetworkSyntax.parsePort(value) != null)
            FieldKind.NUMBER -> "Enter a whole number from 0 to 65535.".unless(value.toIntOrNull() in 0..65535)
            FieldKind.ENDPOINT -> "Use the form vpn.example.com:51820.".unless(NetworkSyntax.parseEndpoint(value) != null)
            FieldKind.CIDR_LIST -> items.firstOrNull { !NetworkSyntax.isCidr(it) }?.let { "\"$it\" is not an address range such as 10.0.0.0/24." }
            FieldKind.DNS_LIST -> items.firstOrNull { !NetworkSyntax.isHost(it) }?.let { "\"$it\" is not a valid DNS server or search domain." }
            FieldKind.WIREGUARD_PUBLIC_KEY -> "This is not a WireGuard key. Keys are 44 characters and end with =.".unless(NetworkSyntax.isWireGuardKey(value))
            FieldKind.CERTIFICATE -> "Paste the whole certificate, including the BEGIN and END lines."
                .unless("-----BEGIN CERTIFICATE-----" in value && "-----END CERTIFICATE-----" in value)
            FieldKind.CHOICE -> "Choose one of the listed options.".unless(value in field.choices)
            else -> null
        }
    }

    private fun String.unless(valid: Boolean): String? = if (valid) null else this
}
