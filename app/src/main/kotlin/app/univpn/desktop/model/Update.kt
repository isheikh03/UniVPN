package app.univpn.desktop.model

import app.univpn.application.SettingsService
import app.univpn.application.updates.Release
import app.univpn.application.updates.UpdateService
import app.univpn.desktop.AppIcons
import app.univpn.platform.DesktopNotice
import app.univpn.platform.UpdateException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

sealed interface UpdateState {
    data object Unknown : UpdateState
    data object Checking : UpdateState
    data object Newest : UpdateState

    /** The website couldn't be asked. */
    data class NoAnswer(val reason: String) : UpdateState

    /** There is a newer version. The page and the sidebar show it in all of these. */
    sealed interface Found : UpdateState { val release: Release }

    /** [byHand]: this installation can't replace itself. [failure] is why the last try didn't work. */
    data class Available(override val release: Release, val byHand: Boolean, val failure: String? = null) : Found
    data class Downloading(override val release: Release, val share: Float) : Found

    /** The system asks for permission and installs it. */
    data class Installing(override val release: Release) : Found
}

data class UpdateTiming(val first: Duration = 10.seconds, val again: Duration = 24.hours)

/** Looks for new versions, and replaces this one when the user wants it. Nothing is downloaded before that. */
class UpdateViewModel(
    private val updates: UpdateService,
    private val settings: SettingsService,
    private val background: BackgroundModel,
    private val scope: CoroutineScope,
    private val timing: UpdateTiming = UpdateTiming(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mutable = MutableStateFlow<UpdateState>(UpdateState.Unknown)
    val state: StateFlow<UpdateState> = mutable.asStateFlow()
    private var work: Job? = null
    private var announced: String? = null

    init {
        scope.launch {
            settings.observe().map { it.checkUpdates && it.onboardingCompleted }.distinctUntilChanged().collectLatest { wanted ->
                if (!wanted) return@collectLatest
                delay(timing.first)
                while (true) {
                    look(quietly = true)
                    delay(timing.again)
                }
            }
        }
    }

    fun check() {
        if (work?.isActive != true) work = scope.launch { look(quietly = false) }
    }

    /** [quietly]: nobody asked, so a missing connection is not worth a message. */
    private suspend fun look(quietly: Boolean) {
        val before = state.value
        if (before is UpdateState.Checking || before is UpdateState.Downloading || before is UpdateState.Installing) return
        if (!quietly) mutable.value = UpdateState.Checking
        try {
            val release = updates.newest()
            mutable.value = if (release == null) UpdateState.Newest else UpdateState.Available(release, byHand = updates.fileOf(release) == null)
            if (release != null && quietly && announced != release.version) {
                announced = release.version
                if (settings.current().notifications) background.tell(DesktopNotice("UniVPN ${release.version} is available", "To update, open About UniVPN.", AppIcons.large))
            }
        } catch (e: UpdateException) {
            if (quietly) log.info("Could not look for a new version: {}", e.message) else mutable.value = UpdateState.NoAnswer(e.message)
        }
    }

    /** Downloads the new version, installs it and starts it. UniVPN ends in between, and the VPN with it. */
    fun update() {
        val release = (state.value as? UpdateState.Available)?.takeUnless { it.byHand }?.release ?: return
        if (work?.isActive == true) return
        mutable.value = UpdateState.Downloading(release, 0f)
        work = scope.launch {
            try {
                var shown = 0
                val file = updates.download(release) { share ->
                    val percent = (share * 100).toInt()
                    if (percent != shown) { shown = percent; mutable.value = UpdateState.Downloading(release, share) }
                }
                mutable.value = UpdateState.Installing(release)
                val last = updates.install(file)
                background.quit(last::run) { failed(release, "The new version couldn't be started: ${it.message}") }
            } catch (e: CancellationException) {
                mutable.value = UpdateState.Available(release, byHand = false)
                throw e
            } catch (e: UpdateException) {
                failed(release, e.message)
            } catch (e: IOException) {
                log.error("The update failed", e)
                failed(release, "The update couldn't be installed. The logs have the details.")
            }
        }
    }

    private fun failed(release: Release, reason: String) { mutable.value = UpdateState.Available(release, byHand = false, failure = reason) }

    /** Only while it downloads. */
    fun cancel() {
        if (state.value is UpdateState.Downloading) work?.cancel()
    }
}
