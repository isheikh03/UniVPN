package app.univpn.desktop.model

import app.univpn.application.ConnectionCoordinator
import app.univpn.application.Readiness
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GuideState(
    /** Null shows the list of guides. */
    val guide: Guide? = null,
    val query: String = "",
    /** Whether this computer can connect the VPN types of the open guide. Types that weren't checked yet are missing. */
    val readiness: Map<VpnProtocol, Readiness> = emptyMap(),
) {
    val found: List<Guide> get() = Guides.ALL.filter { it.matches(query) }
}

class GuideViewModel(private val coordinator: ConnectionCoordinator, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(GuideState())
    val state: StateFlow<GuideState> = mutable.asStateFlow()

    fun search(text: String) = mutable.update { it.copy(query = text) }

    fun open(id: String?) {
        mutable.update { it.copy(guide = id?.let(Guides::find), readiness = emptyMap()) }
        check()
    }

    fun check() {
        val guide = mutable.value.guide ?: return
        scope.launch {
            val result = guide.ways.map { it.protocol }.distinct().associateWith { coordinator.readiness(it) }
            // Another guide may have been opened meanwhile.
            mutable.update { if (it.guide == guide) it.copy(readiness = result) else it }
        }
    }
}
