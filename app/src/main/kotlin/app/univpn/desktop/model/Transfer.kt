package app.univpn.desktop.model

import app.univpn.application.AppError
import app.univpn.application.Outcome
import app.univpn.application.transfer.IncomingProfile
import app.univpn.application.transfer.OpenedFile
import app.univpn.application.transfer.ProfileTransferService
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The dialog that is open while profiles move to or from another computer. */
sealed interface TransferState {
    val busy: Boolean

    data class Export(
        val profiles: List<VpnProfile>,
        val selected: Set<ProfileId>,
        val query: String = "",
        val withSecrets: Boolean = true,
        /** Typed here, and gone when the dialog closes. */
        val password: String = "",
        val repeated: String = "",
        val errors: Map<String, String> = emptyMap(),
        val failure: String? = null,
        override val busy: Boolean = false,
    ) : TransferState {
        val visible: List<VpnProfile> get() = profiles.filter { it.matches(query) }

        /** Without their keys these can't connect, and nobody can type the keys in. */
        val needingTheirFile: List<VpnProfile> get() = profiles.filter { it.id in selected && ProfileTransferService.needsItsFile(it) }
    }

    data class Unlock(val file: Path, val password: String = "", val error: String? = null, override val busy: Boolean = false) : TransferState

    /** [selected] has places in [profiles], because names can occur twice. */
    data class Import(
        val profiles: List<IncomingProfile>,
        val selected: Set<Int>,
        val query: String = "",
        val failure: String? = null,
        val vaultFailed: Boolean = false,
        override val busy: Boolean = false,
    ) : TransferState {
        val visible: List<Int> get() = profiles.indices.filter { i ->
            val text = query.trim()
            text.isEmpty() || profiles[i].let { listOfNotNull(it.name, it.server?.host, it.protocol?.displayName) }.any { it.contains(text, ignoreCase = true) }
        }
    }
}

class TransferViewModel(
    private val service: ProfileTransferService,
    private val profiles: ProfilesViewModel,
    private val messages: Messages,
    private val scope: CoroutineScope,
) {
    private val mutable = MutableStateFlow<TransferState?>(null)
    val state: StateFlow<TransferState?> = mutable.asStateFlow()

    fun startExport() {
        val all = profiles.state.value.all
        mutable.value = TransferState.Export(all, all.map { it.id }.toSet())
    }

    fun changeExport(transform: (TransferState.Export) -> TransferState.Export) = mutable.update { if (it is TransferState.Export && !it.busy) transform(it) else it }

    /** True when the user may choose where to save. Otherwise the dialog shows what is missing. */
    fun checkExport(): Boolean {
        val current = mutable.value as? TransferState.Export ?: return false
        val errors = if (!current.withSecrets) emptyMap() else buildMap {
            if (current.password.length < ProfileTransferService.MIN_PASSWORD) put(PASSWORD, "Use at least ${ProfileTransferService.MIN_PASSWORD} characters.")
            else if (current.password != current.repeated) put(REPEATED, "The two passwords are different.")
        }
        changeExport { it.copy(errors = errors, failure = null) }
        return errors.isEmpty() && current.selected.isNotEmpty() && !current.busy
    }

    fun export(target: Path) {
        val current = (mutable.value as? TransferState.Export)?.takeUnless { it.busy } ?: return
        mutable.value = current.copy(busy = true, failure = null)
        scope.launch {
            val password = if (current.withSecrets) SecretValue.of(current.password) else null
            val result = try { service.export(current.selected, target, password) } finally { password?.close() }
            when (result) {
                is Outcome.Ok -> { mutable.value = null; messages.show("${profiles(current.selected.size)} exported to ${result.value.fileName}.") }
                is Outcome.Failed -> mutable.value = current.copy(failure = result.error.message)
            }
        }
    }

    fun open(file: Path) {
        if (mutable.value?.busy == true) return
        close()
        read(file, null)
    }

    fun typePassword(text: String) = mutable.update { if (it is TransferState.Unlock) it.copy(password = text, error = null) else it }

    fun unlock() {
        val current = (mutable.value as? TransferState.Unlock)?.takeUnless { it.busy } ?: return
        if (current.password.isEmpty()) return mutable.update { current.copy(error = "Enter the password of the file.") }
        mutable.value = current.copy(busy = true, error = null)
        read(current.file, current.password)
    }

    private fun read(file: Path, typed: String?) {
        scope.launch {
            val password = typed?.let(SecretValue::of)
            val result = try { service.open(file, password) } finally { password?.close() }
            when (result) {
                OpenedFile.NeedsPassword -> mutable.value = TransferState.Unlock(file)
                is OpenedFile.Failed ->
                    if (result.wrongPassword) mutable.value = TransferState.Unlock(file, typed.orEmpty(), result.message)
                    else { mutable.value = null; messages.show(result.message) }
                is OpenedFile.Ready ->
                    if (result.profiles.isEmpty()) { mutable.value = null; messages.show("There are no profiles in this file.") }
                    else mutable.value = TransferState.Import(result.profiles, result.profiles.indices.filter { i -> result.profiles[i].let { it.canImport && !it.alreadyHere } }.toSet())
            }
        }
    }

    fun changeImport(transform: (TransferState.Import) -> TransferState.Import) = mutable.update { if (it is TransferState.Import && !it.busy) transform(it) else it }

    fun import(withSecrets: Boolean = true) {
        val current = (mutable.value as? TransferState.Import)?.takeUnless { it.busy || it.selected.isEmpty() } ?: return
        mutable.value = current.copy(busy = true, failure = null)
        scope.launch {
            val chosen = current.selected.sorted().map(current.profiles::get)
            when (val result = service.import(chosen, withSecrets)) {
                is Outcome.Ok -> {
                    mutable.value = null
                    current.profiles.forEach(IncomingProfile::close)
                    result.value.firstOrNull()?.let { profiles.reveal(it.id) }
                    val incomplete = if (withSecrets) chosen.count { it.missing.isNotEmpty() } else 0
                    messages.show(
                        "${profiles(result.value.size)} imported." + when {
                            !withSecrets -> " Their passwords and keys were left out."
                            incomplete > 0 -> " ${profiles(incomplete)} came without passwords or keys."
                            else -> ""
                        },
                    )
                }
                is Outcome.Failed -> mutable.value = current.copy(failure = result.error.message, vaultFailed = result.error is AppError.Vault)
            }
        }
    }

    fun close() {
        val current = mutable.value
        if (current?.busy == true) return
        (current as? TransferState.Import)?.profiles?.forEach(IncomingProfile::close)
        mutable.value = null
    }

    companion object {
        const val PASSWORD = "password"
        const val REPEATED = "repeated"
        fun profiles(count: Int) = if (count == 1) "1 profile" else "$count profiles"
    }
}
