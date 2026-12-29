package app.univpn.desktop.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.flow.drop

enum class ButtonKind { PRIMARY, SECONDARY, QUIET, DANGER }

@Composable
fun UniButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.PRIMARY,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val c = Uni.colors
    val (fill, ink) = when (kind) {
        ButtonKind.PRIMARY -> c.accent to c.onAccent
        ButtonKind.SECONDARY -> c.surface to c.text
        ButtonKind.QUIET -> Color.Transparent to c.accent
        ButtonKind.DANGER -> c.bad to c.onBad
    }
    Button(
        onClick, modifier.heightIn(min = 38.dp), enabled,
        shape = RoundedCornerShape(9.dp),
        colors = ButtonDefaults.buttonColors(fill, ink, if (kind == ButtonKind.QUIET) Color.Transparent else c.sidebar, c.muted),
        border = if (kind == ButtonKind.SECONDARY) BorderStroke(1.dp, c.line) else null,
        contentPadding = PaddingValues(horizontal = if (kind == ButtonKind.QUIET) 10.dp else 16.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.padding(end = 8.dp).size(18.dp))
        }
        Text(text, style = Uni.type.bodyStrong, maxLines = 1)
    }
}

@Composable
fun UniIconButton(icon: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = Uni.colors.muted, enabled: Boolean = true) {
    IconButton(onClick, modifier.size(36.dp), enabled) { Icon(icon, description, Modifier.size(20.dp), tint) }
}

/** Label above the field, then help or error below it. The error replaces the help so the layout stays calm. */
@Composable
fun UniTextField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    error: String? = null,
    required: Boolean = false,
    lines: Int = 1,
) = FieldFrame(label, required, hint, error, modifier) { semantics ->
    OutlinedTextField(
        value, onChange, semantics,
        textStyle = Uni.type.body,
        isError = error != null,
        singleLine = lines == 1,
        minLines = lines,
        maxLines = if (lines == 1) 1 else lines + 3,
        shape = RoundedCornerShape(9.dp),
        colors = fieldColors(),
    )
}

/**
 * A single-line field whose text is hidden and cannot be copied. It owns its text: [initial] is read once,
 * and callers clear it by removing the field from the screen.
 */
@Composable
fun UniSecretField(
    label: String,
    initial: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    error: String? = null,
    required: Boolean = false,
) = FieldFrame(label, required, hint, error, modifier) { semantics ->
    val state = rememberSecretText(initial)
    val report by rememberUpdatedState(onChange)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.drop(1).collect { report(it) } }
    var revealed by remember { mutableStateOf(false) }
    OutlinedSecureTextField(
        state, semantics,
        textStyle = Uni.type.body,
        isError = error != null,
        shape = RoundedCornerShape(9.dp),
        textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        trailingIcon = {
            UniIconButton(if (revealed) UniIcons.Hide else UniIcons.Show, if (revealed) "Hide $label" else "Show $label", { revealed = !revealed })
        },
        colors = fieldColors(),
    )
}

/** Plain `remember` on purpose: the saveable variant could write the secret into saved UI state. */
@Composable
private fun rememberSecretText(initial: String): TextFieldState = remember { TextFieldState(initial) }

@Composable
private fun FieldFrame(label: String, required: Boolean, hint: String?, error: String?, modifier: Modifier, field: @Composable (Modifier) -> Unit) {
    Column(modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Text(if (required) label else "$label (optional)", style = Uni.type.smallStrong)
        field(
            Modifier.fillMaxWidth().semantics {
                contentDescription = label
                if (error != null) error(error)
            },
        )
        (error ?: hint)?.let { Text(it, style = Uni.type.small, color = if (error != null) Uni.colors.bad else Uni.colors.muted) }
    }
}

@Composable
fun fieldColors() = OutlinedTextFieldDefaults.colors(
    unfocusedBorderColor = Uni.colors.muted.copy(alpha = 0.7f), focusedBorderColor = Uni.colors.accent,
    unfocusedContainerColor = Uni.colors.surface, focusedContainerColor = Uni.colors.surface, errorContainerColor = Uni.colors.surface,
)

@Composable
fun UniCard(modifier: Modifier = Modifier, padding: Dp = 20.dp, spacing: Dp = 12.dp, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier.fillMaxWidth().clip(shape).background(Uni.colors.surface).border(1.dp, Uni.colors.line, shape).padding(padding),
        Arrangement.spacedBy(spacing), content = content,
    )
}

@Composable
fun Heading(text: String, modifier: Modifier = Modifier) = Text(text, modifier.semantics { heading() }, style = Uni.type.heading)

@Composable
fun Muted(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    Text(text, modifier, style = Uni.type.small, color = Uni.colors.muted, maxLines = maxLines, overflow = TextOverflow.Ellipsis)

@Composable
fun Rule() = HorizontalDivider(color = Uni.colors.line)

enum class NoticeKind { INFO, OK, WARNING, ERROR }

@Composable
fun Notice(kind: NoticeKind, title: String, modifier: Modifier = Modifier, detail: String? = null, action: (@Composable () -> Unit)? = null) {
    val c = Uni.colors
    val (ink, fill) = when (kind) {
        NoticeKind.INFO -> c.onAccentSoft to c.accentSoft
        NoticeKind.OK -> c.ok to c.okSoft
        NoticeKind.WARNING -> c.warn to c.warnSoft
        NoticeKind.ERROR -> c.bad to c.badSoft
    }
    val icon = when (kind) {
        NoticeKind.INFO -> UniIcons.About
        NoticeKind.OK -> UniIcons.Check
        else -> UniIcons.Warning
    }
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(fill).padding(14.dp)
            .semantics { if (kind == NoticeKind.ERROR) liveRegion = LiveRegionMode.Assertive },
        Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), ink)
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(title, style = Uni.type.bodyStrong, color = ink)
            detail?.let { Text(it, style = Uni.type.small) }
            action?.invoke()
        }
    }
}

@Composable
fun Tag(text: String, ink: Color = Uni.colors.muted, fill: Color = Uni.colors.sidebar) = Text(
    text, Modifier.clip(RoundedCornerShape(6.dp)).background(fill).padding(horizontal = 8.dp, vertical = 2.dp),
    style = Uni.type.small, color = ink, maxLines = 1,
)

@Composable
fun ProtocolTag(protocol: VpnProtocol) =
    if (protocol.isLegacyInsecure) Tag("${protocol.displayName}, insecure", Uni.colors.bad, Uni.colors.badSoft) else Tag(protocol.displayName)

@Composable
fun Dot(color: Color, modifier: Modifier = Modifier) = Box(modifier.size(8.dp).clip(CircleShape).background(color))

@Composable
fun EmptyState(icon: ImageVector, title: String, detail: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 24.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(32.dp), Uni.colors.muted)
        Heading(title)
        Muted(detail, Modifier.widthIn(max = 380.dp))
        action?.let { Box(Modifier.padding(top = 8.dp)) { it() } }
    }
}

@Composable
fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val c = Uni.colors
    Row(modifier.clip(RoundedCornerShape(9.dp)).background(c.sidebar).padding(3.dp).selectableGroup(), Arrangement.spacedBy(2.dp)) {
        options.forEach { option ->
            val active = option == selected
            Text(
                label(option),
                Modifier.clip(RoundedCornerShape(7.dp)).background(if (active) c.surface else Color.Transparent)
                    .border(1.dp, if (active) c.line else Color.Transparent, RoundedCornerShape(7.dp))
                    .selectable(active, role = Role.RadioButton) { onSelect(option) }.padding(horizontal = 14.dp, vertical = 6.dp),
                style = Uni.type.smallStrong, color = if (active) c.text else c.muted, maxLines = 1,
            )
        }
    }
}

@Composable
fun SettingRow(title: String, detail: String? = null, enabled: Boolean = true, control: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f).alpha(if (enabled) 1f else 0.75f), Arrangement.spacedBy(2.dp)) {
            Text(title, style = Uni.type.bodyStrong)
            detail?.let { Muted(it) }
        }
        control()
    }
}

@Composable
fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, detail: String? = null, enabled: Boolean = true) =
    SettingRow(title, detail, enabled) { Switch(checked, onChange, Modifier.semantics { contentDescription = title }, enabled = enabled) }

@Composable
fun UniDialog(
    title: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = false,
    /** A second way to go on, as label and action. */
    alternative: Pair<String, () -> Unit>? = null,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) = AlertDialog(
    onDismiss,
    confirmButton = { UniButton(confirm, onConfirm, kind = if (danger) ButtonKind.DANGER else ButtonKind.PRIMARY, enabled = enabled) },
    dismissButton = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UniButton("Cancel", onDismiss, kind = ButtonKind.SECONDARY)
            alternative?.let { (label, action) -> UniButton(label, action, kind = ButtonKind.SECONDARY) }
        }
    },
    title = { Text(title, style = Uni.type.title) },
    text = content,
    containerColor = Uni.colors.surface,
)

/** Standard page: title row, then a scrolling column. In a wider window it stands in the middle. */
@Composable
fun Page(title: String, subtitle: String? = null, actions: @Composable RowScope.() -> Unit = {}, maxWidth: Dp = PageWidth.STANDARD, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 36.dp, vertical = 30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = maxWidth).fillMaxWidth(), Arrangement.spacedBy(20.dp)) {
                PageTitle(title, subtitle, actions)
                content()
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(3.dp))
    }
}

@Composable
fun PageTitle(title: String, subtitle: String? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(title, Modifier.semantics { heading() }, style = Uni.type.title)
            subtitle?.let { Muted(it) }
        }
        actions()
    }
}

/** A tween that collapses to an instant change when the user asked for less motion. */
@Composable
fun animatedFraction(target: Float, millis: Int = 450): Float {
    val value by animateFloatAsState(target, if (Uni.reduceMotion) snap() else tween(millis))
    return value
}
