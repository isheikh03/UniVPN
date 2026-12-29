package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** The part of the registry that belongs to the signed-in user, which needs no administrator rights. */
interface UserRegistry {
    fun text(key: String, name: String): String?
    fun number(key: String, name: String): Int?
    fun bytes(key: String, name: String): ByteArray?
    fun setText(key: String, name: String, value: String)
    fun remove(key: String, name: String)
}

class WindowsRegistry private constructor(root: Int) : UserRegistry {
    private val root = MemorySegment.ofAddress(root.toLong())

    override fun text(key: String, name: String): String? = read(key, name, AS_TEXT)?.let { String(it, Charsets.UTF_16LE).substringBefore('\u0000') }

    override fun number(key: String, name: String): Int? = read(key, name, AS_NUMBER)?.takeIf { it.size == 4 }
        ?.let { MemorySegment.ofArray(it).get(ValueLayout.JAVA_INT_UNALIGNED, 0) }

    override fun bytes(key: String, name: String): ByteArray? = read(key, name, AS_BYTES)

    private fun read(key: String, name: String, kind: Int): ByteArray? = Arena.ofConfined().use { arena ->
        val size = arena.allocate(INT)
        val path = arena.wide(key)
        val value = arena.wide(name)
        var room = 512
        while (true) {
            val data = arena.allocate(room.toLong(), 8)
            size.set(INT, 0, room)
            when (val code = GET(root, path, value, kind, MemorySegment.NULL, data, size).value) {
                OK -> return data.asSlice(0, size.int(0).toLong()).toArray(ValueLayout.JAVA_BYTE)
                NOT_FOUND, OTHER_KIND -> return null
                // It may have grown since the last attempt.
                MORE_DATA -> room = maxOf(room * 2, size.int(0))
                else -> throw WindowsException("Reading the registry", code)
            }
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    override fun setText(key: String, name: String, value: String) = Arena.ofConfined().use { arena ->
        val data = arena.wide(value)
        check("Writing to the registry", SET(root, arena.wide(key), arena.wide(name), TEXT, data, data.byteSize().toInt()).value)
    }

    /** The value goes away with the next restart of Windows. */
    fun setUntilRestart(key: String, name: String, value: String) = Arena.ofConfined().use { arena ->
        val opened = arena.allocate(POINTER)
        check("Writing to the registry", CREATE(root, arena.wide(key), 0, MemorySegment.NULL, IN_MEMORY, MAY_SET, MemorySegment.NULL, opened, MemorySegment.NULL).value)
        CLOSE(opened.pointer(0))
        setText(key, name, value)
    }

    override fun remove(key: String, name: String) = Arena.ofConfined().use { arena ->
        val code = DELETE(root, arena.wide(key), arena.wide(name)).value
        if (code != NOT_FOUND) check("Changing the registry", code)
    }

    private fun check(what: String, code: Int) {
        if (code != OK) throw WindowsException(what, code)
    }

    companion object {
        val USER = WindowsRegistry(0x80000001.toInt())

        /** Settings of the whole computer. Changing them needs administrator rights. */
        val COMPUTER = WindowsRegistry(0x80000002.toInt())

        private const val OK = 0
        private const val NOT_FOUND = 2
        private const val MORE_DATA = 234
        private const val OTHER_KIND = 1630
        private const val TEXT = 1
        private const val IN_MEMORY = 0x1
        private const val MAY_SET = 0x2
        private const val AS_TEXT = 0x2
        private const val AS_BYTES = 0x8
        private const val AS_NUMBER = 0x10
        private val GET = WinFunction("advapi32", "RegGetValueW", INT, POINTER, POINTER, POINTER, INT, POINTER, POINTER, POINTER)
        private val SET = WinFunction("advapi32", "RegSetKeyValueW", INT, POINTER, POINTER, POINTER, INT, POINTER, INT)
        private val CREATE = WinFunction("advapi32", "RegCreateKeyExW", INT, POINTER, POINTER, INT, POINTER, INT, INT, POINTER, POINTER, POINTER)
        private val CLOSE = WinFunction("advapi32", "RegCloseKey", INT, POINTER)
        private val DELETE = WinFunction("advapi32", "RegDeleteKeyValueW", INT, POINTER, POINTER, POINTER)
    }
}
