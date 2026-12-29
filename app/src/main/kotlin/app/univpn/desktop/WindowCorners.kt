package app.univpn.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import java.awt.Frame
import java.awt.GraphicsDevice.WindowTranslucency
import java.awt.GraphicsEnvironment
import java.awt.event.WindowStateListener

/**
 * GNOME draws the title bar of programs like this one, with round corners, and leaves the lower corners to the program.
 * Here they get the same shape. Other desktops have their own window shapes, so nothing changes there.
 */
object WindowCorners {
    /** The radius of the title bar in GNOME, as measured on the screen. */
    private val RADIUS = 14.dp
    private val CLEAR = java.awt.Color(0, 0, 0, 0)

    /** As dark as GNOME's shadow is next to the corners, for the window in front and for one behind it. */
    private const val SHADOW = 0.15f
    private const val SHADOW_BEHIND = 0.06f

    val supported: Boolean by lazy { wanted(System.getenv("XDG_CURRENT_DESKTOP")) && translucent() }

    fun wanted(desktop: String?): Boolean = desktop.orEmpty().split(':').any { it.equals("GNOME", ignoreCase = true) }

    /** GNOME makes windows square when they touch the edges of the screen, also when only their height is maximized. */
    fun rounded(state: Int): Boolean = state and Frame.MAXIMIZED_BOTH == 0

    private fun translucent() = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        .run { isWindowTranslucencySupported(WindowTranslucency.PERPIXEL_TRANSLUCENT) }

    /**
     * Lets the content have transparent parts. Java offers that only to windows without a title bar, but what counts is
     * the kind of surface that it chooses then, and that stays when the title bar comes back before the window is shown.
     */
    fun prepare(window: ComposeWindow) {
        if (!supported) return
        window.isUndecorated = true
        window.isTransparent = true
        window.contentPane.background = CLEAR
        window.background = null
        window.isUndecorated = false
    }

    @Composable
    fun FrameWindowScope.Shaped(content: @Composable () -> Unit) {
        var round by remember { mutableStateOf(supported && rounded(window.extendedState)) }
        DisposableEffect(window) {
            val listener = WindowStateListener { round = supported && rounded(it.newState) }
            window.addWindowStateListener(listener)
            onDispose { window.removeWindowStateListener(listener) }
        }
        Corners(round, LocalWindowInfo.current.isWindowFocused, content)
    }

    /** The content stays the same composition in both shapes, so nothing typed is lost when the window is maximized. */
    @Composable
    fun Corners(round: Boolean, focused: Boolean, content: @Composable () -> Unit) {
        val radius = if (round) RADIUS else 0.dp
        // GNOME draws the shadow of a square window. Without this, the corners would stand out as brighter spots in it.
        val shadow = if (focused) SHADOW else SHADOW_BEHIND
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = shadow))) {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(bottomStart = radius, bottomEnd = radius)), propagateMinConstraints = true) { content() }
        }
    }
}
