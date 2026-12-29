package app.univpn.application.importing

import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileValidator
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol

/** Parses wg-quick files. Everything becomes structured fields, so the original text is not kept. */
class WireGuardImporter : ConfigImporter {
    override fun accepts(fileName: String, text: String): Boolean =
        text.lineSequence().any { it.substringBefore('#').trim().equals("[Interface]", ignoreCase = true) }

    override fun parse(fileName: String, text: String, files: CompanionFiles): ImportResult {
        val problems = mutableListOf<ImportProblem>()
        val notices = mutableListOf<String>()
        val blocked = mutableListOf<BlockedLine>()
        val values = linkedMapOf<String, String>()
        val secrets = linkedMapOf<SecretName, SecretValue>()
        var peer = -1
        var section = ""

        fun append(key: String, value: String) = values.merge(key, value) { a, b -> "$a, $b" }

        text.lineSequence().forEachIndexed { index, raw ->
            val line = index + 1
            val content = raw.substringBefore('#').trim()
            if (content.isEmpty()) return@forEachIndexed
            if (content.startsWith("[")) {
                section = content.lowercase()
                when (section) {
                    "[interface]" -> Unit
                    "[peer]" -> peer++
                    else -> problems += ImportProblem(line, "Unknown section $content.")
                }
                return@forEachIndexed
            }
            val key = content.substringBefore('=').trim().lowercase()
            val value = content.substringAfter('=', "").trim()
            if (value.isEmpty()) {
                problems += ImportProblem(line, "\"${content.substringBefore('=').trim().take(40)}\" has no value.")
                return@forEachIndexed
            }
            if (section == "[interface]") when (key) {
                "privatekey" -> secrets[SecretName.WIREGUARD_PRIVATE_KEY] = SecretValue.of(value)
                "address" -> append(FieldKeys.WG_ADDRESS, value)
                "dns" -> append(FieldKeys.WG_DNS, value)
                "mtu" -> values[FieldKeys.WG_MTU] = value
                "listenport" -> values[FieldKeys.WG_LISTEN_PORT] = value
                "preup", "postup", "predown", "postdown" -> blocked += BlockedLine(line, content.substringBefore('=').trim())
                "table", "saveconfig", "fwmark" -> notices += "\"${content.substringBefore('=').trim()}\" is not used by UniVPN and was left out."
                else -> problems += ImportProblem(line, "Unknown setting \"${key.take(40)}\".")
            } else if (section == "[peer]") when (key) {
                "publickey" -> values[FieldKeys.wgPeer(peer, "public-key")] = value
                "presharedkey" -> secrets[SecretName.wireGuardPeerPsk(peer)] = SecretValue.of(value)
                "allowedips" -> append(FieldKeys.wgPeer(peer, "allowed-ips"), value)
                "endpoint" -> values[FieldKeys.wgPeer(peer, "endpoint")] = value
                "persistentkeepalive" -> values[FieldKeys.wgPeer(peer, "keepalive")] = if (value.equals("off", true)) "0" else value
                else -> problems += ImportProblem(line, "Unknown setting \"${key.take(40)}\".")
            } else problems += ImportProblem(line, "This setting is outside any section.")
        }

        if (peer < 0) problems += ImportProblem(null, "The file has no [Peer] section, so there is no server to connect to.")
        if (peer >= MAX_PEERS) problems += ImportProblem(null, "The file has more than $MAX_PEERS peers.")
        values[FieldKeys.WG_PEER_COUNT] = "${peer + 1}"
        val name = suggestName(fileName)
        if (problems.isEmpty()) {
            ProfileValidator.validate(ProfileDraft(name, VpnProtocol.WIREGUARD, values = values, secrets = secrets))
                .forEach { problems += ImportProblem(null, it.message) }
        }
        if (problems.isNotEmpty()) {
            secrets.values.forEach(SecretValue::close)
            return ImportResult.Failure(problems)
        }
        return ImportResult.Success(
            ImportedConfig(VpnProtocol.WIREGUARD, name, values, secrets, config = null, notices = notices.distinct(), blocked = blocked),
        )
    }

    private companion object {
        const val MAX_PEERS = 64
    }
}
