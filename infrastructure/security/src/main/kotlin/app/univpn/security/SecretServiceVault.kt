package app.univpn.security

import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.VaultException
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.security.dbus.SecretServiceApi
import app.univpn.security.dbus.SecretStruct
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.AddressResolvingException
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Stores credentials in the desktop keyring (GNOME Keyring, KWallet, KeePassXC) through the Secret Service API. */
class SecretServiceVault : SecretVault {
    private val lock = Mutex()

    override suspend fun status(): VaultStatus = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                connect().use { bus ->
                    val daemon = bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
                    if (!daemon.NameHasOwner(SERVICE) && SERVICE !in daemon.ListActivatableNames()) return@withContext NOT_RUNNING
                    val collection = defaultCollection(bus) ?: return@withContext NO_KEYRING
                    if (isLocked(bus, collection)) VaultStatus.Locked(PROVIDER) else VaultStatus.Ready(PROVIDER)
                }
            } catch (_: DBusException) {
                NOT_RUNNING
            } catch (_: DBusExecutionException) {
                NOT_RUNNING
            }
        }
    }

    override suspend fun put(profile: ProfileId, name: SecretName, value: SecretValue, label: String) = session { s ->
        val plain = value.use(::encodeUtf8)
        val (iv, encrypted) = try { s.cipher.encrypt(plain) } finally { plain.fill(0) }
        val properties = mapOf<String, Variant<*>>(
            "org.freedesktop.Secret.Item.Label" to Variant(label),
            "org.freedesktop.Secret.Item.Attributes" to Variant(attributes(profile, name), "a{ss}"),
        )
        val created = s.collection.CreateItem(properties, SecretStruct(s.path, iv.asList(), encrypted.asList(), "text/plain; charset=utf8"), true)
        if (created.second.path != NO_PROMPT) prompt(s.bus, created.second)
    }

    override suspend fun get(profile: ProfileId, name: SecretName): SecretValue? = session { s ->
        val item = s.collection.SearchItems(attributes(profile, name)).firstOrNull() ?: return@session null
        val secret = s.bus.getRemoteObject(SERVICE, item.path, SecretServiceApi.Item::class.java).GetSecret(s.path)
        val plain = s.cipher.decrypt(secret.parameters.toByteArray(), secret.value.toByteArray())
        try {
            val chars = Charsets.UTF_8.decode(ByteBuffer.wrap(plain))
            CharArray(chars.remaining()).let { copy ->
                chars.get(copy)
                SecretValue.of(copy).also { copy.fill('\u0000'); chars.array().fill('\u0000') }
            }
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun names(profile: ProfileId): Set<SecretName> = session { s ->
        s.collection.SearchItems(attributes(profile, null)).mapNotNull { item ->
            val properties = s.bus.getRemoteObject(SERVICE, item.path, Properties::class.java)
            val found = properties.Get<Any>("org.freedesktop.Secret.Item", "Attributes").unwrap() as? Map<*, *>
            (found?.get(ATTRIBUTE_NAME) as? String)?.let(::SecretName)
        }.toSet()
    }

    override suspend fun delete(profile: ProfileId, name: SecretName) = remove(attributes(profile, name))
    override suspend fun deleteAll(profile: ProfileId) = remove(attributes(profile, null))

    private suspend fun remove(attributes: Map<String, String>) = session { s ->
        s.collection.SearchItems(attributes).forEach { item ->
            val pending = s.bus.getRemoteObject(SERVICE, item.path, SecretServiceApi.Item::class.java).Delete()
            if (pending.path != NO_PROMPT) prompt(s.bus, pending)
        }
    }

    private class OpenSession(
        val bus: DBusConnection,
        val collection: SecretServiceApi.Collection,
        val path: DBusPath,
        val cipher: SessionCipher,
    )

    /** Opens an encrypted session, unlocking the keyring with the user's consent when needed. */
    private suspend fun <T> session(block: (OpenSession) -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                connect().use { bus ->
                    val service = bus.getRemoteObject(SERVICE, ROOT, SecretServiceApi.Service::class.java)
                    val collection = defaultCollection(bus) ?: throw VaultException(NO_KEYRING.reason)
                    if (isLocked(bus, collection)) {
                        val result = service.Unlock(listOf(collection))
                        if (result.second.path != NO_PROMPT) prompt(bus, result.second)
                        if (isLocked(bus, collection)) throw VaultException("The keyring is still locked. Unlock it and try again.")
                    }
                    val cipher = SessionCipher()
                    val opened = service.OpenSession(ALGORITHM, Variant(cipher.publicKey))
                    cipher.agree(opened.first.unwrap().asBytes())
                    val remote = bus.getRemoteObject(SERVICE, collection.path, SecretServiceApi.Collection::class.java)
                    try {
                        block(OpenSession(bus, remote, opened.second, cipher))
                    } finally {
                        closeSession(bus, opened.second)
                    }
                }
            } catch (e: DBusException) {
                throw VaultException("The system keyring did not respond. Your credentials were not changed.", e)
            } catch (e: DBusExecutionException) {
                throw VaultException("The system keyring refused the request.", e)
            } catch (e: GeneralSecurityException) {
                throw VaultException("The system keyring returned data that could not be read.", e)
            }
        }
    }

    private fun closeSession(bus: DBusConnection, path: DBusPath) = try {
        bus.getRemoteObject(SERVICE, path.path, SecretServiceApi.Session::class.java).Close()
    } catch (_: DBusExecutionException) {
        // The keyring drops the session anyway when this connection closes.
    }

    private fun prompt(bus: DBusConnection, path: DBusPath) {
        val answered = CompletableFuture<Boolean>()
        val handler = DBusSigHandler<SecretServiceApi.Prompt.Completed> { if (it.path == path.path) answered.complete(!it.dismissed) }
        bus.addSigHandler(SecretServiceApi.Prompt.Completed::class.java, handler).use {
            bus.getRemoteObject(SERVICE, path.path, SecretServiceApi.Prompt::class.java).Prompt("")
            val accepted = try {
                answered.get(PROMPT_MINUTES, TimeUnit.MINUTES)
            } catch (_: TimeoutException) {
                throw VaultException("The keyring request timed out. Try again.")
            }
            if (!accepted) throw VaultException("The keyring request was cancelled, so nothing was saved.")
        }
    }

    private fun defaultCollection(bus: DBusConnection): DBusPath? =
        bus.getRemoteObject(SERVICE, ROOT, SecretServiceApi.Service::class.java).ReadAlias("default").takeIf { it.path != NO_PROMPT }

    private fun isLocked(bus: DBusConnection, collection: DBusPath): Boolean =
        bus.getRemoteObject(SERVICE, collection.path, Properties::class.java)
            .Get<Any>("org.freedesktop.Secret.Collection", "Locked").unwrap() as Boolean

    private fun connect(): DBusConnection = try {
        DBusConnectionBuilder.forSessionBus().withShared(false).transportConfig().withTimeout(500).back().build()
    } catch (e: AddressResolvingException) {
        throw DBusException(e.message, e) // There is no desktop session at all.
    }

    private fun attributes(profile: ProfileId, name: SecretName?) = buildMap {
        put("application", "univpn")
        put("profile", profile.value)
        if (name != null) put(ATTRIBUTE_NAME, name.value)
    }

    private fun encodeUtf8(chars: CharArray): ByteArray {
        val buffer = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
        return ByteArray(buffer.remaining()).also { buffer.get(it); buffer.array().fill(0) }
    }

    private fun Any?.unwrap(): Any? = if (this is Variant<*>) value.unwrap() else this

    private fun Any?.asBytes(): ByteArray = when (this) {
        is ByteArray -> this
        is List<*> -> ByteArray(size) { this[it] as Byte }
        else -> throw VaultException("The system keyring returned data that could not be read.")
    }

    private companion object {
        const val SERVICE = "org.freedesktop.secrets"
        const val ROOT = "/org/freedesktop/secrets"
        const val NO_PROMPT = "/"
        const val ALGORITHM = "dh-ietf1024-sha256-aes128-cbc-pkcs7"
        const val ATTRIBUTE_NAME = "secret"
        const val PROMPT_MINUTES = 2L
        const val PROVIDER = "System keyring"
        val NOT_RUNNING = VaultStatus.Unavailable(
            "No system keyring was found.",
            "Install GNOME Keyring, KWallet or KeePassXC, then sign out and back in. UniVPN never saves credentials without one.",
        )
        val NO_KEYRING = VaultStatus.Unavailable(
            "The system keyring has no default keyring.",
            "Open \"Passwords and Keys\" (or your keyring app), create a keyring and set it as default.",
        )
    }
}
