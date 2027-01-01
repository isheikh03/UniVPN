package app.univpn.persistence

import app.univpn.application.ports.StorageException
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.GroupId
import app.univpn.domain.HistoryEntry
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.ThemeMode
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.OS

class DatabaseTest {
    @TempDir
    lateinit var dir: Path
    private val opened = mutableListOf<Database>()
    private val file get() = dir.resolve("data/univpn.db")
    private fun open(path: Path = file) = Database.open(path).also(opened::add)

    @AfterTest
    fun close() = opened.forEach(Database::close)

    private fun profile(name: String, default: Boolean = false, group: GroupId? = null) = VpnProfile(
        ProfileId.new(), name, VpnProtocol.SSTP, ServerAddress("vpn.example.com", 443), "sam", group, false, default,
        mapOf("a" to "1", "b" to "2"), "client\n", setOf(SecretName.PASSWORD), Instant.ofEpochMilli(1), Instant.ofEpochMilli(2), null,
    )

    @Test
    fun `creates itself, keeps data and is private to the user`() = runTest {
        val saved = profile("Office")
        open().let { SqliteProfileRepository(it).save(saved); it.close() }
        assertEquals(saved, SqliteProfileRepository(open()).find(saved.id))
        if (OS.current() == OS.LINUX) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    /** What happens on quit: the interface thread closes the database while a query it started is still running. */
    @Test
    @Timeout(20)
    fun `closing waits for the operation in progress, even on the thread that started it`() {
        val db = open()
        val running = CountDownLatch(1)
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ui ->
            val result = CoroutineScope(ui).async {
                db.read { c ->
                    running.countDown()
                    Thread.sleep(300)
                    c.query("SELECT 7") { getInt(1) }.single()
                }
            }
            running.await()
            runBlocking {
                withContext(ui) { db.close() }
                assertEquals(7, result.await())
            }
        }
    }

    @Test
    fun `only one profile is the default`() = runTest {
        val repo = SqliteProfileRepository(open())
        val a = profile("A", default = true)
        val b = profile("B", default = true)
        repo.save(a)
        repo.save(b)
        assertEquals(listOf(b.id), repo.all().filter { it.isDefault }.map { it.id })
    }

    @Test
    fun `deleting a group keeps its profiles, deleting a profile keeps its history`() = runTest {
        val db = open()
        val groups = SqliteGroupRepository(db)
        val repo = SqliteProfileRepository(db)
        val history = SqliteHistoryRepository(db)
        val group = ProfileGroup(GroupId.new(), "Work")
        groups.save(group)
        val p = profile("Office", group = group.id)
        repo.save(p)
        val entry = HistoryEntry("h1", p.id, p.name, p.protocol, "vpn", Instant.ofEpochMilli(5_000), null, ConnectionOutcome.IN_PROGRESS, null, 0, 0)
        history.save(entry)
        history.addEvent(ConnectionEvent("h1", Instant.ofEpochMilli(5_001), ConnectionPhase.VALIDATING, "Checking"))
        groups.delete(group.id)
        assertEquals(null, repo.find(p.id)?.groupId)
        repo.delete(p.id)
        assertEquals(entry.copy(profileId = null), history.observeRecent(10).first().single())
        assertEquals(1, history.events("h1").size)
        assertEquals(1, history.deleteStartedBefore(Instant.ofEpochMilli(6_000)))
        assertTrue(history.events("h1").isEmpty())
        assertTrue(db.checkIntegrity().isEmpty())
    }

    @Test
    fun `settings survive and bad values fall back`() = runTest {
        val db = open()
        val repo = SqliteSettingsRepository(db)
        assertEquals(AppSettings(), repo.get())
        val changed = AppSettings(true, ThemeMode.DARK, true, false, true, checkUpdates = false, historyRetentionDays = 30)
        repo.save(changed)
        assertEquals(changed, repo.get())
        db.write { it.run("UPDATE app_setting SET value = 'nonsense'") }
        assertEquals(AppSettings(), repo.get())
    }

    @Test
    fun `the schema refuses private keys`() = runTest {
        val repo = SqliteProfileRepository(open())
        assertFailsWith<StorageException> { repo.save(profile("X").copy(config = "-----BEGIN PRIVATE KEY-----\nabc")) }
        assertTrue(repo.all().isEmpty(), "The failed write is rolled back")
    }

    @Test
    fun `backup and restore round trip, with a safety copy`() = runTest {
        val db = open()
        val repo = SqliteProfileRepository(db)
        val before = profile("Before")
        repo.save(before)
        val backup = dir.resolve("backup.db")
        db.backupTo(backup)
        repo.save(profile("After"))
        val safety = db.restoreFrom(backup)
        assertEquals(listOf(before), repo.all())
        assertEquals(listOf(before), repo.observeAll().first())
        assertEquals(2, SqliteProfileRepository(open(safety)).all().size)
    }

    @Test
    fun `restore rejects foreign, damaged and newer files without touching data`() = runTest {
        val db = open()
        val repo = SqliteProfileRepository(db)
        repo.save(profile("Mine"))
        val text = dir.resolve("notes.db").also { Files.writeString(it, "not a database, just some text that is long enough") }
        val foreign = dir.resolve("foreign.db")
        DriverManager.getConnection("jdbc:sqlite:$foreign").use { it.createStatement().execute("CREATE TABLE x (y)") }
        val newer = dir.resolve("newer.db")
        db.backupTo(newer)
        DriverManager.getConnection("jdbc:sqlite:$newer").use { it.createStatement().execute("UPDATE flyway_schema_history SET version = '99'") }
        for (source in listOf(text, foreign, newer, dir.resolve("absent.db"))) {
            assertFailsWith<StorageException>("$source") { db.restoreFrom(source) }
        }
        assertEquals(listOf("Mine"), repo.all().map { it.name })
    }

    @Test
    fun `a damaged database is reported and can be set aside`() = runTest {
        Files.createDirectories(file.parent)
        Files.writeString(file, "this is definitely not a sqlite database file at all")
        assertFailsWith<StorageException> { Database.open(file) }
        val kept = Database.setAside(file)
        assertTrue(Files.exists(kept))
        assertTrue(SqliteProfileRepository(open()).all().isEmpty())
    }

    @Test
    fun `data from a newer version is left alone`() {
        open().close()
        DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().execute("UPDATE flyway_schema_history SET version = '99'") }
        assertTrue("newer version" in assertFailsWith<StorageException> { Database.open(file) }.message)
    }
}
