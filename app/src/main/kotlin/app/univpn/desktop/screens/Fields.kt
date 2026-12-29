package app.univpn.desktop.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Rule
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.design.UniSecretField
import app.univpn.desktop.design.UniTextField
import app.univpn.domain.FieldKeys
import app.univpn.domain.FieldKind
import app.univpn.domain.FieldSpec
import app.univpn.domain.GroupId
import app.univpn.domain.ProfileGroup
import app.univpn.domain.SecretName

/** Draws the declared fields of a protocol. Shared by the Add VPN wizard and the profile editor. */
@Composable
fun ProtocolFields(
    fields: List<FieldSpec>,
    values: Map<String, String>,
    secrets: Map<String, String>,
    errors: Map<String, String>,
    onChange: (FieldSpec, String) -> Unit,
    storedSecrets: Set<SecretName> = emptySet(),
    storedHint: String = "Saved. Type to replace it.",
    onForget: ((SecretName) -> Unit)? = null,
) = Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
    fields.forEach { field ->
        val name = field.secretName
        val stored = name != null && name in storedSecrets
        if (field.kind == FieldKind.CHOICE) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoiceField(field.label, field.choices, values[field.key] ?: field.default.orEmpty(), { it }) { onChange(field, it) }
                field.hint?.let { Muted(it) }
            }
        } else {
            Column {
                val hint = if (stored) storedHint else field.hint
                val error = errors[field.key]
                if (name != null && field.kind != FieldKind.SECRET_MULTILINE) key(field.key) {
                    UniSecretField(field.label, secrets[field.key].orEmpty(), { onChange(field, it) }, hint = hint, error = error, required = field.required)
                } else UniTextField(
                    field.label, (if (name != null) secrets[field.key] else values[field.key]).orEmpty(), { onChange(field, it) },
                    hint = hint, error = error, required = field.required,
                    lines = if (field.kind == FieldKind.CERTIFICATE || field.kind == FieldKind.SECRET_MULTILINE) 4 else 1,
                )
                if (stored && !field.required && onForget != null) {
                    UniButton("Remove saved ${field.label.lowercase()}", { onForget(name) }, kind = ButtonKind.QUIET)
                }
            }
        }
    }
}

/** Settings that most people never need, folded away until they ask for them or one has an error. */
@Composable
fun NetworkOptionFields(fields: List<FieldSpec>, values: Map<String, String>, errors: Map<String, String>, onChange: (FieldSpec, String) -> Unit) {
    if (fields.isEmpty()) return
    var opened by remember { mutableStateOf(false) }
    val open = opened || fields.any { it.key in errors }
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Rule()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Network options", style = Uni.type.bodyStrong)
                val changed = fields.filter { f -> values[f.key].orEmpty().let { it.isNotBlank() && it != f.default } }
                Muted(if (changed.isEmpty()) fields.joinToString { SHORT.getValue(it.key) }.replaceFirstChar(Char::uppercase) else "Changed: ${changed.joinToString { SHORT.getValue(it.key) }}")
            }
            UniButton(if (open) "Hide options" else "Show options", { opened = !open }, kind = ButtonKind.QUIET)
        }
        if (open) ProtocolFields(fields, values, emptyMap(), errors, onChange)
    }
}

private val SHORT = mapOf(
    FieldKeys.KILL_SWITCH to "kill switch", FieldKeys.NET_IPV6 to "IPv6", FieldKeys.NET_EXCLUDE to "networks outside the VPN",
    FieldKeys.NET_INCLUDE to "more networks for the VPN", FieldKeys.NET_DNS to "DNS servers",
)

@Composable
fun <T> ChoiceField(label: String, options: List<T>, selected: T, text: (T) -> String, modifier: Modifier = Modifier, onSelect: (T) -> Unit) {
    Column(modifier, Arrangement.spacedBy(6.dp)) {
        Text(label, style = Uni.type.smallStrong)
        MenuButton(text(selected), options.map { text(it) to { onSelect(it) } })
    }
}

@Composable
fun MenuButton(text: String, items: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        UniButton(text, { open = true }, kind = ButtonKind.SECONDARY, icon = UniIcons.ChevronDown)
        DropdownMenu(open, { open = false }, containerColor = Uni.colors.surface) {
            items.forEach { (label, action) -> DropdownMenuItem({ Text(label, style = Uni.type.body) }, { open = false; action() }) }
        }
    }
}

@Composable
fun GroupPicker(groups: List<ProfileGroup>, selected: GroupId?, onSelect: (GroupId?) -> Unit) {
    if (groups.isEmpty()) return
    val options = listOf<ProfileGroup?>(null) + groups
    ChoiceField("Group", options, groups.firstOrNull { it.id == selected }, { it?.name ?: "No group" }) { onSelect(it?.id) }
}

@Composable
fun Fact(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
        Muted(label, Modifier.weight(0.38f))
        Text(value, Modifier.weight(0.62f), style = Uni.type.small)
    }
}
