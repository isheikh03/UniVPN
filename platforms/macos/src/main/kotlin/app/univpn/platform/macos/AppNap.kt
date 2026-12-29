package app.univpn.platform.macos

import org.slf4j.LoggerFactory
import java.lang.foreign.MemorySegment

/** macOS slows down programs whose window can't be seen, which would also slow down everything that goes through a tunnel. */
object AppNap {
    private val log = LoggerFactory.getLogger(javaClass)

    /** NSActivityUserInitiatedAllowingIdleSystemSleep: the computer itself may still go to sleep. */
    private const val WORKING = 0x00EFFFFFL

    private val CLASS = AppleFunction(AppleLibrary.OBJECTIVE_C, "objc_getClass", POINTER, POINTER)
    private val NAME = AppleFunction(AppleLibrary.OBJECTIVE_C, "sel_registerName", POINTER, POINTER)
    private val RETAIN = AppleFunction(AppleLibrary.OBJECTIVE_C, "objc_retain", POINTER, POINTER)
    private val ASK = AppleFunction(AppleLibrary.OBJECTIVE_C, "objc_msgSend", POINTER, POINTER, POINTER)
    private val BEGIN = AppleFunction(AppleLibrary.OBJECTIVE_C, "objc_msgSend", POINTER, POINTER, POINTER, LONG, POINTER)

    /** Until UniVPN ends. Does nothing when it fails, because everything also works without it, only slower. */
    fun prevent() = try {
        AppleValues().use { apple ->
            fun name(text: String): MemorySegment = NAME.pointer(apple.arena.allocateFrom(text))
            val process = ASK.pointer(CLASS.pointer(apple.arena.allocateFrom("NSProcessInfo")), name("processInfo"))
            val activity = BEGIN.pointer(process, name("beginActivityWithOptions:reason:"), WORKING, apple.of("A tunnel can be in use"))
            // The end of this object would be the end of the activity.
            RETAIN.pointer(activity)
        }
        Unit
    } catch (e: NoSuchElementException) {
        log.warn("macOS may slow UniVPN down in the background: {}", e.message)
    }
}
