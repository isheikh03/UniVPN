package app.univpn.desktop.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.univpn.application.Readiness
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniIconButton
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.model.Guides

/** Why a VPN can't connect yet, with the command that changes it. UniVPN doesn't install system packages itself. */
@Composable
internal fun NotReady(reason: Readiness.Blocked, onCheck: () -> Unit, onCopy: (String) -> Unit) =
    Notice(NoticeKind.WARNING, reason.title, detail = reason.detail) {
        reason.install?.let(Guides::install)?.let { commands ->
            Text("Run this in a terminal, then select Check again.", style = Uni.type.small)
            Command("Ubuntu, Debian", commands.debian, onCopy)
            commands.fedora?.let { Command("Fedora", it, onCopy) }
        }
        UniButton("Check again", onCheck, kind = ButtonKind.QUIET)
    }

@Composable
private fun Command(system: String, command: String, onCopy: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(system, style = Uni.type.smallStrong)
            SelectionContainer { Text(command, style = Uni.type.small.copy(fontFamily = FontFamily.Monospace)) }
        }
        UniIconButton(UniIcons.Copy, "Copy the command for $system", { onCopy(command) })
    }
}
