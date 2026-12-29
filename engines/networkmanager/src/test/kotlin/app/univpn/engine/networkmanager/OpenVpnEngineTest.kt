package app.univpn.engine.networkmanager

import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.engine.networkmanager.dbus.ControlApi
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.freedesktop.NetworkManager.ConnectionNotActive
import org.freedesktop.NetworkManager.PermissionDenied
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.io.TempDir

/** Talks real D-Bus to a stand-in NetworkManager on a private bus. The computer's own network is not involved. */
class OpenVpnEngineTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var bus: PrivateBus

    @BeforeTest
    fun startBus() {
        bus = PrivateBus(dir)
    }

    @AfterTest
    fun stopBus() {
        if (::bus.isInitialized) bus.close()
    }

    private fun manager(script: FakeNetworkManager.() -> Unit = {}) = FakeNetworkManager(bus, script = script)

    private val key = SecretName.openVpn("key")
    private val config = "client\ndev tun\nremote vpn.example.com 1194\nremote-cert-tls server\nauth-user-pass\n<ca>\nPUBLIC\n</ca>\n<cert>\nMINE\n</cert>\n"
    private val credentials = Credentials(mapOf(key to "PRIVATE", SecretName.PASSWORD to "right"))
    private fun profile() = VpnProfile(
        ProfileId("p1"), "Office", VpnProtocol.OPENVPN, null, "sam", null, false, false,
        mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY), config, setOf(key, SecretName.PASSWORD), Instant.EPOCH, Instant.EPOCH, null,
    )

    private fun engine() = OpenVpnEngine(testProbe, bus::connect, dir)
    private fun runtimeFiles() = dir.resolve("univpn").let { f -> if (Files.exists(f)) Files.walk(f).use { s -> s.filter(Files::isRegularFile).count() } else 0 }

    private fun collect(source: CredentialSource = credentials): List<EngineEvent> = runBlocking {
        val events = mutableListOf<EngineEvent>()
        withTimeout(20.seconds) { engine().connect(profile(), source).collect { events += it } }
        events
    }

    @Test
    fun `connects with private temporary settings and removes everything on disconnect`() {
        var secrets: Map<*, *>? = null
        manager { secrets = askAgent(); vpn(3); vpn(4); vpn(5) }.use { manager ->
            runBlocking {
                val events = Channel<EngineEvent>(Channel.UNLIMITED)
                val job = launch { engine().connect(profile(), credentials).collect(events::send) }
                withTimeout(15.seconds) {
                    while (events.receive() !is EngineEvent.Connected) { /* progress */ }
                    assertEquals(0, runtimeFiles(), "Keys are deleted as soon as the tunnel is up")
                    assertIs<EngineEvent.Traffic>(events.receive())
                    job.cancelAndJoin()
                }
            }
            assertEquals(mapOf("password" to "right"), secrets)
            assertEquals(mapOf("ca" to "PUBLIC\n", "key" to "PRIVATE\n"), manager.files)
            assertEquals(listOf("activate persist=volatile, bind-activation=dbus-client", "deactivate", "delete", "unregister"), manager.calls.toList())
            val connection = manager.settings.getValue("connection").mapValues { Values.plain(it.value) }
            assertEquals(listOf("user:${System.getProperty("user.name")}:"), connection["permissions"])
            assertEquals(false, connection["autoconnect"])
            assertEquals(true, Values.plain(manager.settings.getValue("ipv4")["never-default"]))
            assertTrue(isOwn(manager.settings))
            assertFalse("right" in Values.plain(manager.settings.values.flatMap { it.values }).toString(), "The password is only given on request")
        }
    }

    @Test
    fun `a refused password is reported instead of being sent again`() {
        var second: Throwable? = null
        manager {
            askAgent()
            vpn(3)
            Thread.sleep(200)
            second = runCatching { askAgent() }.exceptionOrNull()
        }.use { manager ->
            val ended = assertIs<EngineEvent.Ended>(collect().last())
            assertEquals(EndReason.AUTHENTICATION, ended.reason)
            assertTrue(ended.canAskAgain)
            assertEquals("UserCanceled", second?.javaClass?.simpleName)
            assertTrue("deactivate" in manager.calls)
            assertEquals(0, runtimeFiles())
        }
        val rejected = Credentials(credentials.saved, rejected = true)
        manager().use { assertEquals(EndReason.CANCELLED, assertIs<EngineEvent.Ended>(collect(rejected).last()).reason) }
        assertTrue(rejected.prompts.single().rejected)
    }

    @Test
    fun `secrets go only to NetworkManager and only for this connection`() {
        val refusals = CopyOnWriteArrayList<String?>()
        manager {
            refusals += runCatching { askAgent(uuid = "someone-else") }.exceptionOrNull()?.javaClass?.simpleName
            privateBus.connect().use { stranger ->
                val uuid = Values.plain(settings.getValue("connection")["uuid"]) as String
                refusals += assertFailsWith<DBusExecutionException> {
                    stranger.getRemoteObject(agent, "$ROOT/SecretAgent", ControlApi.SecretAgent::class.java)
                        .GetSecrets(mapOf("connection" to mapOf("uuid" to Variant(uuid))), DBusPath(SAVED), "vpn", emptyList(), UInt32(1))
                }.javaClass.simpleName
            }
            vpn(6, 9)
        }.use { collect() }
        assertEquals(listOf<String?>("NoSecrets", "NoSecrets"), refusals.toList())
    }

    @Test
    fun `a challenge from the server is shown and answered`() {
        val mfa = Credentials(credentials.saved) { prompt -> mapOf(prompt.fields.single().name to SecretValue.of("123456")) }
        var reply: Map<*, *>? = null
        manager {
            askAgent()
            vpn(3)
            reply = askAgent(hints = listOf("x-dynamic-challenge:challenge-response", "x-vpn-message:Enter the code from your phone"))
            vpn(6, 6)
        }.use { collect(mfa) }
        assertEquals(mapOf("challenge-response" to "123456"), reply)
        assertEquals("Enter the code from your phone", mfa.prompts.single().message)
    }

    @Test
    fun `refusals and a missing service are explained`() {
        fun reasonWhen(error: DBusExecutionException) = manager().use { it.refusal = error; assertIs<EngineEvent.Ended>(collect().last()).reason }
        assertEquals(EndReason.PERMISSION, reasonWhen(PermissionDenied("no")))
        assertEquals(EndReason.UNREACHABLE, reasonWhen(ConnectionNotActive("no source")))
        assertEquals(EndReason.CONFIGURATION, reasonWhen(DBusExecutionException("bad property")))
        assertEquals(EndReason.SYSTEM, assertIs<EngineEvent.Ended>(collect().last()).reason)
        assertEquals(0, runtimeFiles())
    }

    @Test
    fun `losing NetworkManager or being turned off elsewhere ends the session`() {
        manager { askAgent(); vpn(3); vpn(5); Thread.sleep(300); vpn(7, 2) }.use {
            assertEquals(EndReason.STOPPED_OUTSIDE, assertIs<EngineEvent.Ended>(collect().last()).reason)
            assertFalse("deactivate" in it.calls)
        }
        val stopped = manager { askAgent(); vpn(3); vpn(5); Thread.sleep(300); close() }
        assertEquals(EndReason.LOST, assertIs<EngineEvent.Ended>(collect().last()).reason)
        stopped.close()
    }
}
