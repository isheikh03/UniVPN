package app.univpn.desktop.design

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Semantic colours. Screens use these names and never literal colour values. */
@Immutable
data class UniColors(
    val background: Color, val surface: Color, val sidebar: Color, val line: Color,
    val text: Color, val muted: Color,
    val accent: Color, val onAccent: Color, val accentSoft: Color, val onAccentSoft: Color,
    val ok: Color, val okSoft: Color, val warn: Color, val warnSoft: Color, val bad: Color, val badSoft: Color,
    val onBad: Color,
) {
    companion object {
        val Light = UniColors(
            background = Color(0xFFF7F8FA), surface = Color(0xFFFFFFFF), sidebar = Color(0xFFEEF0F4), line = Color(0xFFDADEE7),
            text = Color(0xFF151923), muted = Color(0xFF596174),
            accent = Color(0xFF2B4BD8), onAccent = Color(0xFFFFFFFF), accentSoft = Color(0xFFE4E9FC), onAccentSoft = Color(0xFF1F38A6),
            ok = Color(0xFF0E7550), okSoft = Color(0xFFDFF3EA), warn = Color(0xFF875300), warnSoft = Color(0xFFFBEFD9),
            bad = Color(0xFFB92C25), badSoft = Color(0xFFFCE8E6), onBad = Color(0xFFFFFFFF),
        )
        val Dark = UniColors(
            background = Color(0xFF11141B), surface = Color(0xFF181C25), sidebar = Color(0xFF0C0E14), line = Color(0xFF2A303D),
            text = Color(0xFFECEFF6), muted = Color(0xFF9CA5B8),
            accent = Color(0xFF92A6FF), onAccent = Color(0xFF0D1433), accentSoft = Color(0xFF222B4D), onAccentSoft = Color(0xFFC3CEFF),
            ok = Color(0xFF55CC9B), okSoft = Color(0xFF14312A), warn = Color(0xFFE8B75E), warnSoft = Color(0xFF352A15),
            bad = Color(0xFFFF8E85), badSoft = Color(0xFF3B1E1E), onBad = Color(0xFF33100D),
        )
    }
}

@Immutable
data class UniType(
    val display: TextStyle, val title: TextStyle, val heading: TextStyle, val body: TextStyle,
    val bodyStrong: TextStyle, val small: TextStyle, val smallStrong: TextStyle,
) {
    companion object {
        private val Inter = FontFamily(
            Font("fonts/Inter-Regular.ttf", FontWeight.Normal),
            Font("fonts/Inter-Medium.ttf", FontWeight.Medium),
            Font("fonts/Inter-SemiBold.ttf", FontWeight.SemiBold),
        )
        private val InterDisplay = FontFamily(Font("fonts/InterDisplay-SemiBold.ttf", FontWeight.SemiBold))

        // "tnum" keeps digits the same width, so speeds and timers do not jitter.
        private fun text(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
            TextStyle(fontFamily = Inter, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, fontFeatureSettings = "tnum")

        private fun display(size: Int, line: Int) =
            TextStyle(fontFamily = InterDisplay, fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp)

        val Default = UniType(
            display = display(30, 38), title = display(22, 30), heading = text(15, 22, FontWeight.SemiBold),
            body = text(14, 21), bodyStrong = text(14, 21, FontWeight.Medium),
            small = text(13, 19), smallStrong = text(13, 19, FontWeight.Medium),
        )
    }
}

val LocalColors = staticCompositionLocalOf { UniColors.Light }
val LocalType = staticCompositionLocalOf { UniType.Default }
val LocalReduceMotion = staticCompositionLocalOf { false }

object Uni {
    val colors: UniColors @Composable get() = LocalColors.current
    val type: UniType @Composable get() = LocalType.current
    val reduceMotion: Boolean @Composable get() = LocalReduceMotion.current
}

@Composable
fun UniTheme(dark: Boolean, reduceMotion: Boolean = false, content: @Composable () -> Unit) {
    val c = if (dark) UniColors.Dark else UniColors.Light
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val type = UniType.Default
    MaterialTheme(
        colorScheme = base.copy(
            primary = c.accent, onPrimary = c.onAccent, primaryContainer = c.accentSoft, onPrimaryContainer = c.onAccentSoft,
            secondaryContainer = c.accentSoft, onSecondaryContainer = c.onAccentSoft,
            background = c.background, onBackground = c.text, surface = c.surface, onSurface = c.text,
            surfaceVariant = c.sidebar, onSurfaceVariant = c.muted, outline = c.muted, outlineVariant = c.line,
            surfaceContainer = c.surface, surfaceContainerLow = c.surface, surfaceContainerHigh = c.surface,
            surfaceContainerHighest = c.sidebar, surfaceContainerLowest = c.surface, surfaceTint = c.surface,
            error = c.bad, onError = c.onBad, errorContainer = c.badSoft, onErrorContainer = c.bad,
        ),
        typography = MaterialTheme.typography.copy(
            bodyLarge = type.body, bodyMedium = type.body, bodySmall = type.small,
            labelLarge = type.bodyStrong, labelMedium = type.small, titleMedium = type.heading, headlineSmall = type.title,
        ),
        shapes = Shapes(
            extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(10.dp),
            large = RoundedCornerShape(14.dp), extraLarge = RoundedCornerShape(16.dp),
        ),
    ) {
        CompositionLocalProvider(
            LocalColors provides c,
            LocalType provides type,
            LocalReduceMotion provides reduceMotion,
            LocalContentColor provides c.text,
            LocalTextStyle provides type.body,
            LocalScrollbarStyle provides ScrollbarStyle(
                minimalHeight = 32.dp, thickness = 8.dp, shape = RoundedCornerShape(4.dp), hoverDurationMillis = 150,
                unhoverColor = c.muted.copy(alpha = 0.25f), hoverColor = c.muted.copy(alpha = 0.6f),
            ),
            content = content,
        )
    }
}
