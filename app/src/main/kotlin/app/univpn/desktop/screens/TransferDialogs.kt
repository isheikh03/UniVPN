package app.univpn.desktop.screens

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.univpn.application.transfer.IncomingProfile
import app.univpn.desktop.LocalHost
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Rule
import app.univpn.desktop.design.SwitchRow
import app.univpn.desktop.design.Tag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniDialog
import app.univpn.desktop.design.UniSecretField
import app.univpn.desktop.model.TransferState
import app.univpn.desktop.model.TransferViewModel

/** So many are easy to look through without searching. */
private const val MANY = 8

/** [onSave] asks where to save the file. */
@Composable
fun TransferDialogs(state: TransferState, model: TransferViewModel, onSave: () -> Unit) = when (state) {
    is TransferState.Export -> ExportDialog(state, model, onSave)
    is TransferState.Unlock -> UniDialog(
        "Open ${state.file.fileName}", if (state.busy) "Opening" else "Open", model::unlock, model::close, enabled = !state.busy,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Enter the password that was chosen when the profiles were exported.")
            UniSecretField("Password of the file", "", model::typePassword, error = state.error, required = true)
        }
    }
    is TransferState.Import -> ImportDialog(state, model)
}

@Composable
private fun ExportDialog(state: TransferState.Export, model: TransferViewModel, onSave: () -> Unit) = UniDialog(
    "Export profiles", if (state.busy) "Exporting" else "Export ${TransferViewModel.profiles(state.selected.size)}",
    onConfirm = { if (model.checkExport()) onSave() }, onDismiss = model::close, enabled = !state.busy && state.selected.isNotEmpty(),
) {
    Scrolling {
        Text("Choose what goes into the file. On the other computer, open VPN Profiles and select Import.")
        Checklist(
            state.visible.map { Item(it.id, it.name, "${it.protocol.displayName}  ${it.server?.host.orEmpty()}") }, state.selected, state.profiles.size, state.query,
            onSearch = { text -> model.changeExport { it.copy(query = text) } }, onSelect = { ids, on -> model.changeExport { it.copy(selected = if (on) it.selected + ids else it.selected - ids) } },
        )
        SwitchRow(
            "Include saved passwords and keys", state.withSecrets, { on -> model.changeExport { it.copy(withSecrets = on, errors = emptyMap()) } },
            if (state.withSecrets) "The file is encrypted. Only your password opens it." else "They stay on this computer. The file isn't encrypted, so anyone who has it can read servers and usernames.",
        )
        if (state.withSecrets) {
            UniSecretField(
                "Password for the file", state.password, { text -> model.changeExport { it.copy(password = text, errors = it.errors - TransferViewModel.PASSWORD) } },
                hint = "For example three or four words. If you forget it, nobody can open the file.", error = state.errors[TransferViewModel.PASSWORD], required = true,
            )
            UniSecretField(
                "Repeat the password", state.repeated, { text -> model.changeExport { it.copy(repeated = text, errors = it.errors - TransferViewModel.REPEATED) } },
                error = state.errors[TransferViewModel.REPEATED], required = true,
            )
        } else if (state.needingTheirFile.isNotEmpty()) Notice(
            NoticeKind.WARNING, "Some profiles won't connect without their keys",
            detail = "On the other computer, these need their .ovpn file again: " + state.needingTheirFile.joinToString(limit = 5) { it.name },
        )
        state.failure?.let { Notice(NoticeKind.ERROR, "The profiles weren't exported", detail = it) }
    }
}

@Composable
private fun ImportDialog(state: TransferState.Import, model: TransferViewModel) = UniDialog(
    "Import profiles", if (state.busy) "Importing" else "Import ${TransferViewModel.profiles(state.selected.size)}",
    onConfirm = { model.import() }, onDismiss = model::close, enabled = !state.busy && state.selected.isNotEmpty(),
    alternative = if (state.vaultFailed && !state.busy) "Import without passwords" to { model.import(withSecrets = false) } else null,
) {
    Scrolling {
        Text("Choose the profiles to add. Your own profiles stay as they are.")
        Checklist(
            state.visible.map { i -> state.profiles[i].let { Item(i, it.name, it.note(), it.canImport, tag = if (it.alreadyHere) "Already here" else null) } },
            state.selected, state.profiles.count { it.canImport }, state.query,
            onSearch = { text -> model.changeImport { it.copy(query = text) } }, onSelect = { places, on -> model.changeImport { it.copy(selected = if (on) it.selected + places else it.selected - places) } },
        )
        val chosen = state.selected.map(state.profiles::get)
        if (chosen.any { it.hasSecrets }) Muted("Passwords and keys will be stored in ${LocalHost.current.vaultName}.")
        val lost = chosen.filter { it.needsItsFile }
        if (lost.isNotEmpty()) Notice(
            NoticeKind.WARNING, "Some profiles came without their keys", detail = "They can't connect until you import their .ovpn file: " + lost.joinToString(limit = 5) { it.name },
        )
        state.failure?.let { Notice(NoticeKind.ERROR, "Nothing was imported", detail = it) }
    }
}

private fun IncomingProfile.note(): String = listOfNotNull(
    listOfNotNull(protocol?.displayName, server?.host).joinToString("  ").ifEmpty { null },
    problem?.let { "Can't be imported. $it" } ?: "This name is taken, so it gets a number.".takeIf { nameTaken && !alreadyHere },
).joinToString("\n")

private class Item<T>(val id: T, val title: String, val detail: String, val enabled: Boolean = true, val tag: String? = null)

/** "Select all" means all that the search shows, and leaves the others as they are. */
@Composable
private fun <T> Checklist(items: List<Item<T>>, selected: Set<T>, total: Int, query: String, onSearch: (String) -> Unit, onSelect: (Set<T>, Boolean) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (total > MANY || query.isNotEmpty()) ProfileSearch(query, onSearch)
    val shape = RoundedCornerShape(10.dp)
    val ids = items.filter { it.enabled }.map { it.id }.toSet()
    Column(Modifier.clip(shape).border(1.dp, Uni.colors.line, shape)) {
        val all = when {
            ids.isNotEmpty() && selected.containsAll(ids) -> ToggleableState.On
            ids.none { it in selected } -> ToggleableState.Off
            else -> ToggleableState.Indeterminate
        }
        Row(
            Modifier.fillMaxWidth().background(Uni.colors.background)
                .triStateToggleable(all, enabled = ids.isNotEmpty(), role = Role.Checkbox) { onSelect(ids, all != ToggleableState.On) }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            TriStateCheckbox(all, null, enabled = ids.isNotEmpty())
            Text("Select all", Modifier.weight(1f), style = Uni.type.bodyStrong)
            Muted("${selected.size} of $total selected")
        }
        Rule()
        if (items.isEmpty()) Muted("Nothing matches your search.", Modifier.padding(14.dp))
        Box {
            val list = rememberLazyListState()
            LazyColumn(Modifier.heightIn(max = 232.dp), list) { items(items) { ItemRow(it, it.id in selected) { on -> onSelect(setOf(it.id), on) } } }
            Box(Modifier.matchParentSize(), Alignment.CenterEnd) { VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.fillMaxHeight().padding(3.dp)) }
        }
    }
}

@Composable
private fun ItemRow(item: Item<*>, checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(checked, enabled = item.enabled, role = Role.Checkbox, onValueChange = onChange).padding(horizontal = 14.dp, vertical = 7.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Checkbox(checked, null, enabled = item.enabled)
    Column(Modifier.weight(1f)) {
        Text(item.title, style = Uni.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (item.enabled) Uni.colors.text else Uni.colors.muted)
        Muted(item.detail)
    }
    item.tag?.let { Tag(it) }
}

/** For small windows, where a dialog is higher than the space it gets. */
@Composable
private fun Scrolling(content: @Composable () -> Unit) = Box {
    val scroll = rememberScrollState()
    Column(Modifier.verticalScroll(scroll), Arrangement.spacedBy(16.dp)) { content() }
    // In the empty border of the dialog, beside the content.
    Box(Modifier.matchParentSize().offset(x = 15.dp), Alignment.CenterEnd) { VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.fillMaxHeight()) }
}
