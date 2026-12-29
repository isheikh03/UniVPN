package app.univpn.desktop.model

import androidx.compose.ui.graphics.vector.ImageVector
import app.univpn.application.AppError
import app.univpn.application.Outcome
import app.univpn.application.SettingsService
import app.univpn.desktop.Logging
import app.univpn.desktop.design.UniIcons
import app.univpn.domain.AppSettings
import app.univpn.domain.ThemeMode
import app.univpn.platform.SystemThemeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class Destination(val title: String, val icon: ImageVector) {
    DASHBOARD("Dashboard", UniIcons.Dashboard),
    PROFILES("VPN Profiles", UniIcons.Profiles),
    ADD("Add VPN", UniIcons.Add),
    HISTORY("Connection History", UniIcons.History),
    DIAGNOSTICS("Diagnostics", UniIcons.Diagnostics),
    SETTINGS("Settings", UniIcons.Settings),
    GUIDE("User Guideline", UniIcons.Guide),
    ABOUT("About UniVPN", UniIcons.About),
}

/** Short confirmations and errors shown at the bottom of the window. */
class Messages {
    private val channel = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val flow: SharedFlow<String> = channel.asSharedFlow()

    fun show(text: String) {
        channel.tryEmit(text)
    }

    fun show(error: AppError) = show(error.message)
}

class Navigator {
    private val mutable = MutableStateFlow(Destination.DASHBOARD)
    val current: StateFlow<Destination> = mutable.asStateFlow()
    fun open(destination: Destination) {
        mutable.value = destination
    }
}

data class ShellState(val settings: AppSettings, val dark: Boolean)

class ShellViewModel(
    private val settings: SettingsService,
    theme: SystemThemeSource,
    private val messages: Messages,
    private val scope: CoroutineScope,
) {
    /** Null only until the first settings have been read. */
    val state: StateFlow<ShellState?> = combine(settings.observe(), theme.prefersDark()) { current, systemDark ->
        Logging.setDetail(current.logDetail)
        val dark = when (current.theme) {
            ThemeMode.SYSTEM -> systemDark ?: false
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        ShellState(current, dark)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun completeOnboarding() {
        scope.launch {
            val result = settings.update { it.copy(onboardingCompleted = true) }
            if (result is Outcome.Failed) messages.show(result.error)
        }
    }
}
