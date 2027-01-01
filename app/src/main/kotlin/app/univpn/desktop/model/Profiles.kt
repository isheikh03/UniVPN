package app.univpn.desktop.model

import app.univpn.application.AppError
import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.SettingsService
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.GroupId
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

fun VpnProfile.matches(query: String): Boolean {
    val text = query.trim()
    return text.isEmpty() || listOfNotNull(name, server?.host, protocol.displayName).any { it.contains(text, ignoreCase = true) }
}

sealed interface ProfileFilter {
    fun accepts(profile: VpnProfile): Boolean = when (this) {
        All -> true
        Favorites -> profile.isFavorite
        is Group -> profile.groupId == id
    }

    data object All : ProfileFilter
    data object Favorites : ProfileFilter
    data class Group(val id: GroupId) : ProfileFilter
}

/** The form behind "Edit". Typed secrets live here only until the form closes. */
data class ProfileEditor(
    val id: ProfileId,
    val name: String,
    val groupId: GroupId?,
    val values: Map<String, String>,
    val secrets: Map<String, String> = emptyMap(),
    val forget: Set<SecretName> = emptySet(),
    val errors: Map<String, String> = emptyMap(),
    val failure: String? = null,
    val saving: Boolean = false,
)

sealed interface ProfilesDialog {
    data class DeleteProfile(val profile: VpnProfile) : ProfilesDialog
    data class NameGroup(val group: ProfileGroup?) : ProfilesDialog
    data class DeleteGroup(val group: ProfileGroup) : ProfilesDialog
}

data class ProfilesView(
    val query: String = "",
    val filter: ProfileFilter = ProfileFilter.All,
    val selectedId: ProfileId? = null,
    val editor: ProfileEditor? = null,
    val dialog: ProfilesDialog? = null,
)

data class ProfilesState(
    val loaded: Boolean = false,
    val all: List<VpnProfile> = emptyList(),
    val groups: List<ProfileGroup> = emptyList(),
    val view: ProfilesView = ProfilesView(),
) {
    val visible: List<VpnProfile> = all.filter { view.filter.accepts(it) && it.matches(view.query) }
    val selected: VpnProfile? = visible.firstOrNull { it.id == view.selectedId } ?: visible.firstOrNull()
}

class ProfilesViewModel(
    private val service: ProfileService,
    private val settings: SettingsService,
    private val connection: StateFlow<ConnectionState>,
    private val messages: Messages,
    private val scope: CoroutineScope,
) {
    private val view = MutableStateFlow(ProfilesView())
    val state: StateFlow<ProfilesState> = combine(service.observeProfiles(), service.observeGroups(), view) { profiles, groups, v ->
        val filter = (v.filter as? ProfileFilter.Group)?.takeIf { f -> groups.none { it.id == f.id } }
        ProfilesState(true, profiles, groups, if (filter == null) v else v.copy(filter = ProfileFilter.All))
    }.stateIn(scope, SharingStarted.Eagerly, ProfilesState())

    fun search(text: String) = view.update { it.copy(query = text) }
    fun filter(filter: ProfileFilter) = view.update { it.copy(filter = filter) }
    fun select(id: ProfileId) = view.update { if (it.selectedId == id) it else it.copy(selectedId = id, editor = null) }
    fun open(dialog: ProfilesDialog?) = view.update { it.copy(dialog = dialog) }

    /** Clears anything that could hide the profile, then selects it. */
    fun reveal(id: ProfileId) = view.update { ProfilesView(selectedId = id) }

    fun edit(profile: VpnProfile) = view.update {
        it.copy(selectedId = profile.id, editor = ProfileEditor(profile.id, profile.name, profile.groupId, profile.formValues()))
    }

    fun closeEditor() = view.update { it.copy(editor = null) }

    fun change(transform: (ProfileEditor) -> ProfileEditor) = view.update { it.copy(editor = it.editor?.let(transform)) }

    fun saveEditor() {
        val editor = view.value.editor?.takeUnless { it.saving } ?: return
        val profile = state.value.all.firstOrNull { it.id == editor.id } ?: return closeEditor()
        change { it.copy(saving = true, errors = emptyMap(), failure = null) }
        scope.launch {
            val secrets = editor.secrets.toSecretValues()
            val draft = ProfileDraft(editor.name, profile.protocol, editor.groupId, editor.values, secrets)
            val result = try {
                service.update(editor.id, draft, editor.forget)
            } finally {
                secrets.values.forEach(SecretValue::close)
            }
            when (result) {
                is Outcome.Ok -> { closeEditor(); messages.show("Changes saved.") }
                is Outcome.Failed -> change {
                    val error = result.error
                    if (error is AppError.Invalid) it.copy(saving = false, errors = error.fields.associate { f -> f.field to f.message })
                    else it.copy(saving = false, failure = error.message)
                }
            }
        }
    }

    fun toggleFavorite(profile: VpnProfile) = run { service.setFavorite(profile.id, !profile.isFavorite) }
    fun makeDefault(profile: VpnProfile) = run("\"${profile.name}\" is now the default.") { service.setDefault(profile.id) }

    fun duplicate(profile: VpnProfile) {
        scope.launch {
            when (val result = service.duplicate(profile.id)) {
                is Outcome.Ok -> { reveal(result.value.id); messages.show("Created \"${result.value.name}\".") }
                is Outcome.Failed -> messages.show(result.error)
            }
        }
    }

    fun requestDelete(profile: VpnProfile) {
        if (isInUse(profile)) return messages.show("Disconnect \"${profile.name}\" before you delete it.")
        scope.launch {
            if (settings.observe().first().confirmDelete) open(ProfilesDialog.DeleteProfile(profile)) else delete(profile)
        }
    }

    private fun isInUse(profile: VpnProfile) = connection.value.let { it.isActive && it.profileId == profile.id }

    fun delete(profile: VpnProfile) {
        view.update { it.copy(dialog = null, editor = null) }
        if (isInUse(profile)) return messages.show("Disconnect \"${profile.name}\" before you delete it.")
        run("Deleted \"${profile.name}\".") { service.delete(profile.id) }
    }

    fun saveGroup(group: ProfileGroup?, name: String) {
        open(null)
        run { service.saveGroup(group?.id, name) }
    }

    fun deleteGroup(group: ProfileGroup) {
        open(null)
        run("Deleted the group \"${group.name}\". Its profiles were kept.") { service.deleteGroup(group.id) }
    }

    private fun run(success: String? = null, action: suspend () -> Outcome<*>) {
        scope.launch {
            when (val result = action()) {
                is Outcome.Ok -> success?.let(messages::show)
                is Outcome.Failed -> messages.show(result.error)
            }
        }
    }
}

/** Everything of a profile that a form shows, except passwords and keys. */
internal fun VpnProfile.formValues(): Map<String, String> = options + listOfNotNull(
    server?.host?.let { FieldKeys.HOST to it }, server?.port?.let { FieldKeys.PORT to "$it" }, username?.let { FieldKeys.USERNAME to it },
)

internal fun Map<String, String>.toSecretValues(): Map<SecretName, SecretValue> =
    filterValues { it.isNotBlank() }.entries.associate { (key, text) ->
        val name = SecretName(key)
        // Keys are pasted, often with stray blank lines. Passwords are taken exactly as typed.
        name to SecretValue.of(if (name == SecretName.PASSWORD || name == SecretName.KEY_PASSPHRASE) text else text.trim())
    }
