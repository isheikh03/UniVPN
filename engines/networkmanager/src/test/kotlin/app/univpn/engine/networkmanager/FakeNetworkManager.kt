package app.univpn.engine.networkmanager

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.engine.CredentialSource
import app.univpn.engine.networkmanager.dbus.Activation
import app.univpn.engine.networkmanager.dbus.ControlApi
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.WaysOut
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Assumptions.assumeTrue

internal const val NM = "org.freedesktop.NetworkManager"
internal const val ROOT = "/org/freedesktop/NetworkManager"
internal const val ACTIVE = "$ROOT/ActiveConnection/7"
internal const val SAVED = "$ROOT/Settings/7"

/** A D-Bus daemon of its own, so the computer's own network is not involved. */
internal class PrivateBus(dir: Path) : AutoCloseable {
    private val address = "unix:path=${dir.resolve("bus")}"
    private val daemon: Process

    init {
        val binary = Path.of("/usr/bin/dbus-daemon")
        assumeTrue(Files.isExecutable(binary), "dbus-daemon is not installed")
        daemon = ProcessBuilder("$binary", "--session", "--nofork", "--nopidfile", "--address=$address", "--print-address").start()
        checkNotNull(daemon.inputStream.bufferedReader().readLine()) { "The private bus did not start" }
    }

    fun connect(): DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build()
    override fun close() = daemon.destroy()
}

internal class FakeNetworkManager(val privateBus: PrivateBus, private val section: String = "vpn", private val script: FakeNetworkManager.() -> Unit = {}) : AutoCloseable {
    val bus = privateBus.connect()
    val calls = CopyOnWriteArrayList<String>()
    @Volatile var agent: String? = null
    @Volatile var refusal: DBusExecutionException? = null
    lateinit var settings: NmSettings
    lateinit var files: Map<String, String>

    init {
        bus.exportObject(ROOT, object : ControlApi.Manager {
            override fun getObjectPath() = ROOT
            override fun AddAndActivateConnection2(
                connection: NmSettings, device: DBusPath, specificObject: DBusPath, options: Map<String, Variant<*>>,
            ): Activation<DBusPath, DBusPath, Map<String, Variant<*>>> {
                refusal?.let { throw it }
                settings = connection
                val data = Values.plain(connection["vpn"]?.get("data")) as? Map<*, *> ?: emptyMap<String, String>()
                files = listOf("ca", "key").mapNotNull { k -> (data[k] as? String)?.let { k to Files.readString(Path.of(it)) } }.toMap()
                calls += "activate ${options.entries.joinToString { "${it.key}=${it.value.value}" }}"
                thread { script() }
                return Activation(DBusPath(SAVED), DBusPath(ACTIVE), emptyMap())
            }

            override fun DeactivateConnection(active: DBusPath) {
                calls += "deactivate"
                if (section == "vpn") vpn(7, 2) else plain(4, 2)
            }
        })
        bus.exportObject("$ROOT/AgentManager", object : ControlApi.AgentManager {
            override fun getObjectPath() = "$ROOT/AgentManager"
            override fun RegisterWithCapabilities(identifier: String, capabilities: UInt32) { agent = DBusConnection.getCallInfo().source }
            override fun Unregister() { calls += "unregister" }
        })
        bus.exportObject(SAVED, object : ControlApi.Connection {
            override fun getObjectPath() = SAVED
            override fun GetSettings() = settings
            override fun Delete() { calls += "delete" }
        })
        bus.exportObject(ACTIVE, object : Properties {
            override fun getObjectPath() = ACTIVE
            @Suppress("UNCHECKED_CAST")
            override fun <A : Any?> Get(owner: String, name: String): A = when (name) {
                "State" -> UInt32(2)
                else -> DBusPath("/")
            } as A
            override fun <A : Any?> Set(owner: String, name: String, value: A) = Unit
            override fun GetAll(owner: String): Map<String, Variant<*>> = emptyMap()
        })
        bus.requestBusName(NM)
    }

    fun vpn(state: Long, reason: Long = 1) = bus.sendMessage(TestSignals.VpnStateChanged(ACTIVE, UInt32(state), UInt32(reason)))

    /** The state of a connection that is not run by a VPN plugin. */
    fun plain(state: Long, reason: Long = 0) = bus.sendMessage(TestSignals.Active.StateChanged(ACTIVE, UInt32(state), UInt32(reason)))

    fun askAgent(uuid: String = Values.plain(settings.getValue("connection")["uuid"]) as String, hints: List<String> = emptyList()): Map<*, *> {
        val connection: NmSettings = mapOf("connection" to mapOf("uuid" to Variant(uuid)))
        val reply = bus.getRemoteObject(agent, "$ROOT/SecretAgent", ControlApi.SecretAgent::class.java)
            .GetSecrets(connection, DBusPath(SAVED), section, hints, UInt32(1))
        val answer = Values.plain(reply.getValue(section)) as Map<*, *>
        return if (section == "vpn") answer["secrets"] as Map<*, *> else answer
    }

    override fun close() = bus.close()
}

internal class Credentials(val saved: Map<SecretName, String>, override val rejected: Boolean = false, val answer: (CredentialPrompt) -> Map<SecretName, SecretValue>? = { null }) : CredentialSource {
    val prompts = CopyOnWriteArrayList<CredentialPrompt>()
    override suspend fun stored(name: SecretName) = saved[name]?.let(SecretValue::of)
    override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? { prompts += prompt; return answer(prompt) }
}

internal val testProbe = object : PlatformProbe {
    override fun platformInfo() = PlatformInfo("Test", null, "x", null)
    override suspend fun checks() = emptyList<SystemCheck>()
    override suspend fun vpnSupport() = emptyList<SystemCheck>()
    override suspend fun waysOut() = WaysOut(null, null)
}
