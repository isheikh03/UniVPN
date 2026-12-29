package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** Named entries of the Windows Credential Manager, encrypted by Windows for the signed-in user. */
interface CredentialEntries {
    /** [note] can be read by every program of the user, so it must not be secret. */
    class Entry(val note: String?, val secret: ByteArray)

    fun read(name: String): Entry?

    /** Replaces an entry of the same name. [secret] has at most [LIMIT] bytes. */
    fun write(name: String, user: String, note: String, secret: ByteArray)

    /** Does nothing when there is no such entry. */
    fun delete(name: String)
    fun names(prefix: String): List<String>

    companion object {
        const val LIMIT = 5 * 512
    }
}

class WindowsCredentials : CredentialEntries {
    override fun read(name: String): CredentialEntries.Entry? = Arena.ofConfined().use { arena ->
        val found = arena.allocate(POINTER)
        val answer = READ(arena.wide(name), GENERIC, 0, found)
        if (answer.value == 0) return if (answer.lastError == NOT_FOUND) null else throw WindowsException("Reading a credential", answer.lastError)
        val entry = found.pointer(0).reinterpret(SIZE)
        try {
            val secret = entry.pointer(SECRET).reinterpret(entry.int(SECRET_SIZE).toLong())
            CredentialEntries.Entry(entry.pointer(NOTE).wideText(), secret.toArray(ValueLayout.JAVA_BYTE)).also { secret.fill(0) }
        } finally {
            FREE(entry)
        }
    }

    override fun write(name: String, user: String, note: String, secret: ByteArray) = Arena.ofConfined().use { arena ->
        require(secret.size <= CredentialEntries.LIMIT) { "Too long for one entry" }
        val data = arena.allocate(maxOf(1L, secret.size.toLong()))
        MemorySegment.copy(secret, 0, data, ValueLayout.JAVA_BYTE, 0, secret.size)
        val entry = arena.allocate(SIZE, 8)
        entry.set(INT, KIND, GENERIC)
        entry.set(ValueLayout.ADDRESS, NAME, arena.wide(name))
        entry.set(ValueLayout.ADDRESS, NOTE, arena.wide(note))
        entry.set(INT, SECRET_SIZE, secret.size)
        entry.set(ValueLayout.ADDRESS, SECRET, data)
        entry.set(INT, KEEP, ON_THIS_COMPUTER)
        entry.set(ValueLayout.ADDRESS, USER, arena.wide(user))
        try {
            val answer = WRITE(entry, 0)
            if (answer.value == 0) throw WindowsException("Saving a credential", answer.lastError)
        } finally {
            data.fill(0)
        }
    }

    override fun delete(name: String) = Arena.ofConfined().use { arena ->
        val answer = DELETE(arena.wide(name), GENERIC, 0)
        if (answer.value == 0 && answer.lastError != NOT_FOUND) throw WindowsException("Removing a credential", answer.lastError)
    }

    override fun names(prefix: String): List<String> = Arena.ofConfined().use { arena ->
        val count = arena.allocate(INT)
        val found = arena.allocate(POINTER)
        val answer = LIST(arena.wide("$prefix*"), 0, count, found)
        if (answer.value == 0) return if (answer.lastError == NOT_FOUND) emptyList() else throw WindowsException("Listing credentials", answer.lastError)
        val entries = found.pointer(0).reinterpret(count.int(0) * 8L)
        try {
            List(count.int(0)) { entries.pointer(it * 8L).reinterpret(SIZE) }.filter { it.int(KIND) == GENERIC }.mapNotNull { it.pointer(NAME).wideText() }
        } finally {
            // The list brings the secrets along, although only the names are wanted.
            for (i in 0..<count.int(0)) entries.pointer(i * 8L).reinterpret(SIZE).let { it.pointer(SECRET).reinterpret(it.int(SECRET_SIZE).toLong()).fill(0) }
            FREE(entries)
        }
    }

    private companion object {
        const val GENERIC = 1
        const val ON_THIS_COMPUTER = 2
        const val NOT_FOUND = 1168

        // Places in the structure CREDENTIALW, for 64-bit Windows.
        const val KIND = 4L
        const val NAME = 8L
        const val NOTE = 16L
        const val SECRET_SIZE = 32L
        const val SECRET = 40L
        const val KEEP = 48L
        const val USER = 72L
        const val SIZE = 80L

        val READ = WinFunction("advapi32", "CredReadW", INT, POINTER, INT, INT, POINTER)
        val WRITE = WinFunction("advapi32", "CredWriteW", INT, POINTER, INT)
        val DELETE = WinFunction("advapi32", "CredDeleteW", INT, POINTER, INT, INT)
        val LIST = WinFunction("advapi32", "CredEnumerateW", INT, POINTER, INT, POINTER, POINTER)

        /** It returns nothing, so what comes back here has no meaning. */
        val FREE = WinFunction("advapi32", "CredFree", INT, POINTER)
    }
}
