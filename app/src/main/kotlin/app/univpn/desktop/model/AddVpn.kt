package app.univpn.desktop.model

import app.univpn.application.AppError
import app.univpn.application.ConnectionCoordinator
import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.Readiness
import app.univpn.application.SettingsService
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.ImportProblem
import app.univpn.application.importing.ImportResult
import app.univpn.application.importing.ImportedConfig
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.FieldKeys
import app.univpn.domain.FieldSection
import app.univpn.domain.FieldSpec
import app.univpn.domain.GroupId
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileValidator
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.file.Path

enum class WizardStep(val title: String) {
    TYPE("Type"), CONFIGURE("Connection"), CREDENTIALS("Sign-in"), REVIEW("Check and save"), DONE("Done")
}

data class AddVpnState(
    val step: WizardStep = WizardStep.TYPE,
    val fromFile: Boolean = false,
    val protocol: VpnProtocol? = null,
    val name: String = "",
    val groupId: GroupId? = null,
    val values: Map<String, String> = emptyMap(),
    val secrets: Map<String, String> = emptyMap(),
    val errors: Map<String, String> = emptyMap(),
    val importing: Boolean = false,
    val imported: ImportedConfig? = null,
    val importProblems: List<ImportProblem> = emptyList(),
    /** The user agreed to leave out lines that could run programs. */
    val dropBlocked: Boolean = false,
    val vault: VaultStatus? = null,
    val readiness: Readiness? = null,
    /** What the server really is, when the chosen type can't work with it. */
    val betterType: VpnProtocol? = null,
    val saving: Boolean = false,
    val failure: String? = null,
    val saved: VpnProfile? = null,
) {
    val fields: List<FieldSpec> = protocol?.let { ProtocolForm.fields(it, values) }.orEmpty()
    fun fields(section: FieldSection) = fields.filter { it.section == section }
    val importedSecrets: Set<SecretName> get() = imported?.secrets?.keys.orEmpty()
    val hasSecrets: Boolean get() = importedSecrets.isNotEmpty() || secrets.values.any { it.isNotBlank() }
    val canContinue: Boolean
        get() = when (step) {
            WizardStep.CONFIGURE -> !fromFile || (imported != null && (imported.blocked.isEmpty() || dropBlocked))
            WizardStep.REVIEW -> !saving && vault != null && !(hasSecrets && vault is VaultStatus.Unavailable)
            else -> true
        }
}

class AddVpnViewModel(
    private val service: ProfileService,
    private val importer: ConfigImportService,
    private val coordinator: ConnectionCoordinator,
    private val vault: SecretVault,
    settings: SettingsService,
    private val scope: CoroutineScope,
) {
    private val mutable = MutableStateFlow(AddVpnState())
    val state: StateFlow<AddVpnState> = mutable.asStateFlow()
    val groups: StateFlow<List<ProfileGroup>> = service.observeGroups().stateIn(scope, SharingStarted.Eagerly, emptyList())
    val showLegacy: StateFlow<Boolean> =
        settings.observe().map { it.showLegacyProtocols }.stateIn(scope, SharingStarted.Eagerly, false)

    fun canConnect(protocol: VpnProtocol): Boolean = coordinator.hasEngine(protocol)

    fun reset() {
        mutable.value.imported?.secrets?.values?.forEach(SecretValue::close)
        mutable.value = AddVpnState()
    }

    fun chooseFile() {
        reset()
        mutable.update { it.copy(fromFile = true, step = WizardStep.CONFIGURE) }
    }

    fun chooseProtocol(protocol: VpnProtocol) {
        reset()
        val defaults = ProtocolForm.fields(protocol).mapNotNull { f -> f.default?.let { f.key to it } }.toMap()
        mutable.update { it.copy(protocol = protocol, values = defaults, step = WizardStep.CONFIGURE) }
    }

    fun import(path: Path) {
        reset()
        mutable.update { it.copy(fromFile = true, step = WizardStep.CONFIGURE, importing = true) }
        scope.launch {
            when (val result = importer.import(path)) {
                is ImportResult.Failure -> mutable.update { it.copy(importing = false, importProblems = result.problems) }
                is ImportResult.Success -> mutable.update {
                    val i = result.imported
                    it.copy(importing = false, imported = i, protocol = i.protocol, name = i.suggestedName, values = i.values)
                }
            }
        }
    }

    fun setName(text: String) = mutable.update { it.copy(name = text, errors = it.errors - ProfileValidator.NAME_FIELD) }
    fun setGroup(id: GroupId?) = mutable.update { it.copy(groupId = id) }
    fun setDropBlocked(agree: Boolean) = mutable.update { it.copy(dropBlocked = agree) }

    fun setField(field: FieldSpec, text: String) = mutable.update {
        val errors = it.errors - field.key
        if (field.kind.isSecret) it.copy(secrets = it.secrets + (field.key to text), errors = errors)
        else it.copy(values = it.values + (field.key to text), errors = errors)
    }

    fun back() = mutable.update {
        val previous = WizardStep.entries[(it.step.ordinal - 1).coerceAtLeast(0)]
        it.copy(step = previous, errors = emptyMap(), failure = null, betterType = null)
    }

    fun next() {
        val current = mutable.value
        if (!current.canContinue) return
        when (current.step) {
            WizardStep.CONFIGURE, WizardStep.CREDENTIALS -> {
                val sections = if (current.step == WizardStep.CONFIGURE) listOf(FieldSection.CONNECTION, FieldSection.NETWORK) else listOf(FieldSection.CREDENTIALS)
                val keys = sections.flatMap(current::fields).map { it.key }.toSet() +
                    if (current.step == WizardStep.CONFIGURE) setOf(ProfileValidator.NAME_FIELD) else emptySet()
                val errors = withDraft(current) { ProfileValidator.validate(it) }.filter { it.field in keys }
                if (errors.isNotEmpty()) mutable.update { it.copy(errors = errors.associate { e -> e.field to e.message }) }
                else {
                    val step = WizardStep.entries[current.step.ordinal + 1]
                    mutable.update { it.copy(step = step, errors = emptyMap()) }
                    if (step == WizardStep.REVIEW) check()
                }
            }
            WizardStep.REVIEW -> save()
            WizardStep.TYPE, WizardStep.DONE -> Unit
        }
    }

    fun check() {
        val current = mutable.value
        current.saved?.let { profile ->
            scope.launch {
                val readiness = coordinator.readiness(profile)
                mutable.update { if (it.saved?.id == profile.id) it.copy(readiness = readiness) else it }
            }
            return
        }
        val protocol = current.protocol ?: return
        // Slower than the rest, because it asks the server. Nothing waits for it.
        current.values[FieldKeys.HOST]?.takeIf { it.isNotBlank() }?.let { host ->
            scope.launch {
                val better = coordinator.betterType(protocol, ServerAddress(host.trim(), current.values[FieldKeys.PORT]?.trim()?.toIntOrNull()))
                mutable.update { if (it.step == WizardStep.REVIEW && it.protocol == protocol && it.values == current.values) it.copy(betterType = better) else it }
            }
        }
        scope.launch {
            val status = vault.status()
            val readiness = coordinator.readiness(protocol)
            mutable.update { it.copy(vault = status, readiness = readiness) }
        }
    }

    /** Goes on with the type that fits, and keeps what was entered. */
    fun useBetterType() {
        val better = mutable.value.betterType ?: return
        mutable.update {
            val fields = ProtocolForm.fields(better, it.values)
            val keys = fields.map(FieldSpec::key).toSet()
            it.copy(
                protocol = better, betterType = null, readiness = null, failure = null, secrets = it.secrets.filterKeys(keys::contains),
                values = fields.mapNotNull { f -> f.default?.let { value -> f.key to value } }.toMap() + it.values.filterKeys(keys::contains),
            )
        }
        check()
    }

    private fun save() {
        val current = mutable.value
        mutable.update { it.copy(saving = true, failure = null) }
        scope.launch {
            when (val result = withDraft(current) { service.create(it) }) {
                is Outcome.Ok -> {
                    reset()
                    val readiness = coordinator.readiness(result.value)
                    mutable.update { it.copy(step = WizardStep.DONE, saved = result.value, readiness = readiness) }
                }
                is Outcome.Failed -> mutable.update {
                    val error = result.error
                    it.copy(
                        saving = false, failure = error.message,
                        errors = (error as? AppError.Invalid)?.fields?.associate { f -> f.field to f.message }.orEmpty(),
                    )
                }
            }
        }
    }

    /** Builds the draft with short-lived copies of the secrets and wipes those copies afterwards. */
    private inline fun <T> withDraft(state: AddVpnState, block: (ProfileDraft) -> T): T {
        val secrets = state.imported?.secrets.orEmpty().mapValues { it.value.copy() } + state.secrets.toSecretValues()
        try {
            return block(
                ProfileDraft(state.name, checkNotNull(state.protocol), state.groupId, state.values, secrets, state.imported?.config),
            )
        } finally {
            secrets.values.forEach(SecretValue::close)
        }
    }
}
