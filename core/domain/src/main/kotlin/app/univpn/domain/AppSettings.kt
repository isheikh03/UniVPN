package app.univpn.domain

enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

enum class LogDetail(val label: String) { NORMAL("Normal"), DETAILED("Detailed") }

/** Preferences that work today. Options that need an engine are not stored until an engine can honour them. */
data class AppSettings(
    val onboardingCompleted: Boolean = false,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val reduceMotion: Boolean = false,
    val confirmDelete: Boolean = true,
    val showLegacyProtocols: Boolean = false,
    val logDetail: LogDetail = LogDetail.NORMAL,
    val historyRetentionDays: Int = 90,
    val reconnect: Boolean = true,
    /** Closing the window hides it and leaves the connection running. */
    val background: Boolean = false,
    val notifications: Boolean = true,
    /** Connects the default profile when UniVPN starts. */
    val connectAtStart: Boolean = false,
) {
    companion object {
        val RETENTION_CHOICES = listOf(7, 30, 90, 365)
    }
}
