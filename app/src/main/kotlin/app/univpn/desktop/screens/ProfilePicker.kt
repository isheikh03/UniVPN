package app.univpn.desktop.screens

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Segmented
import app.univpn.desktop.design.Tag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniIconButton
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.design.fieldColors
import app.univpn.desktop.model.DashboardState
import app.univpn.desktop.model.ProfileFilter
import app.univpn.desktop.model.matches
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.VpnProfile

/** From this many profiles on, looking through the list takes longer than typing. */
private const val SEARCH_FROM = 6

/**
 * Every profile, in an order that never changes by using it. A row selects its profile for the big button; the button in
 * the row connects right away, and while a VPN is running it switches to this one.
 */
@Composable
fun ProfilePicker(state: DashboardState, maxHeight: Dp, onSelect: (ProfileId) -> Unit, onSwitch: (ProfileId) -> Unit, onAdd: () -> Unit) = UniCard {
    var query by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<ProfileFilter>(ProfileFilter.All) }
    val long = state.profiles.size >= SEARCH_FROM
    val filterable = long && (state.groups.isNotEmpty() || state.profiles.any { it.isFavorite })
    // A group may have been deleted, or the last favorite removed.
    val filter = chosen.takeIf { f -> filterable && (f !is ProfileFilter.Group || state.groups.any { it.id == f.id }) } ?: ProfileFilter.All
    val shown = state.profiles.filter { filter.accepts(it) && (!long || it.matches(query)) }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading("Your VPNs")
        Muted(if (shown.size == state.profiles.size) "${shown.size}" else "${shown.size} of ${state.profiles.size}", Modifier.weight(1f))
        UniButton("Add VPN", onAdd, kind = ButtonKind.QUIET, icon = UniIcons.Add)
    }
    if (long) ProfileSearch(query) { query = it }
    if (filterable) ProfileFilters(state.groups, filter) { chosen = it }
    if (shown.isEmpty()) Column(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(6.dp)) {
        Muted("No VPN matches your search or filter.")
        UniButton("Show all VPNs", { query = ""; chosen = ProfileFilter.All }, kind = ButtonKind.SECONDARY)
    } else Box {
        val current = shown.indexOfFirst { it.id == state.selected?.id }
        val start = (current - 2).coerceAtLeast(0)
        // Opens with the selected profile in view, and starts over with each search.
        val list = remember(filter, query) { LazyListState(start) }
        // It can also change elsewhere, for example in the tray menu.
        LaunchedEffect(state.selected?.id) {
            if (current >= 0 && list.layoutInfo.visibleItemsInfo.let { it.isNotEmpty() && it.none { row -> row.index == current } }) list.scrollToItem(start)
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(end = 10.dp), list, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(shown, { it.id.value }) { PickerRow(it, state, onSelect, onSwitch) }
        }
        // As tall as the list turns out to be, without taking part in deciding that.
        Box(Modifier.matchParentSize()) { VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight()) }
    }
    if ((state.connection as? ConnectionState.Connected)?.tunnel?.killSwitch == true) {
        Muted("While you switch, your normal connection is used for a moment, even with the kill switch on.")
    }
}

@Composable
private fun PickerRow(profile: VpnProfile, state: DashboardState, onSelect: (ProfileId) -> Unit, onSwitch: (ProfileId) -> Unit) {
    val c = Uni.colors
    val active = state.connection.isActive
    val current = profile.id == state.selected?.id
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (current) c.accentSoft else Color.Transparent)
            // While a VPN is running, only the button acts, so a stray click never ends a connection.
            .selectable(current, enabled = !active, role = Role.RadioButton) { onSelect(profile.id) }
            .heightIn(min = 52.dp).padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(profile.name, Modifier.weight(1f, fill = false), style = Uni.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (profile.isFavorite) Icon(UniIcons.StarFilled, "Favorite", Modifier.size(14.dp), c.accent)
            }
            Muted(listOfNotNull(profile.protocol.displayName + if (profile.protocol.isLegacyInsecure) ", insecure" else "", profile.server?.host).joinToString("  "), maxLines = 1)
        }
        if (current) Box(Modifier.padding(end = 8.dp)) {
            when {
                !active -> Tag("Selected", c.onAccentSoft, c.surface)
                state.connection.phase == ConnectionPhase.CONNECTED -> Tag("Connected", c.ok, c.surface)
                else -> Tag(state.connection.phase.label, c.onAccentSoft, c.surface)
            }
        } else {
            val label = if (active) "Switch" else "Connect"
            UniButton(
                label, { onSwitch(profile.id) }, Modifier.semantics { contentDescription = if (active) "Switch to ${profile.name}" else "Connect ${profile.name}" },
                kind = ButtonKind.QUIET,
            )
        }
    }
}

@Composable
fun ProfileSearch(query: String, onChange: (String) -> Unit) = OutlinedTextField(
    query, onChange, Modifier.fillMaxWidth().semantics { contentDescription = "Search profiles" },
    textStyle = Uni.type.body, singleLine = true, shape = RoundedCornerShape(9.dp),
    placeholder = { Text("Search by name, server or type", color = Uni.colors.muted) },
    colors = fieldColors(),
    leadingIcon = { Icon(UniIcons.Search, null, Modifier.size(18.dp), Uni.colors.muted) },
    trailingIcon = if (query.isEmpty()) null else { { UniIconButton(UniIcons.Close, "Clear search", { onChange("") }) } },
)

@Composable
fun ProfileFilters(groups: List<ProfileGroup>, selected: ProfileFilter, onSelect: (ProfileFilter) -> Unit) {
    val filters = listOf(ProfileFilter.All, ProfileFilter.Favorites) + groups.map { ProfileFilter.Group(it.id) }
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        Segmented(filters, selected, { f ->
            when (f) {
                ProfileFilter.All -> "All"
                ProfileFilter.Favorites -> "Favorites"
                is ProfileFilter.Group -> groups.firstOrNull { it.id == f.id }?.name.orEmpty()
            }
        }, onSelect)
    }
}
