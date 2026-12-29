package app.univpn.desktop.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.univpn.desktop.LocalHost
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.model.DiagnosticsState
import app.univpn.desktop.model.DiagnosticsViewModel

private enum class SetupStep { WELCOME, CHECK, PERMISSIONS }

@Composable
fun OnboardingScreen(state: DiagnosticsState, model: DiagnosticsViewModel, onFinish: () -> Unit) {
    var step by remember { mutableStateOf(SetupStep.WELCOME) }
    LaunchedEffect(Unit) { model.run() }
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(40.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 540.dp).fillMaxWidth(), Arrangement.spacedBy(22.dp)) {
            when (step) {
                SetupStep.WELCOME -> {
                    Icon(UniIcons.Logo, null, Modifier.size(72.dp), Uni.colors.accent)
                    Title("Welcome to UniVPN")
                    Text("Keep all your VPN connections in one place. Setup takes less than a minute and doesn't need an administrator password.")
                    UniButton("Get started", { step = SetupStep.CHECK })
                }
                SetupStep.CHECK -> {
                    Title("Checking your computer")
                    val report = state.report
                    state.failure?.let { Notice(NoticeKind.ERROR, "The check could not finish", detail = it) }
                    if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (report != null) UniCard {
                        val p = report.platform
                        Fact("System", listOfNotNull(p.osName, p.osVersion, p.architecture).joinToString(" "))
                        report.checks.forEach { CheckRow(it) }
                    }
                    Muted("You can continue even if something is missing. Diagnostics shows this list again at any time.")
                    Buttons({ step = SetupStep.WELCOME }, "Continue", !state.running) { step = SetupStep.PERMISSIONS }
                }
                SetupStep.PERMISSIONS -> {
                    Title("What UniVPN can access")
                    UniCard {
                        Permission(LocalHost.current.vaultName.replaceFirstChar(Char::uppercase), "To save passwords and keys securely.")
                        Permission("Files you choose", "To import VPN configurations and save backups.")
                        Permission("Network settings", "To set up a VPN when you connect, and undo it when you disconnect. Your other connections stay as they are.")
                    }
                    Text("UniVPN runs without administrator rights. If your system needs your approval for a connection, it asks you at that moment.")
                    Buttons({ step = SetupStep.CHECK }, "Finish setup", true, onFinish)
                }
            }
        }
    }
}

@Composable
private fun Title(text: String) = Text(text, Modifier.semantics { heading() }, style = Uni.type.display)

@Composable
private fun Permission(title: String, detail: String) = Column {
    Text(title, style = Uni.type.bodyStrong)
    Muted(detail)
}

@Composable
private fun Buttons(onBack: () -> Unit, next: String, enabled: Boolean, onNext: () -> Unit) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    UniButton("Back", onBack, kind = ButtonKind.SECONDARY)
    UniButton(next, onNext, enabled = enabled)
}
