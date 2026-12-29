package app.univpn.platform.windows

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** A function of Windows itself, whose [result] is null if it has none. Found when it is first needed, so classes that use one can be loaded on any system. */
internal class WinFunction(private val library: String, private val name: String, private val result: MemoryLayout?, private vararg val arguments: MemoryLayout) {
    private val handle by lazy {
        val address = library(library).findOrThrow(name)
        val shape = if (result == null) FunctionDescriptor.ofVoid(*arguments) else FunctionDescriptor.of(result, *arguments)
        Linker.nativeLinker().downcallHandle(address, shape, Linker.Option.captureCallState("GetLastError"))
    }

    /** [value] or [pointer] is what the function returned, and [lastError] why it failed, if it says so that way. */
    class Answer(val value: Int, val lastError: Int, val pointer: MemorySegment = MemorySegment.NULL)

    operator fun invoke(vararg values: Any): Answer = Arena.ofConfined().use { arena ->
        val state = arena.allocate(Linker.Option.captureStateLayout())
        when (val value: Any? = handle.invokeWithArguments(listOf<Any>(state) + values)) {
            is MemorySegment -> Answer(0, state.int(0), value)
            else -> Answer(value as Int? ?: 0, state.int(0))
        }
    }

    companion object {
        val INT: ValueLayout.OfInt = ValueLayout.JAVA_INT
        val POINTER: ValueLayout = ValueLayout.ADDRESS

        /** Loaded from the system folder by their full path, so a file of the same name elsewhere is never used. */
        private fun library(name: String): SymbolLookup = libraries.computeIfAbsent(name) { SymbolLookup.libraryLookup(systemFolder.resolve("$it.dll"), Arena.global()) }

        /** Windows itself says where it is. Variables could be changed by any program of the user, and parts of UniVPN run with administrator rights. */
        val systemFolder: Path by lazy {
            Arena.ofConfined().use { arena ->
                // Every program has this library from its start, so its name alone is enough.
                val address = SymbolLookup.libraryLookup("kernel32", arena).findOrThrow("GetSystemDirectoryW")
                val text = arena.allocate(LONGEST_PATH * 2L, 2)
                val size = Linker.nativeLinker().downcallHandle(address, FunctionDescriptor.of(INT, POINTER, INT)).invokeWithArguments(text, LONGEST_PATH) as Int
                check(size in 1 until LONGEST_PATH) { "Windows doesn't say where it is" }
                Path.of(text.getString(0, Charsets.UTF_16LE))
            }
        }
        private const val LONGEST_PATH = 1_024

        private val libraries = ConcurrentHashMap<String, SymbolLookup>()
    }
}

/** Where Windows has its own programs and libraries. */
object SystemFolder {
    val path: Path get() = WinFunction.systemFolder

    /** For temporary files of programs with administrator rights. Other users can't see or change what these put there. */
    val temporary: Path get() = path.resolveSibling("Temp")
}

/** Thrown when Windows refuses something. [code] is its error number. */
class WindowsException(val what: String, val code: Int) : Exception("$what failed with Windows error $code")

/** Text the way Windows wants it: UTF-16 with a zero at the end. */
internal fun Arena.wide(text: String): MemorySegment = allocateFrom(text, Charsets.UTF_16LE)

/** Follows a pointer to such a text. */
internal fun MemorySegment.wideText(): String? = if (address() == 0L) null else reinterpret(Long.MAX_VALUE).getString(0, Charsets.UTF_16LE)

// Lists from Windows don't promise addresses that are a multiple of the size of a value.
internal fun MemorySegment.int(offset: Long): Int = get(ValueLayout.JAVA_INT_UNALIGNED, offset)

internal fun MemorySegment.pointer(offset: Long): MemorySegment = get(ValueLayout.ADDRESS_UNALIGNED, offset)
