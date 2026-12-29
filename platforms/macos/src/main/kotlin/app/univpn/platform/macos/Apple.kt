package app.univpn.platform.macos

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout

internal val BYTE: ValueLayout.OfByte = ValueLayout.JAVA_BYTE
internal val INT: ValueLayout.OfInt = ValueLayout.JAVA_INT
internal val LONG: ValueLayout.OfLong = ValueLayout.JAVA_LONG
internal val POINTER: ValueLayout = ValueLayout.ADDRESS

/** The parts of macOS that UniVPN asks directly. Loaded when first needed, so these classes can be used by tests on any system. */
internal enum class AppleLibrary(private val path: String) {
    CORE_FOUNDATION("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation"),
    SECURITY("/System/Library/Frameworks/Security.framework/Security"),
    SYSTEM_CONFIGURATION("/System/Library/Frameworks/SystemConfiguration.framework/SystemConfiguration"),
    OBJECTIVE_C("/usr/lib/libobjc.A.dylib"),
    SYSTEM("/usr/lib/libSystem.B.dylib");

    /** Given as text: newer versions of macOS have no files at these places, and Java would look for one if it got a [java.nio.file.Path]. */
    private val symbols by lazy { SymbolLookup.libraryLookup(path, Arena.global()) }

    fun find(name: String): MemorySegment = symbols.findOrThrow(name)

    /** The value of a constant such as `kSecClass`, which is a pointer. */
    fun constant(name: String): MemorySegment = find(name).reinterpret(POINTER.byteSize()).get(ValueLayout.ADDRESS, 0)
}

/** A function of macOS, whose [result] is null if it has none. */
internal class AppleFunction(private val library: AppleLibrary, private val name: String, private val result: MemoryLayout?, private vararg val arguments: MemoryLayout) {
    private val handle by lazy {
        Linker.nativeLinker().downcallHandle(library.find(name), if (result == null) FunctionDescriptor.ofVoid(*arguments) else FunctionDescriptor.of(result, *arguments))
    }

    private fun call(values: Array<out Any>): Any? = handle.invokeWithArguments(values.toList())
    operator fun invoke(vararg values: Any) { call(values) }
    fun pointer(vararg values: Any): MemorySegment = call(values) as MemorySegment
    fun int(vararg values: Any): Int = call(values) as Int
    fun long(vararg values: Any): Long = call(values) as Long

    /** Apple's `Boolean` is one byte. */
    fun yes(vararg values: Any): Boolean = call(values) as Byte != 0.toByte()
}

/**
 * A function of the C library that returns -1 when it fails, and then says why in `errno`. [fixed]: how many arguments it has
 * before those whose number varies. On Apple's own processors these are handed over in another way.
 */
internal class SystemCall(private val what: String, private val name: String, private vararg val arguments: MemoryLayout, private val result: MemoryLayout = INT, private val fixed: Int? = null) {
    private val handle by lazy {
        val options = listOfNotNull(Linker.Option.captureCallState("errno"), fixed?.let(Linker.Option::firstVariadicArg))
        Linker.nativeLinker().downcallHandle(AppleLibrary.SYSTEM.find(name), FunctionDescriptor.of(result, *arguments), *options.toTypedArray())
    }

    /** Throws [MacException] when it fails. */
    operator fun invoke(vararg values: Any): Long = Arena.ofConfined().use { arena ->
        val state = arena.allocate(STATE)
        val answer = (handle.invokeWithArguments(listOf<Any>(state) + values) as Number).toLong()
        if (answer == -1L) throw MacException(what, state.get(INT, ERROR))
        answer
    }

    private companion object {
        val STATE: MemoryLayout = Linker.Option.captureStateLayout()
        val ERROR = STATE.byteOffset(MemoryLayout.PathElement.groupElement("errno"))
    }
}

/** Thrown when macOS refuses something. [code] is its error number. */
class MacException(val what: String, val code: Int) : Exception("$what failed with macOS error $code")

/**
 * Translates between Kotlin's values and those of Apple's Core Foundation. What was made or taken over here is given back
 * together at the end, by the same thread.
 */
internal class AppleValues : AutoCloseable {
    private val pool = POOL_START.pointer()
    val arena: Arena = Arena.ofConfined()
    private val owned = mutableListOf<MemorySegment>()

    /** For what a function with "Create" or "Copy" in its name returned: the caller must give that back. */
    fun own(value: MemorySegment): MemorySegment = value.also { if (it.address() != 0L) owned += it }

    fun of(value: Any): MemorySegment = when (value) {
        is MemorySegment -> value
        is String -> arena.allocate(maxOf(1, value.length) * 2L, 2).let { text ->
            MemorySegment.copy(value.toCharArray(), 0, text, ValueLayout.JAVA_CHAR, 0, value.length)
            own(STRING.pointer(MemorySegment.NULL, text, value.length.toLong()))
        }
        true -> AppleLibrary.CORE_FOUNDATION.constant("kCFBooleanTrue")
        is List<*> -> own(ARRAY.pointer(MemorySegment.NULL, pointers(value), value.size.toLong(), AppleLibrary.CORE_FOUNDATION.find("kCFTypeArrayCallBacks")))
        is Map<*, *> -> own(
            DICTIONARY.pointer(
                MemorySegment.NULL, pointers(value.keys), pointers(value.values), value.size.toLong(),
                AppleLibrary.CORE_FOUNDATION.find("kCFTypeDictionaryKeyCallBacks"), AppleLibrary.CORE_FOUNDATION.find("kCFTypeDictionaryValueCallBacks"),
            ),
        )
        else -> throw IllegalArgumentException("No translation for ${value::class}")
    }

    /** Bytes that only live in [memory], so that whoever owns that can overwrite them. */
    fun data(memory: MemorySegment, size: Int): MemorySegment =
        own(DATA.pointer(MemorySegment.NULL, memory, size.toLong(), AppleLibrary.CORE_FOUNDATION.constant("kCFAllocatorNull")))

    private fun pointers(values: Collection<*>): MemorySegment = arena.allocate(POINTER.byteSize() * maxOf(1, values.size), POINTER.byteAlignment()).also { list ->
        values.forEachIndexed { i, value -> list.setAtIndex(ValueLayout.ADDRESS, i.toLong(), of(checkNotNull(value))) }
    }

    /** Text, numbers, yes or no, bytes, lists and tables. Null for nothing and for everything else. */
    fun read(value: MemorySegment): Any? = if (value.address() == 0L) null else when (KIND.long(value)) {
        STRING_KIND.long() -> text(value)
        BOOLEAN_KIND.long() -> BOOLEAN_VALUE.yes(value)
        NUMBER_KIND.long() -> arena.allocate(LONG).let { number -> if (NUMBER_VALUE.yes(value, WHOLE_NUMBER, number)) number.get(LONG, 0) else null }
        DATA_KIND.long() -> {
            val size = DATA_SIZE.long(value)
            if (size == 0L) ByteArray(0) else DATA_BYTES.pointer(value).reinterpret(size).toArray(BYTE)
        }
        ARRAY_KIND.long() -> items(value).map(::read)
        DICTIONARY_KIND.long() -> {
            val size = DICTIONARY_SIZE.long(value)
            val names = arena.allocate(POINTER.byteSize() * maxOf(1, size), POINTER.byteAlignment())
            val values = arena.allocate(POINTER.byteSize() * maxOf(1, size), POINTER.byteAlignment())
            DICTIONARY_CONTENT(value, names, values)
            (0..<size).associate { read(names.getAtIndex(ValueLayout.ADDRESS, it)) to read(values.getAtIndex(ValueLayout.ADDRESS, it)) }
        }
        else -> null
    }

    /** The untranslated things in a list. */
    fun items(list: MemorySegment): List<MemorySegment> = (0..<ARRAY_SIZE.long(list)).map { ARRAY_ITEM.pointer(list, it) }

    private fun text(value: MemorySegment): String? {
        // One unit of UTF-16 takes at most three bytes in UTF-8.
        val size = TEXT_SIZE.long(value) * 3 + 1
        val bytes = arena.allocate(size)
        return if (TEXT_BYTES.yes(value, bytes, size, UTF_8)) bytes.getString(0) else null
    }

    override fun close() {
        owned.asReversed().forEach { RELEASE(it) }
        arena.close()
        POOL_END(pool)
    }

    companion object {
        /** For what lives longer than the values of one question. */
        fun release(value: MemorySegment) = RELEASE(value)

        /** kCFStringEncodingUTF8 and kCFNumberSInt64Type. */
        private const val UTF_8 = 0x08000100
        private const val WHOLE_NUMBER = 4L

        private val CF = AppleLibrary.CORE_FOUNDATION
        private val RELEASE = AppleFunction(CF, "CFRelease", null, POINTER)
        private val KIND = AppleFunction(CF, "CFGetTypeID", LONG, POINTER)
        private val STRING = AppleFunction(CF, "CFStringCreateWithCharacters", POINTER, POINTER, POINTER, LONG)
        private val STRING_KIND = AppleFunction(CF, "CFStringGetTypeID", LONG)
        private val TEXT_SIZE = AppleFunction(CF, "CFStringGetLength", LONG, POINTER)
        private val TEXT_BYTES = AppleFunction(CF, "CFStringGetCString", BYTE, POINTER, POINTER, LONG, INT)
        private val DATA = AppleFunction(CF, "CFDataCreateWithBytesNoCopy", POINTER, POINTER, POINTER, LONG, POINTER)
        private val DATA_KIND = AppleFunction(CF, "CFDataGetTypeID", LONG)
        private val DATA_SIZE = AppleFunction(CF, "CFDataGetLength", LONG, POINTER)
        private val DATA_BYTES = AppleFunction(CF, "CFDataGetBytePtr", POINTER, POINTER)
        private val BOOLEAN_KIND = AppleFunction(CF, "CFBooleanGetTypeID", LONG)
        private val BOOLEAN_VALUE = AppleFunction(CF, "CFBooleanGetValue", BYTE, POINTER)
        private val NUMBER_KIND = AppleFunction(CF, "CFNumberGetTypeID", LONG)
        private val NUMBER_VALUE = AppleFunction(CF, "CFNumberGetValue", BYTE, POINTER, LONG, POINTER)
        private val ARRAY = AppleFunction(CF, "CFArrayCreate", POINTER, POINTER, POINTER, LONG, POINTER)
        private val ARRAY_KIND = AppleFunction(CF, "CFArrayGetTypeID", LONG)
        private val ARRAY_SIZE = AppleFunction(CF, "CFArrayGetCount", LONG, POINTER)
        private val ARRAY_ITEM = AppleFunction(CF, "CFArrayGetValueAtIndex", POINTER, POINTER, LONG)
        private val DICTIONARY = AppleFunction(CF, "CFDictionaryCreate", POINTER, POINTER, POINTER, POINTER, LONG, POINTER, POINTER)
        private val DICTIONARY_KIND = AppleFunction(CF, "CFDictionaryGetTypeID", LONG)
        private val DICTIONARY_SIZE = AppleFunction(CF, "CFDictionaryGetCount", LONG, POINTER)
        private val DICTIONARY_CONTENT = AppleFunction(CF, "CFDictionaryGetKeysAndValues", null, POINTER, POINTER, POINTER)

        /** Apple's own code leaves temporary things in a pool. Threads of Java have none, so they would pile up. */
        private val POOL_START = AppleFunction(AppleLibrary.OBJECTIVE_C, "objc_autoreleasePoolPush", POINTER)
        private val POOL_END = AppleFunction(AppleLibrary.OBJECTIVE_C, "objc_autoreleasePoolPop", null, POINTER)
    }
}
