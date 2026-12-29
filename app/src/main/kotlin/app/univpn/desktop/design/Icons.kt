package app.univpn.desktop.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Outline icons drawn for UniVPN on a 24-unit grid with one stroke weight. */
object UniIcons {
    val Logo = icon("logo", "M5.5 5.8v6.5a6.5 6.5 0 0 0 13 0V5.8", "M12 5v5.6", stroke = 2.6f)
    val Dashboard = icon("dashboard", "M4 15a8 8 0 1 1 16 0", "M12 15l3.5-4.5", "M7 19h10")
    val Profiles = icon("profiles", "M5 4h14a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1z", "M5 13h14a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z", "M8 7.5h.01M8 16.5h.01")
    val Add = icon("add", "M12 5v14M5 12h14")
    val History = icon("history", "M4.5 9A8 8 0 1 1 4 12.5", "M4 4.5V9h4.5", "M12 8v4.5l3 1.8")
    val Diagnostics = icon("diagnostics", "M3 12h4l2.5-6.5 4.5 13 2.5-6.5H21")
    val Settings = icon("settings", "M4 7h8M18 7h2M4 17h2M12 17h8", "M12 7a3 3 0 1 0 6 0a3 3 0 1 0-6 0", "M6 17a3 3 0 1 0 6 0a3 3 0 1 0-6 0")
    val Guide = icon("guide", "M12 6.5C10 5 7 4.7 3.5 5v13c3.5-.3 6.5 0 8.5 1.5 2-1.5 5-1.8 8.5-1.5V5C17 4.7 14 5 12 6.5z", "M12 6.5v13")
    val About = icon("about", "M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0-17 0", "M12 11v5M12 8h.01")
    val Star = icon("star", STAR)
    val StarFilled = icon("star-filled", STAR, filled = true)
    val Search = icon("search", "M4.5 10.5a6 6 0 1 0 12 0a6 6 0 1 0-12 0", "M15 15l5 5")
    val Edit = icon("edit", "M5 19l1-4L16 5l3 3L9 18z")
    val Copy = icon("copy", "M9 9h10v10H9z", "M5 15V5h10")
    val Delete = icon("delete", "M5 7h14M10 7V4.5h4V7M7 7l1 12.5h8L17 7")
    val Check = icon("check", "M5 12.5l4.5 4.5L19 7.5", stroke = 2.2f)
    val Close = icon("close", "M6.5 6.5l11 11M17.5 6.5l-11 11")
    val Warning = icon("warning", "M12 4.5l8.5 15h-17z", "M12 10v4.5M12 17h.01")
    val ChevronDown = icon("chevron-down", "M7 10l5 5 5-5")
    val ChevronRight = icon("chevron-right", "M10 7l5 5-5 5")
    val File = icon("file", "M7 3.5h7l4 4v13H7z", "M14 3.5v4h4")
    val Lock = icon("lock", "M6 11h12v9H6z", "M8.5 11V8a3.5 3.5 0 0 1 7 0v3")
    val Refresh = icon("refresh", "M19.5 12a7.5 7.5 0 1 1-2.2-5.3L19.5 9", "M19.5 4.5V9H15")
    val Down = icon("down", "M12 5v13M6.5 12.5L12 18l5.5-5.5")
    val Up = icon("up", "M12 19V6M6.5 11.5L12 6l5.5 5.5")
    val Show = icon("show", "M3 12s3.5-6 9-6 9 6 9 6-3.5 6-9 6-9-6-9-6z", "M9.5 12a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0-5 0")
    val Hide = icon("hide", "M3 12s3.5-6 9-6 9 6 9 6-3.5 6-9 6-9-6-9-6z", "M5 19L19 5")
    val Folder = icon("folder", "M3.5 6h6l2 2.5h9V19h-17z")

    private fun icon(name: String, vararg paths: String, stroke: Float = 1.7f, filled: Boolean = false): ImageVector =
        ImageVector.Builder("univpn.$name", 24.dp, 24.dp, 24f, 24f).apply {
            paths.forEach {
                addPath(
                    addPathNodes(it), fill = if (filled) SolidColor(Color.Black) else null, stroke = SolidColor(Color.Black),
                    strokeLineWidth = stroke, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()
}

private const val STAR = "M12 4l2.5 5.1 5.6.8-4.05 4 .95 5.6-5-2.65-5 2.65.95-5.6-4.05-4 5.6-.8z"
