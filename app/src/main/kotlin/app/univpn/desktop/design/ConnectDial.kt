package app.univpn.desktop.design

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.univpn.domain.ConnectionPhase

/**
 * The main control, built from the logo: an open "U" while disconnected that closes into a full ring
 * once the tunnel is up. The open part turns while work is in progress. Its color says what a click does, not how
 * things are: blue connects and red disconnects. The status is written below it.
 */
@Composable
fun ConnectDial(phase: ConnectionPhase, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Uni.colors
    val busy = phase !in setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.CONNECTED, ConnectionPhase.FAILED)
    val label = when {
        phase == ConnectionPhase.CONNECTED -> "Disconnect"
        phase == ConnectionPhase.DISCONNECTING -> "Disconnecting"
        busy -> "Cancel"
        phase == ConnectionPhase.FAILED -> "Try again"
        else -> "Connect"
    }
    val ends = phase == ConnectionPhase.CONNECTED || phase == ConnectionPhase.DISCONNECTING
    val ring = when {
        ends -> c.bad
        busy || enabled -> c.accent
        else -> lerp(c.background, c.muted, 0.5f) // Opaque, so overlapping strokes stay even.
    }
    val gap = 80f * (1 - animatedFraction(if (phase == ConnectionPhase.CONNECTED) 1f else 0f))
    val turn = if (busy && !Uni.reduceMotion) {
        val angle by rememberInfiniteTransition().animateFloat(0f, 360f, infiniteRepeatable(tween(1600, easing = LinearEasing)))
        angle
    } else 0f

    Box(
        modifier.size(196.dp).clip(CircleShape)
            .clickable(enabled && phase != ConnectionPhase.DISCONNECTING, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { stateDescription = phase.label },
        Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val width = 11.dp.toPx()
            val inset = width / 2 + 6.dp.toPx()
            val box = Size(size.width - 2 * inset, size.height - 2 * inset)
            drawCircle(c.surface, size.minDimension / 2 - inset)
            if (busy) drawArc(c.line, 0f, 360f, false, Offset(inset, inset), box, style = Stroke(1.dp.toPx()))
            drawArc(ring, -90f + gap / 2 + turn, 360f - gap, false, Offset(inset, inset), box, style = Stroke(width, cap = StrokeCap.Round))
            if (gap > 40f && !busy) {
                drawLine(ring, Offset(size.width / 2, inset - 2.dp.toPx()), Offset(size.width / 2, inset + 24.dp.toPx()), width, StrokeCap.Round)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(label, style = Uni.type.title, color = if (ends) c.bad else if (enabled) c.text else c.muted)
        }
    }
}
