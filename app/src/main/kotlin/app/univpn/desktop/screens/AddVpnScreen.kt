package app.univpn.desktop.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.univpn.application.Readiness
import app.univpn.application.ports.VaultStatus
import app.univpn.desktop.LocalHost
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Page
import app.univpn.desktop.design.ProtocolTag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.design.UniTextField
import app.univpn.desktop.model.AddVpnState
import app.univpn.desktop.model.AddVpnViewModel
import app.univpn.desktop.model.WizardStep
import app.univpn.domain.FieldKeys
import app.univpn.domain.FieldKind
import app.univpn.domain.FieldSection
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.ProfileValidator
import app.univpn.domain.ProtocolCategory
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProtocol

@Composable
fun AddVpnScreen(
    state: AddVpnState,
    groups: List<ProfileGroup>,
    showLegacy: Boolean,
    model: AddVpnViewModel,
    onPickFile: () -> Unit,
    onConnect: (ProfileId) -> Unit,
    onOpenProfile: (ProfileId) -> Unit,
    /** Opens the guide for a VPN type, or the list of guides. */
    onHelp: (VpnProtocol?) -> Unit,
    onCopy: (String) -> Unit,
) = Page(
    "Add VPN",
    actions = { if (state.step < WizardStep.DONE) UniButton("Guide", { onHelp(state.protocol) }, kind = ButtonKind.SECONDARY, icon = UniIcons.Guide) },
) {
    Steps(state.step)
    when (state.step) {
        WizardStep.TYPE -> ChooseType(showLegacy, onPickFile, model)
        WizardStep.CONFIGURE -> if (state.fromFile) ImportFile(state, onPickFile, model) else Manual(state, model)
        WizardStep.CREDENTIALS -> Credentials(state, model)
        WizardStep.REVIEW -> Review(state, groups, model, onCopy)
        WizardStep.DONE -> Done(state, model, onConnect, onOpenProfile, onCopy)
    }
    if (state.step in WizardStep.CONFIGURE..WizardStep.REVIEW) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
            UniButton("Back", model::back, kind = ButtonKind.SECONDARY, enabled = !state.saving)
            UniButton(if (state.step == WizardStep.REVIEW) "Save profile" else "Continue", model::next, enabled = state.canContinue)
        }
    }
}

@Composable
private fun Steps(current: WizardStep) {
    val c = Uni.colors
    val description = "Step ${current.ordinal + 1} of ${WizardStep.entries.size}: ${current.title}"
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = description }, Arrangement.spacedBy(8.dp)) {
        WizardStep.entries.forEach { step ->
            val reached = step <= current
            Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth().size(4.dp).clip(CircleShape).background(if (reached) c.accent else c.line))
                Text(step.title, style = if (step == current) Uni.type.smallStrong else Uni.type.small, color = if (step == current) c.text else c.muted, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ChooseType(showLegacy: Boolean, onPickFile: () -> Unit, model: AddVpnViewModel) {
    val c = Uni.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(c.accentSoft).clickable(role = Role.Button) { model.chooseFile(); onPickFile() }.padding(20.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Icon(UniIcons.File, null, Modifier.size(28.dp), c.onAccentSoft)
        Column(Modifier.weight(1f)) {
            Text("Import a file", style = Uni.type.heading, color = c.onAccentSoft)
            Text("The easiest way. Use the .ovpn or .conf file you were given.", style = Uni.type.small)
        }
        Icon(UniIcons.ChevronRight, null, Modifier.size(20.dp), c.onAccentSoft)
    }
    Muted("Or enter the details yourself")
    ProtocolCategory.entries.forEach { category ->
        val protocols = VpnProtocol.entries.filter { it.category == category && it.supportsManualEntry && (showLegacy || !it.isLegacyInsecure) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Heading(category.title)
            Column(Modifier.clip(shape).background(c.surface).border(1.dp, c.line, shape)) {
                protocols.forEach { protocol ->
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { model.chooseProtocol(protocol) }.padding(horizontal = 18.dp, vertical = 12.dp),
                        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(protocol.displayName, style = Uni.type.bodyStrong)
                            Muted(protocol.summary)
                            if (!model.canConnect(protocol)) Text("Can be saved, but not connected yet", style = Uni.type.small, color = c.warn)
                        }
                        Icon(UniIcons.ChevronRight, null, Modifier.size(18.dp), c.muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun ImportFile(state: AddVpnState, onPickFile: () -> Unit, model: AddVpnViewModel) {
    val imported = state.imported
    when {
        state.importing -> UniCard { Heading("Reading the file"); LinearProgressIndicator(Modifier.fillMaxWidth()) }
        imported == null -> {
            if (state.importProblems.isNotEmpty()) Notice(
                NoticeKind.ERROR, "This file can't be imported",
                detail = state.importProblems.take(6).joinToString("\n") { p -> (p.line?.let { "Line $it: " } ?: "") + p.message },
            )
            UniCard {
                Heading("Choose a configuration file")
                Muted("OpenVPN files end in .ovpn and WireGuard files in .conf. If your .ovpn came with certificate files, keep them in the same folder.")
                UniButton("Choose file", onPickFile, icon = UniIcons.File)
            }
        }
        else -> {
            UniCard {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(UniIcons.Check, null, Modifier.size(20.dp), Uni.colors.ok)
                    Heading("File read successfully", Modifier.weight(1f))
                    ProtocolTag(imported.protocol)
                }
                val server = imported.values[FieldKeys.HOST]?.let { ServerAddress(it, imported.values[FieldKeys.PORT]?.toIntOrNull()).toString() }
                    ?: imported.values[FieldKeys.wgPeer(0, "endpoint")]
                server?.let { Fact("Server", it) }
                if (imported.secrets.isNotEmpty()) Fact("Private keys", "${imported.secrets.size} found. They will be stored in ${LocalHost.current.vaultName}.")
                UniTextField("Name", state.name, model::setName, required = true, error = state.errors[ProfileValidator.NAME_FIELD])
                // The file already answers the rest.
                ProtocolFields(state.fields(FieldSection.CONNECTION).filter { it.kind == FieldKind.CHOICE }, state.values, state.secrets, state.errors, model::setField)
                NetworkOptionFields(state.fields(FieldSection.NETWORK), state.values, state.errors, model::setField)
                UniButton("Choose another file", onPickFile, kind = ButtonKind.QUIET)
            }
            if (imported.blocked.isNotEmpty()) Notice(
                NoticeKind.WARNING, "This file tries to run commands on your computer",
                detail = "UniVPN never runs commands from imported files. Affected lines: " +
                    imported.blocked.joinToString { "${it.directive} (line ${it.line})" } +
                    ". Most connections work without them, but some may not set DNS as intended.",
            ) {
                Row(
                    Modifier.toggleable(state.dropBlocked, role = Role.Checkbox, onValueChange = model::setDropBlocked).padding(vertical = 4.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
                ) {
                    Checkbox(state.dropBlocked, null)
                    Text("Import without these commands", style = Uni.type.smallStrong)
                }
            }
            if (imported.notices.isNotEmpty()) Notice(NoticeKind.INFO, "Good to know", detail = imported.notices.joinToString("\n"))
        }
    }
}

@Composable
private fun Manual(state: AddVpnState, model: AddVpnViewModel) {
    val protocol = state.protocol ?: return
    if (protocol.isLegacyInsecure) Notice(
        NoticeKind.WARNING, "${protocol.displayName} is not secure", detail = "Its encryption can be broken. Use it only if you have no other choice.",
    )
    UniCard(spacing = 18.dp) {
        Heading(protocol.displayName)
        UniTextField("Name", state.name, model::setName, required = true, hint = "How it appears in your list, for example Office.", error = state.errors[ProfileValidator.NAME_FIELD])
        ProtocolFields(state.fields(FieldSection.CONNECTION), state.values, state.secrets, state.errors, model::setField)
        NetworkOptionFields(state.fields(FieldSection.NETWORK), state.values, state.errors, model::setField)
    }
}

@Composable
private fun Credentials(state: AddVpnState, model: AddVpnViewModel) {
    val fields = state.fields(FieldSection.CREDENTIALS)
    UniCard(spacing = 18.dp) {
        Heading("Sign-in details")
        if (fields.isEmpty()) Text("Nothing to enter. This connection signs in with the keys from your file.")
        else ProtocolFields(
            fields, state.values, state.secrets, state.errors, model::setField,
            storedSecrets = state.importedSecrets, storedHint = "Read from the file. Type to replace it.",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(UniIcons.Lock, null, Modifier.size(18.dp), Uni.colors.muted)
            Muted("Passwords and keys are saved in ${LocalHost.current.vaultName}, never in UniVPN's own files.")
        }
    }
}

@Composable
private fun Review(state: AddVpnState, groups: List<ProfileGroup>, model: AddVpnViewModel, onCopy: (String) -> Unit) {
    state.failure?.let { Notice(NoticeKind.ERROR, "The profile wasn't saved", detail = it) }
    state.betterType?.let { better ->
        Notice(
            NoticeKind.WARNING, "This server isn't ${state.protocol?.displayName}",
            detail = "It is a Fortinet FortiGate, so it only connects with the type ${better.displayName}. What you entered is kept.",
        ) { UniButton("Change to ${better.displayName}", model::useBetterType) }
    }
    UniCard {
        Heading(state.name)
        state.protocol?.let { ProtocolTag(it) }
        val server = state.values[FieldKeys.HOST]?.let { ServerAddress(it, state.values[FieldKeys.PORT]?.toIntOrNull()).toString() }
            ?: state.values[FieldKeys.wgPeer(0, "endpoint")]
        server?.let { Fact("Server", it) }
        state.values[FieldKeys.USERNAME]?.takeIf { it.isNotBlank() }?.let { Fact("Username", it) }
        GroupPicker(groups, state.groupId, model::setGroup)
    }
    when (val vault = state.vault) {
        is VaultStatus.Unavailable -> Notice(
            if (state.hasSecrets) NoticeKind.ERROR else NoticeKind.WARNING, vault.reason, detail = vault.guidance,
        ) { UniButton("Check again", model::check, kind = ButtonKind.QUIET) }
        is VaultStatus.Locked -> Notice(NoticeKind.INFO, "Your keyring is locked", detail = "Your system will ask for its password when you save.")
        is VaultStatus.Ready, null -> Unit
    }
    // Installing something for the wrong type would not help.
    if (state.betterType == null) (state.readiness as? Readiness.Blocked)?.let { NotReady(it, model::check, onCopy) }
}

@Composable
private fun Done(state: AddVpnState, model: AddVpnViewModel, onConnect: (ProfileId) -> Unit, onOpenProfile: (ProfileId) -> Unit, onCopy: (String) -> Unit) {
    val profile = state.saved ?: return
    Notice(NoticeKind.OK, "\"${profile.name}\" is saved")
    val blocked = state.readiness as? Readiness.Blocked
    if (blocked != null) NotReady(blocked, model::check, onCopy)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (blocked == null) UniButton("Connect now", { onConnect(profile.id) })
        UniButton("View profile", { model.reset(); onOpenProfile(profile.id) }, kind = if (blocked == null) ButtonKind.SECONDARY else ButtonKind.PRIMARY)
        UniButton("Add another", model::reset, kind = ButtonKind.SECONDARY)
    }
}
