package app.univpn.application

import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.SettingsRepository
import app.univpn.application.ports.StorageException
import app.univpn.domain.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

class SettingsService(
    private val settings: SettingsRepository,
    private val history: HistoryRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val writes = Mutex()

    fun observe(): Flow<AppSettings> = settings.observe()

    /** Defaults when the database cannot be read, so a storage fault never decides a connection. */
    suspend fun current(): AppSettings = try {
        settings.get()
    } catch (e: StorageException) {
        log.warn("Could not read settings", e)
        AppSettings()
    }

    suspend fun update(transform: (AppSettings) -> AppSettings): Outcome<AppSettings> = writes.withLock {
        try {
            val before = settings.get()
            val after = transform(before)
            settings.save(after)
            if (after.historyRetentionDays != before.historyRetentionDays) pruneHistory(after)
            Outcome.Ok(after)
        } catch (e: StorageException) {
            log.error("Could not save settings", e)
            Outcome.Failed(AppError.Storage(e.message))
        }
    }

    suspend fun pruneHistory() = pruneHistory(settings.get())

    private suspend fun pruneHistory(current: AppSettings) {
        history.deleteStartedBefore(clock.instant().minus(Duration.ofDays(current.historyRetentionDays.toLong())))
    }
}
