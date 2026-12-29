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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.univpn.application.Readiness
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.EmptyState
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Page
import app.univpn.desktop.design.Rule
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniIconButton
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.design.UniTextField
import app.univpn.desktop.model.Guide
import app.univpn.desktop.model.GuideGroup
import app.univpn.desktop.model.GuideState
import app.univpn.desktop.model.GuideViewModel
import app.univpn.desktop.model.GuideWay
import app.univpn.desktop.model.Guides
import app.univpn.domain.VpnProtocol

@Composable
fun GuideScreen(state: GuideState, model: GuideViewModel, onSetUp: (GuideWay) -> Unit, onCopy: (String) -> Unit) {
    val guide = state.guide
    // A package may have been installed while another page was open.
    LaunchedEffect(Unit) { model.check() }
    // Every guide starts at its top.
    key(guide?.id) {
        if (guide == null) GuideList(state, model)
        else Page(
            guide.title, guide.summary,
            actions = { UniButton("All guides", { model.open(null) }, kind = ButtonKind.SECONDARY) },
        ) {
            SetUp(guide, state.readiness, model::check, onSetUp, onCopy)
            Help(guide)
        }
    }
}

@Composable
private fun GuideList(state: GuideState, model: GuideViewModel) = Page("User Guideline", "How to set up any VPN in UniVPN, step by step.") {
    UniTextField("Search the guides", state.query, model::search, required = true, hint = "For example Sophos, FortiClient or shared key.")
    val found = state.found
    if (found.isEmpty()) EmptyState(
        UniIcons.Search, "No guide for \"${state.query.trim().take(40)}\"",
        "Search for the VPN type instead, such as OpenVPN or IKEv2. The administrator of your VPN can tell you which one it is.",
    ) { UniButton("Show all guides", { model.search("") }, kind = ButtonKind.SECONDARY) }
    val searching = state.query.isNotBlank()
    if (!searching) {
        UniCard { Heading("How it works"); Steps(Guides.BASICS) }
        Given(model::open)
    }
    GuideGroup.entries.forEach { group -> GuideSection(group, found.filter { it.group == group }, model::open) }
}

@Composable
private fun Given(onOpen: (String) -> Unit) = Section("What were you given?") {
    Guides.START.forEachIndexed { i, (given, id) ->
        val guide = Guides.find(id) ?: return@forEachIndexed
        if (i > 0) Rule()
        Entry(given, guide.title) { onOpen(id) }
    }
}

@Composable
private fun GuideSection(group: GuideGroup, guides: List<Guide>, onOpen: (String) -> Unit) {
    if (guides.isNotEmpty()) Section(group.title) {
        guides.forEachIndexed { i, guide ->
            if (i > 0) Rule()
            Entry(guide.title, guide.summary) { onOpen(guide.id) }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading(title)
        Column(Modifier.clip(shape).background(Uni.colors.surface).border(1.dp, Uni.colors.line, shape)) { content() }
    }
}

@Composable
private fun Entry(title: String, detail: String, onOpen: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 18.dp, vertical = 12.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, style = Uni.type.bodyStrong)
        Muted(detail)
    }
    Icon(UniIcons.ChevronRight, null, Modifier.size(18.dp), Uni.colors.muted)
}

@Composable
private fun SetUp(guide: Guide, readiness: Map<VpnProtocol, Readiness>, onCheck: () -> Unit, onSetUp: (GuideWay) -> Unit, onCopy: (String) -> Unit) {
    if (guide.needs.isNotEmpty()) UniCard {
        Heading("What you need")
        guide.needs.forEach { Point(it) }
    }
    if (guide.steps.isNotEmpty()) UniCard(spacing = 16.dp) {
        Heading("Step by step")
        Steps(guide.steps)
    }
    guide.ways.forEach { way ->
        UniCard(spacing = 16.dp) {
            Heading(way.title ?: "Set it up")
            (readiness[way.protocol] as? Readiness.Blocked)?.let { NotReady(it, onCheck, onCopy) }
            Steps(way.steps)
            if (way.example.isNotEmpty()) Example("Example") { way.example.forEach { (label, value) -> Fact(label, value) } }
            way.sample?.let { sample ->
                Example("What such a file looks like") { SelectionContainer { Text(sample, style = Uni.type.small.copy(fontFamily = FontFamily.Monospace)) } }
            }
            UniButton(
                if (way.fromFile) "Import a file" else "Set up ${way.protocol.displayName}", { onSetUp(way) },
                icon = if (way.fromFile) UniIcons.File else UniIcons.Add,
            )
        }
    }
}

@Composable
private fun Help(guide: Guide) {
    if (guide.problems.isNotEmpty()) UniCard {
        if (guide.ways.isNotEmpty() || guide.steps.isNotEmpty()) Heading("If something doesn't work")
        guide.problems.forEachIndexed { i, (problem, answer) ->
            if (i > 0) Rule()
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(problem, style = Uni.type.bodyStrong)
                Text(answer, style = Uni.type.small)
            }
        }
    }
    if (guide.limits.isNotEmpty()) Notice(NoticeKind.INFO, "Good to know", detail = guide.limits.joinToString("\n"))
}

@Composable
private fun Example(title: String, content: @Composable () -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Uni.colors.background).padding(14.dp), Arrangement.spacedBy(8.dp),
) {
    Text(title, style = Uni.type.smallStrong)
    content()
}

@Composable
private fun Steps(steps: List<String>) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    steps.forEachIndexed { i, step ->
        Row(Modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(24.dp).clip(CircleShape).background(Uni.colors.accentSoft), Alignment.Center) {
                Text("${i + 1}", style = Uni.type.smallStrong, color = Uni.colors.onAccentSoft)
            }
            Text(step, Modifier.weight(1f))
        }
    }
}

@Composable
private fun Point(text: String) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    Icon(UniIcons.Check, null, Modifier.padding(top = 2.dp).size(16.dp), Uni.colors.muted)
    Text(text, Modifier.weight(1f))
}
