package app.univpn.persistence

import app.univpn.application.ports.DatabaseInfo
import app.univpn.application.ports.DatabaseMaintenance
import app.univpn.application.ports.StorageException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteOpenMode
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The embedded database: one connection, used by one coroutine at a time.
 * Create it with [open], which also creates or upgrades the schema.
 */
class Database private constructor(
    private val file: Path,
    private val clock: Clock,
    private var connection: Connection,
) : DatabaseMaintenance, AutoCloseable {
    private val lock = Mutex()
    private val revision = MutableStateFlow(0L)

    internal suspend fun <T> read(block: (Connection) -> T): T = access(block)

    internal suspend fun <T> write(block: (Connection) -> T): T {
        val result = access { c ->
            c.autoCommit = false
            try {
                block(c).also { c.commit() }
            } catch (e: Throwable) {
                c.rollback()
                throw e
            } finally {
                c.autoCommit = true
            }
        }
        revision.update { it + 1 }
        return result
    }

    /** Re-runs [query] after every committed write and emits when the result changed. */
    internal fun <T> observe(query: (Connection) -> T): Flow<T> = revision.map { read(query) }.distinctUntilChanged()

    private suspend fun <T> access(block: (Connection) -> T): T = exclusively {
        try {
            block(connection)
        } catch (e: SQLException) {
            throw StorageException("UniVPN could not read or write its data. Check that your disk is not full.", e)
        }
    }

    /**
     * Takes and releases the lock on a background thread. If the caller's thread had to release it,
     * [close] would wait forever when called on that same thread.
     */
    private suspend fun <T> exclusively(block: () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureActive() // whoever closes the database cancels its users first
            block()
        }
    }

    override suspend fun info(): DatabaseInfo = read { c ->
        DatabaseInfo(file, schemaVersion(c) ?: "unknown", Files.size(file))
    }

    override suspend fun checkIntegrity(): List<String> = read(::integrityProblems)

    override suspend fun backupTo(target: Path) = read { c ->
        try {
            snapshot(c, target)
        } catch (e: IOException) {
            throw StorageException("The backup could not be written to that location.", e)
        }
    }

    override suspend fun restoreFrom(source: Path): Path {
        val safetyCopy = exclusively {
            verifyBackup(source)
            val folder = Files.createDirectories(file.resolveSibling(BACKUP_FOLDER))
            val incoming = folder.resolve("incoming.db")
            val safety = folder.resolve("before-restore-${stamp(clock)}.db")
            try {
                Files.copy(source, incoming, StandardCopyOption.REPLACE_EXISTING)
                restrict(incoming)
                snapshot(connection, safety)
                connection.close()
                try {
                    replaceWith(incoming)
                    connection = connect(file, clock)
                } catch (e: Exception) {
                    log.error("Restore failed, returning to the previous data", e)
                    Files.copy(safety, incoming, StandardCopyOption.REPLACE_EXISTING)
                    replaceWith(incoming)
                    connection = connect(file, clock)
                    throw StorageException("The backup could not be restored. Your previous data is unchanged.", e)
                }
            } catch (e: IOException) {
                throw StorageException("The backup could not be read. Your data is unchanged.", e)
            } catch (e: SQLException) {
                throw StorageException("The backup could not be restored.", e)
            } finally {
                Files.deleteIfExists(incoming)
            }
            safety
        }
        revision.update { it + 1 }
        return safetyCopy
    }

    /** Lets the operation in progress finish first: closing underneath it would make it fail. */
    override fun close() = runBlocking { lock.withLock { connection.close() } }

    private fun replaceWith(incoming: Path) {
        removeSidecars(file)
        try {
            Files.move(incoming, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(incoming, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Database::class.java)
        private const val MIGRATIONS = "classpath:app/univpn/persistence/migration"
        private const val BACKUP_FOLDER = "backups"

        /** Newest schema this build understands. Raise it together with every new migration. */
        const val SUPPORTED_SCHEMA = 1

        /** @throws StorageException with a message for the user when the data cannot be opened. */
        fun open(file: Path, clock: Clock = Clock.systemUTC()): Database = try {
            Files.createDirectories(file.toAbsolutePath().parent)
            Database(file, clock, connect(file, clock))
        } catch (e: SQLException) {
            throw StorageException("The UniVPN database is damaged or can't be opened.", e)
        } catch (e: FlywayException) {
            throw StorageException("The UniVPN database could not be upgraded.", e)
        } catch (e: IOException) {
            throw StorageException("UniVPN can't write to its data folder.", e)
        }

        /** Moves a damaged database out of the way without deleting it, and returns its new location. */
        fun setAside(file: Path, clock: Clock = Clock.systemUTC()): Path {
            val target = file.resolveSibling("damaged-${stamp(clock)}.db")
            Files.move(file, target)
            for (suffix in listOf("-wal", "-shm")) {
                val sidecar = file.resolveSibling("${file.fileName}$suffix")
                if (Files.exists(sidecar)) Files.move(sidecar, target.resolveSibling("${target.fileName}$suffix"))
            }
            return target
        }

        private fun connect(file: Path, clock: Clock): Connection {
            val isNew = !Files.exists(file) || Files.size(file) == 0L
            if (isNew && !Files.exists(file)) Files.createFile(file)
            restrict(file)
            if (!isNew) prepareUpgrade(file, clock)
            Flyway.configure()
                .dataSource("jdbc:sqlite:$file", null, null)
                .locations(MIGRATIONS)
                .validateMigrationNaming(true)
                .cleanDisabled(true)
                .load().migrate()
            val connection = config().createConnection("jdbc:sqlite:$file")
            connection.createStatement().use { it.execute("PRAGMA journal_mode = WAL") }
            return connection
        }

        private fun prepareUpgrade(file: Path, clock: Clock) {
            config().createConnection("jdbc:sqlite:$file").use { c ->
                val problems = integrityProblems(c)
                if (problems.isNotEmpty()) throw SQLException("Integrity check failed: ${problems.first()}")
                val version = schemaVersion(c)?.toIntOrNull() ?: return
                if (version > SUPPORTED_SCHEMA) {
                    throw StorageException("This data was saved by a newer version of UniVPN. Update UniVPN to open it.")
                }
                if (version < SUPPORTED_SCHEMA) {
                    val folder = Files.createDirectories(file.resolveSibling(BACKUP_FOLDER))
                    snapshot(c, folder.resolve("before-upgrade-v$version-${stamp(clock)}.db"))
                }
            }
        }

        private fun verifyBackup(source: Path) {
            if (!Files.isRegularFile(source)) throw StorageException("The backup file could not be found.")
            val version = try {
                config().apply { setReadOnly(true); setOpenMode(SQLiteOpenMode.READONLY) }
                    .createConnection("jdbc:sqlite:${source.toAbsolutePath()}").use { c ->
                        if (integrityProblems(c).isNotEmpty()) throw StorageException("This backup is damaged and can't be restored.")
                        schemaVersion(c)?.toIntOrNull()
                    }
            } catch (e: SQLException) {
                throw StorageException("This file is not a UniVPN backup.", e)
            } ?: throw StorageException("This file is not a UniVPN backup.")
            if (version > SUPPORTED_SCHEMA) {
                throw StorageException("This backup was made by a newer version of UniVPN. Update UniVPN to restore it.")
            }
        }

        private fun config() = SQLiteConfig().apply {
            enforceForeignKeys(true)
            setBusyTimeout(5_000)
        }

        private fun integrityProblems(c: Connection): List<String> = buildList {
            c.query("PRAGMA integrity_check") { getString(1) }.filterTo(this) { it != "ok" }
            c.query("PRAGMA foreign_key_check") { "Broken reference in ${getString(1)}" }.forEach(::add)
        }

        private fun schemaVersion(c: Connection): String? {
            val hasHistory = c.query("SELECT 1 FROM sqlite_master WHERE name = 'flyway_schema_history'") { 1 }.isNotEmpty()
            if (!hasHistory) return null
            return c.query(
                "SELECT version FROM flyway_schema_history WHERE success = 1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1",
            ) { getString(1) }.firstOrNull()
        }

        /** Writes a consistent copy, including changes still in the write-ahead log. */
        private fun snapshot(c: Connection, target: Path) {
            Files.createDirectories(target.toAbsolutePath().parent)
            val partial = target.resolveSibling("${target.fileName}.part")
            Files.deleteIfExists(partial)
            try {
                c.run("VACUUM INTO ?", partial.toAbsolutePath().toString())
                restrict(partial)
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(partial)
            }
        }

        private fun removeSidecars(file: Path) =
            listOf("-wal", "-shm").forEach { Files.deleteIfExists(file.resolveSibling("${file.fileName}$it")) }

        private fun restrict(file: Path) {
            if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
            }
        }

        private fun stamp(clock: Clock): String =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC).format(clock.instant())
    }
}
