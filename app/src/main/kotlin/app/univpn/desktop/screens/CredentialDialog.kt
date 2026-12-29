package app.univpn.desktop.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.univpn.desktop.LocalHost
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniDialog
import app.univpn.desktop.design.UniSecretField
import app.univpn.desktop.design.UniTextField
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue

/** Asks for what a running connection attempt is waiting for. */
@Composable
fun CredentialDialog(
    profileName: String, prompt: CredentialPrompt, onAnswer: (Map<SecretName, SecretValue>, Boolean) -> Unit, onCancel: () -> Unit,
) {
    val typed = remember(prompt) { mutableStateMapOf<SecretName, String>() }
    var remember by remember(prompt) { mutableStateOf(false) }
    var error by remember(prompt) { mutableStateOf(false) }
    UniDialog(
        prompt.question ?: "Sign in to $profileName", prompt.accept ?: "Continue",
        onConfirm = {
            if (prompt.fields.any { typed[it.name].isNullOrEmpty() }) error = true
            else onAnswer(prompt.fields.associate { it.name to SecretValue.of(typed.getValue(it.name)) }, remember)
        },
        onDismiss = onCancel,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (prompt.rejected) Notice(NoticeKind.ERROR, "The server didn't accept your sign-in details", detail = "Check them and try again.")
            prompt.message?.let { Text(it, style = Uni.type.body) }
            prompt.fields.forEach { field ->
                val problem = if (error && typed[field.name].isNullOrEmpty()) "This is required." else null
                val change = { text: String -> typed[field.name] = text }
                if (field.visible) UniTextField(field.label, typed[field.name].orEmpty(), change, error = problem, required = true)
                else UniSecretField(field.label, "", change, error = problem, required = true)
            }
            if (prompt.fields.any { !it.oneTime }) Row(
                Modifier.toggleable(remember, role = Role.Checkbox) { remember = it }.padding(vertical = 4.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                Checkbox(remember, null)
                Text("Save in ${LocalHost.current.vaultName}", style = Uni.type.small)
            }
        }
    }
}
