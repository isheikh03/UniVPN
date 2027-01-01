package app.univpn.persistence

import app.univpn.application.ports.GroupRepository
import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.ProfileRepository
import app.univpn.application.ports.SettingsRepository
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.GroupId
import app.univpn.domain.HistoryEntry
import app.univpn.domain.LogDetail
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.ThemeMode
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import java.sql.Connection
import java.time.Instant

class SqliteProfileRepository(private val db: Database) : ProfileRepository {
    override fun observeAll() = db.observe(::load)
    override suspend fun all() = db.read(::load)
    override suspend fun find(id: ProfileId) = db.read { c -> load(c, id).firstOrNull() }

    override suspend fun save(profile: VpnProfile) = db.write { c ->
        if (profile.isDefault) c.run("UPDATE vpn_profile SET is_default = 0 WHERE is_default = 1 AND id <> ?", profile.id.value)
        c.run(
            """
            INSERT INTO vpn_profile (id, name, protocol, server_host, server_port, username, group_id, is_favorite,
                                     is_default, config, created_at, updated_at, last_connected_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                name = excluded.name, protocol = excluded.protocol, server_host = excluded.server_host,
                server_port = excluded.server_port, username = excluded.username, group_id = excluded.group_id,
                is_favorite = excluded.is_favorite, is_default = excluded.is_default, config = excluded.config,
                updated_at = excluded.updated_at, last_connected_at = excluded.last_connected_at
            """,
            profile.id.value, profile.name, profile.protocol.id, profile.server?.host, profile.server?.port,
            profile.username, profile.groupId?.value, profile.isFavorite, profile.isDefault, profile.config,
            profile.createdAt, profile.updatedAt, profile.lastConnectedAt,
        )
        c.run("DELETE FROM profile_option WHERE profile_id = ?", profile.id.value)
        profile.options.forEach { (name, value) ->
            c.run("INSERT INTO profile_option (profile_id, name, value) VALUES (?, ?, ?)", profile.id.value, name, value)
        }
        c.run("DELETE FROM profile_secret WHERE profile_id = ?", profile.id.value)
        profile.secrets.forEach { c.run("INSERT INTO profile_secret (profile_id, name) VALUES (?, ?)", profile.id.value, it.value) }
    }

    override suspend fun delete(id: ProfileId) {
        db.write { it.run("DELETE FROM vpn_profile WHERE id = ?", id.value) }
    }

    private fun load(c: Connection): List<VpnProfile> = load(c, null)

    private fun load(c: Connection, only: ProfileId?): List<VpnProfile> {
        val options = c.query("SELECT profile_id, name, value FROM profile_option WHERE ?1 IS NULL OR profile_id = ?1", only?.value) {
            Triple(getString(1), getString(2), getString(3))
        }.groupBy({ it.first }, { it.second to it.third })
        val secrets = c.query("SELECT profile_id, name FROM profile_secret WHERE ?1 IS NULL OR profile_id = ?1", only?.value) {
            getString(1) to SecretName(getString(2))
        }.groupBy({ it.first }, { it.second })
        return c.query(
            "SELECT * FROM vpn_profile WHERE ?1 IS NULL OR id = ?1 ORDER BY is_favorite DESC, name COLLATE NOCASE, created_at",
            only?.value,
        ) {
            val id = getString("id")
            // A profile written by a newer build with an unknown protocol is skipped, never misread.
            VpnProtocol.fromId(getString("protocol"))?.let { protocol ->
                VpnProfile(
                    id = ProfileId(id),
                    name = getString("name"),
                    protocol = protocol,
                    server = getString("server_host")?.let { ServerAddress(it, intOrNull("server_port")) },
                    username = getString("username"),
                    groupId = getString("group_id")?.let(::GroupId),
                    isFavorite = getInt("is_favorite") == 1,
                    isDefault = getInt("is_default") == 1,
                    options = options[id].orEmpty().toMap(),
                    config = getString("config"),
                    secrets = secrets[id].orEmpty().toSet(),
                    createdAt = instant("created_at"),
                    updatedAt = instant("updated_at"),
                    lastConnectedAt = instantOrNull("last_connected_at"),
                )
            }
        }.filterNotNull()
    }
}

class SqliteGroupRepository(private val db: Database) : GroupRepository {
    override fun observeAll() = db.observe { c ->
        c.query("SELECT id, name FROM profile_group ORDER BY name COLLATE NOCASE") { ProfileGroup(GroupId(getString(1)), getString(2)) }
    }

    override suspend fun save(group: ProfileGroup) {
        db.write {
            it.run(
                "INSERT INTO profile_group (id, name) VALUES (?, ?) ON CONFLICT (id) DO UPDATE SET name = excluded.name",
                group.id.value, group.name,
            )
        }
    }

    override suspend fun delete(id: GroupId) {
        db.write { it.run("DELETE FROM profile_group WHERE id = ?", id.value) }
    }
}

class SqliteHistoryRepository(private val db: Database) : HistoryRepository {
    override fun observeRecent(limit: Int) = db.observe { c ->
        c.query("SELECT * FROM connection_history ORDER BY started_at DESC LIMIT ?", limit) {
            VpnProtocol.fromId(getString("protocol"))?.let { protocol ->
                HistoryEntry(
                    id = getString("id"),
                    profileId = getString("profile_id")?.let(::ProfileId),
                    profileName = getString("profile_name"),
                    protocol = protocol,
                    server = getString("server"),
                    startedAt = instant("started_at"),
                    endedAt = instantOrNull("ended_at"),
                    outcome = ConnectionOutcome.fromId(getString("outcome")),
                    detail = getString("detail"),
                    receivedBytes = getLong("received_bytes"),
                    sentBytes = getLong("sent_bytes"),
                )
            }
        }.filterNotNull()
    }

    override suspend fun save(entry: HistoryEntry) {
        db.write {
            it.run(
                """
                INSERT INTO connection_history (id, profile_id, profile_name, protocol, server, started_at, ended_at,
                                                outcome, detail, received_bytes, sent_bytes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET
                    ended_at = excluded.ended_at, outcome = excluded.outcome, detail = excluded.detail,
                    received_bytes = excluded.received_bytes, sent_bytes = excluded.sent_bytes
                """,
                entry.id, entry.profileId?.value, entry.profileName, entry.protocol.id, entry.server, entry.startedAt,
                entry.endedAt, entry.outcome.id, entry.detail, entry.receivedBytes, entry.sentBytes,
            )
        }
    }

    override suspend fun addEvent(event: ConnectionEvent) {
        db.write {
            it.run(
                "INSERT INTO connection_event (history_id, at, phase, message) VALUES (?, ?, ?, ?)",
                event.historyId, event.at, event.phase.name, event.message,
            )
        }
    }

    override suspend fun events(historyId: String) = db.read { c ->
        c.query("SELECT at, phase, message FROM connection_event WHERE history_id = ? ORDER BY at, id", historyId) {
            ConnectionEvent(historyId, instant("at"), ConnectionPhase.valueOf(getString("phase")), getString("message"))
        }
    }

    override suspend fun markInterrupted(detail: String): Int = db.write {
        it.run(
            "UPDATE connection_history SET outcome = ?, detail = ? WHERE outcome = ?",
            ConnectionOutcome.INTERRUPTED.id, detail, ConnectionOutcome.IN_PROGRESS.id,
        )
    }

    override suspend fun deleteStartedBefore(cutoff: Instant): Int =
        db.write { it.run("DELETE FROM connection_history WHERE started_at < ?", cutoff) }

    override suspend fun clear() {
        db.write { it.run("DELETE FROM connection_history") }
    }
}

class SqliteSettingsRepository(private val db: Database) : SettingsRepository {
    override fun observe() = db.observe(::load)
    override suspend fun get() = db.read(::load)

    override suspend fun save(settings: AppSettings) = db.write { c ->
        mapOf(
            "onboarding.completed" to settings.onboardingCompleted,
            "appearance.theme" to settings.theme.name,
            "appearance.reduce-motion" to settings.reduceMotion,
            "general.confirm-delete" to settings.confirmDelete,
            "security.show-legacy" to settings.showLegacyProtocols,
            "logging.detail" to settings.logDetail.name,
            "history.retention-days" to settings.historyRetentionDays,
            "connection.reconnect" to settings.reconnect,
            "general.background" to settings.background,
            "general.notifications" to settings.notifications,
            "connection.at-start" to settings.connectAtStart,
            "general.check-updates" to settings.checkUpdates,
        ).forEach { (name, value) ->
            c.run("INSERT INTO app_setting (name, value) VALUES (?, ?) ON CONFLICT (name) DO UPDATE SET value = excluded.value", name, value.toString())
        }
    }

    /** Unknown or unreadable values fall back to their defaults. */
    private fun load(c: Connection): AppSettings {
        val stored = c.query("SELECT name, value FROM app_setting") { getString(1) to getString(2) }.toMap()
        val default = AppSettings()
        return AppSettings(
            onboardingCompleted = stored["onboarding.completed"]?.toBooleanStrictOrNull() ?: default.onboardingCompleted,
            theme = ThemeMode.entries.firstOrNull { it.name == stored["appearance.theme"] } ?: default.theme,
            reduceMotion = stored["appearance.reduce-motion"]?.toBooleanStrictOrNull() ?: default.reduceMotion,
            confirmDelete = stored["general.confirm-delete"]?.toBooleanStrictOrNull() ?: default.confirmDelete,
            showLegacyProtocols = stored["security.show-legacy"]?.toBooleanStrictOrNull() ?: default.showLegacyProtocols,
            logDetail = LogDetail.entries.firstOrNull { it.name == stored["logging.detail"] } ?: default.logDetail,
            historyRetentionDays = stored["history.retention-days"]?.toIntOrNull()
                ?.takeIf { it in AppSettings.RETENTION_CHOICES } ?: default.historyRetentionDays,
            reconnect = stored["connection.reconnect"]?.toBooleanStrictOrNull() ?: default.reconnect,
            background = stored["general.background"]?.toBooleanStrictOrNull() ?: default.background,
            notifications = stored["general.notifications"]?.toBooleanStrictOrNull() ?: default.notifications,
            connectAtStart = stored["connection.at-start"]?.toBooleanStrictOrNull() ?: default.connectAtStart,
            checkUpdates = stored["general.check-updates"]?.toBooleanStrictOrNull() ?: default.checkUpdates,
        )
    }
}
