package app.univpn.platform.macos

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** UniVPN's passwords in the Keychain, which macOS encrypts for the signed-in user. Each has an [account name][accounts] of its own. */
interface KeychainItems {
    fun read(account: String): ByteArray?

    /** Replaces an item of the same name. [label] can be read by every program of the user, so it must not be secret. */
    fun write(account: String, label: String, secret: ByteArray)

    /** Does nothing when there is no such item. */
    fun delete(account: String)
    fun accounts(): List<String>
}

/**
 * The keychain "login". The newer one, which needs no questions after an update, is only for programs that are signed with a
 * paid Apple account. macOS lets only the program that saved an item read it, and asks the user before any other program can.
 */
class LoginKeychain(private val service: String = "UniVPN") : KeychainItems {
    override fun read(account: String): ByteArray? = AppleValues().use { apple ->
        val found = apple.arena.allocate(POINTER)
        val code = FIND.int(apple.item(account, "kSecReturnData" to true), found)
        if (code == NOT_FOUND) return null
        check("Reading from the Keychain", code)
        // An item that is empty can come back as nothing at all.
        apple.read(apple.own(found.get(ValueLayout.ADDRESS, 0))) as ByteArray? ?: ByteArray(0)
    }

    override fun write(account: String, label: String, secret: ByteArray) = AppleValues().use { apple ->
        val memory = apple.arena.allocate(maxOf(1L, secret.size.toLong()))
        try {
            MemorySegment.copy(secret, 0, memory, BYTE, 0, secret.size)
            val content = arrayOf("kSecAttrLabel" to label, "kSecValueData" to apple.data(memory, secret.size))
            // Changing an item keeps what the user allowed for it. Removing it first would also lose it if saving then fails.
            val code = CHANGE.int(apple.item(account), apple.table(*content))
            check("Saving in the Keychain", if (code == NOT_FOUND) ADD.int(apple.item(account, *content), MemorySegment.NULL) else code)
        } finally {
            memory.fill(0)
        }
    }

    override fun delete(account: String) = AppleValues().use { apple ->
        val code = DELETE.int(apple.item(account))
        if (code != NOT_FOUND) check("Removing from the Keychain", code)
    }

    /** Asks only for the names, which macOS gives without a question to the user. */
    override fun accounts(): List<String> = AppleValues().use { apple ->
        val found = apple.arena.allocate(POINTER)
        val code = FIND.int(apple.item(null, "kSecReturnAttributes" to true, "kSecMatchLimit" to constant("kSecMatchLimitAll")), found)
        if (code == NOT_FOUND) return emptyList()
        check("Reading from the Keychain", code)
        val name = apple.read(constant("kSecAttrAccount"))
        (apple.read(apple.own(found.get(ValueLayout.ADDRESS, 0))) as List<*>).mapNotNull { (it as Map<*, *>)[name] as? String }
    }

    private fun AppleValues.item(account: String?, vararg more: Pair<String, Any>): MemorySegment =
        table("kSecClass" to constant("kSecClassGenericPassword"), "kSecAttrService" to service, *listOfNotNull(account?.let { "kSecAttrAccount" to it }).toTypedArray(), *more)

    private fun AppleValues.table(vararg content: Pair<String, Any>) = of(content.associate { (name, value) -> constant(name) to value })

    private fun constant(name: String) = AppleLibrary.SECURITY.constant(name)

    private fun check(what: String, code: Int) {
        if (code != 0) throw MacException(what, code)
    }

    private companion object {
        /** errSecItemNotFound */
        const val NOT_FOUND = -25300

        val FIND = AppleFunction(AppleLibrary.SECURITY, "SecItemCopyMatching", INT, POINTER, POINTER)
        val ADD = AppleFunction(AppleLibrary.SECURITY, "SecItemAdd", INT, POINTER, POINTER)
        val CHANGE = AppleFunction(AppleLibrary.SECURITY, "SecItemUpdate", INT, POINTER, POINTER)
        val DELETE = AppleFunction(AppleLibrary.SECURITY, "SecItemDelete", INT, POINTER)
    }
}
