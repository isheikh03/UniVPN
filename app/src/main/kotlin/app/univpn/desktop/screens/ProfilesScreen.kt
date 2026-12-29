package app.univpn.desktop.screens

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.univpn.desktop.LocalHost
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.EmptyState
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.PageTitle
import app.univpn.desktop.design.PageWidth
import app.univpn.desktop.design.ProtocolTag
import app.univpn.desktop.design.Rule
import app.univpn.desktop.design.Tag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniDialog
import app.univpn.desktop.design.UniIconButton
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.design.UniTextField
import app.univpn.desktop.model.ProfileEditor
import app.univpn.desktop.model.ProfileFilter
import app.univpn.desktop.model.ProfilesDialog
import app.univpn.desktop.model.ProfilesState
import app.univpn.desktop.model.ProfilesViewModel
import app.univpn.domain.FieldSection
import app.univpn.domain.FieldSpec
import app.univpn.domain.ProfileValidator
import app.univpn.domain.ProtocolForm
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol

/** Scrollbars stand in the empty space beside the content, so that the content lines up with what is above it. */
private val BESIDE = 14.dp

@Composable
fun ProfilesScreen(state: ProfilesState, model: ProfilesViewModel, onImport: () -> Unit, onExport: () -> Unit, onAdd: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize(), Alignment.TopCenter) {
        val listWidth = (maxWidth * 0.26f).coerceIn(320.dp, 420.dp)
        Column(Modifier.widthIn(max = PageWidth.WIDE + 72.dp).fillMaxSize().padding(start = 36.dp, end = 36.dp, top = 30.dp, bottom = 20.dp), Arrangement.spacedBy(18.dp)) {
            PageTitle("VPN Profiles", actions = {
                UniButton("Import", onImport, kind = ButtonKind.SECONDARY, icon = UniIcons.Down)
                if (state.all.isNotEmpty()) UniButton("Export", onExport, kind = ButtonKind.SECONDARY, icon = UniIcons.Up)
                UniButton("Add VPN", onAdd, icon = UniIcons.Add)
            })
            when {
                !state.loaded -> Unit
                state.all.isEmpty() -> UniCard {
                    EmptyState(UniIcons.Profiles, "No profiles yet", "A profile holds everything needed to reach one VPN. Do you have some on another computer? Export them there, then select Import here.") {
                        UniButton("Add VPN", onAdd, icon = UniIcons.Add)
                    }
                }
                else -> Row(Modifier.fillMaxSize(), Arrangement.spacedBy(24.dp)) {
                    ProfileList(state, model, Modifier.width(listWidth).fillMaxHeight())
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        val scroll = rememberScrollState()
                        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = 12.dp)) {
                            val selected = state.selected
                            val editor = state.view.editor
                            when {
                                selected == null -> UniCard { EmptyState(UniIcons.Search, "Nothing matches", "Try another search or filter.") }
                                editor != null && editor.id == selected.id -> Editor(selected, editor, state, model)
                                else -> Details(selected, state, model)
                            }
                        }
                        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).offset(x = BESIDE).fillMaxHeight())
                    }
                }
            }
        }
    }
    state.view.dialog?.let { Dialogs(it, model) }
}

@Composable
private fun ProfileList(state: ProfilesState, model: ProfilesViewModel, modifier: Modifier) = Column(modifier, Arrangement.spacedBy(12.dp)) {
    ProfileSearch(state.view.query, model::search)
    ProfileFilters(state.groups, state.view.filter, model::filter)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val group = (state.view.filter as? ProfileFilter.Group)?.let { f -> state.groups.firstOrNull { it.id == f.id } }
        if (group == null) UniButton("New group", { model.open(ProfilesDialog.NameGroup(null)) }, kind = ButtonKind.QUIET, icon = UniIcons.Folder)
        else {
            UniButton("Rename group", { model.open(ProfilesDialog.NameGroup(group)) }, kind = ButtonKind.QUIET)
            UniButton("Delete group", { model.open(ProfilesDialog.DeleteGroup(group)) }, kind = ButtonKind.QUIET)
        }
    }
    Box(Modifier.weight(1f)) {
        val list = rememberLazyListState()
        LazyColumn(Modifier.fillMaxSize(), list, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(state.visible, { it.id.value }) { ProfileRow(it, it.id == state.selected?.id, model) }
        }
        VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).offset(x = BESIDE).fillMaxHeight())
    }
}

@Composable
private fun ProfileRow(profile: VpnProfile, active: Boolean, model: ProfilesViewModel) {
    val c = Uni.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (active) c.accentSoft else Color.Transparent)
            .selectable(active) { model.select(profile.id) }.padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Text(profile.name, style = Uni.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Muted("${profile.protocol.displayName}  ${profile.server?.host.orEmpty()}", maxLines = 1)
            if (profile.isDefault) Tag("Default", c.onAccentSoft, if (active) c.surface else c.accentSoft)
        }
        UniIconButton(
            if (profile.isFavorite) UniIcons.StarFilled else UniIcons.Star,
            if (profile.isFavorite) "Remove ${profile.name} from favorites" else "Add ${profile.name} to favorites",
            { model.toggleFavorite(profile) }, tint = if (profile.isFavorite) c.accent else c.muted,
        )
    }
}

@Composable
private fun Details(profile: VpnProfile, state: ProfilesState, model: ProfilesViewModel) = Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
    UniCard {
        Text(profile.name, style = Uni.type.title)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProtocolTag(profile.protocol)
            if (profile.isDefault) Tag("Default", Uni.colors.onAccentSoft, Uni.colors.accentSoft)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UniButton("Edit", { model.edit(profile) }, kind = ButtonKind.SECONDARY, icon = UniIcons.Edit)
            UniButton("Duplicate", { model.duplicate(profile) }, kind = ButtonKind.SECONDARY, icon = UniIcons.Copy)
            if (!profile.isDefault) UniButton("Set as default", { model.makeDefault(profile) }, kind = ButtonKind.SECONDARY)
            UniButton("Delete", { model.requestDelete(profile) }, kind = ButtonKind.SECONDARY, icon = UniIcons.Delete)
        }
        if (profile.protocol.isLegacyInsecure) Notice(
            NoticeKind.WARNING, "${profile.protocol.displayName} is not secure",
            detail = "Its encryption can be broken. Ask your administrator for another connection type.",
        )
    }
    UniCard {
        Heading("Connection")
        Fact("Server", profile.server?.toString() ?: "Not set")
        profile.username?.let { Fact("Username", it) }
        ProtocolForm.fields(profile.protocol, profile.options).filterNot { it.kind.isSecret }.forEach { field ->
            profile.options[field.key]?.let { Fact(field.label, if (field.key == "ca-certificate") "Saved" else it) }
        }
        Fact("Group", state.groups.firstOrNull { it.id == profile.groupId }?.name ?: "None")
        Fact("Saved credentials", if (profile.secrets.isEmpty()) "None" else "${profile.secrets.size} in ${LocalHost.current.vaultName}")
        Fact("Last connected", profile.lastConnectedAt?.let(::formatTime) ?: "Never")
        Fact("Added", formatTime(profile.createdAt))
    }
    profile.config?.let { config ->
        var open by remember(profile.id) { mutableStateOf(false) }
        UniCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading("Imported settings", Modifier.weight(1f))
                UniButton(if (open) "Hide" else "Show", { open = !open }, kind = ButtonKind.QUIET)
            }
            Muted("Private keys were moved to ${LocalHost.current.vaultName} and aren't shown here.")
            if (open) {
                Rule()
                SelectionContainer { Text(config, style = Uni.type.small.copy(fontFamily = FontFamily.Monospace)) }
            }
        }
    }
}

@Composable
private fun Editor(profile: VpnProfile, editor: ProfileEditor, state: ProfilesState, model: ProfilesViewModel) = UniCard(spacing = 18.dp) {
    Text("Edit profile", style = Uni.type.title)
    editor.failure?.let { Notice(NoticeKind.ERROR, "The changes weren't saved", detail = it) }
    UniTextField(
        "Name", editor.name, { text -> model.change { it.copy(name = text, errors = it.errors - ProfileValidator.NAME_FIELD) } },
        required = true, error = editor.errors[ProfileValidator.NAME_FIELD],
    )
    GroupPicker(state.groups, editor.groupId) { id -> model.change { it.copy(groupId = id) } }
    val fields = ProtocolForm.fields(profile.protocol, editor.values)
    val onChange = { field: FieldSpec, text: String ->
        model.change {
            val errors = it.errors - field.key
            if (field.kind.isSecret) it.copy(secrets = it.secrets + (field.key to text), errors = errors)
            else it.copy(values = it.values + (field.key to text), errors = errors)
        }
    }
    @Composable
    fun section(section: FieldSection) = ProtocolFields(
        fields.filter { it.section == section }, editor.values, editor.secrets, editor.errors, onChange,
        storedSecrets = profile.secrets - editor.forget,
        onForget = { name -> model.change { it.copy(forget = it.forget + name) } },
    )
    section(FieldSection.CONNECTION)
    section(FieldSection.CREDENTIALS)
    NetworkOptionFields(fields.filter { it.section == FieldSection.NETWORK }, editor.values, editor.errors, onChange)
    if (profile.protocol == VpnProtocol.OPENVPN) Muted("To change the server or certificates, import the new .ovpn file as a new profile.")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        UniButton("Save changes", model::saveEditor, enabled = !editor.saving)
        UniButton("Cancel", model::closeEditor, kind = ButtonKind.SECONDARY, enabled = !editor.saving)
    }
}

@Composable
private fun Dialogs(dialog: ProfilesDialog, model: ProfilesViewModel) = when (dialog) {
    is ProfilesDialog.DeleteProfile -> UniDialog("Delete \"${dialog.profile.name}\"?", "Delete profile", { model.delete(dialog.profile) }, { model.open(null) }, danger = true) {
        Text("The profile and its saved credentials will be removed from this computer. This can't be undone.")
    }
    is ProfilesDialog.DeleteGroup -> UniDialog("Delete the group \"${dialog.group.name}\"?", "Delete group", { model.deleteGroup(dialog.group) }, { model.open(null) }, danger = true) {
        Text("Profiles in this group are kept.")
    }
    is ProfilesDialog.NameGroup -> {
        var name by remember { mutableStateOf(dialog.group?.name.orEmpty()) }
        var error by remember { mutableStateOf<String?>(null) }
        UniDialog(
            if (dialog.group == null) "New group" else "Rename group", if (dialog.group == null) "Create group" else "Rename",
            onConfirm = { error = ProfileValidator.validateName(name); if (error == null) model.saveGroup(dialog.group, name) },
            onDismiss = { model.open(null) },
        ) { UniTextField("Group name", name, { name = it; error = null }, required = true, error = error) }
    }
}
