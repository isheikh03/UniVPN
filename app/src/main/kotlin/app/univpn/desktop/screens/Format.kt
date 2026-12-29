package app.univpn.desktop.screens

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

fun formatDuration(duration: Duration): String {
    val s = duration.seconds.coerceAtLeast(0)
    return "%d:%02d:%02d".format(Locale.ROOT, s / 3600, s % 3600 / 60, s % 60)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    var value = bytes / 1000.0
    for (unit in listOf("KB", "MB", "GB")) {
        if (value < 999.95) return "%.1f %s".format(value, unit)
        value /= 1000
    }
    return "%.1f TB".format(value)
}

fun formatRate(bytesPerSecond: Long) = "${formatBytes(bytesPerSecond)}/s"

fun formatTime(instant: Instant): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(instant)
