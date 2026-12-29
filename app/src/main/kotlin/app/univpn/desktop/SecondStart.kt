package app.univpn.desktop

import java.nio.file.ClosedWatchServiceException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE

/**
 * Starting UniVPN again opens the window of the running copy. The second copy leaves an empty file in a folder of the
 * user, and the first one, which watches that folder, removes it. Linux uses its message bus for this instead.
 */
object SecondStart {
    private const val FOLDER = "requests"

    fun listen(data: Path, onRequest: () -> Unit): AutoCloseable {
        val folder = Files.createDirectories(data.resolve(FOLDER))
        val watcher = folder.fileSystem.newWatchService()
        folder.register(watcher, ENTRY_CREATE)
        clear(folder) // From a start that nobody answered.
        Thread.ofPlatform().daemon().name("second-start").start {
            try {
                while (true) {
                    val key = watcher.take()
                    key.pollEvents()
                    if (clear(folder)) onRequest()
                    if (!key.reset()) break
                }
            } catch (_: ClosedWatchServiceException) {
                // UniVPN is closing.
            }
        }
        return watcher
    }

    /** Returns false when the running copy didn't react. */
    fun request(data: Path, waitMillis: Long = 5_000): Boolean {
        val folder = data.resolve(FOLDER)
        if (!Files.isDirectory(folder)) return false
        val file = Files.createTempFile(folder, "open", null)
        val end = System.nanoTime() + waitMillis * 1_000_000
        while (Files.exists(file)) {
            if (System.nanoTime() > end) return false.also { Files.deleteIfExists(file) }
            Thread.sleep(50)
        }
        return true
    }

    private fun clear(folder: Path): Boolean = Files.list(folder).use { files -> files.toList() }.onEach(Files::deleteIfExists).isNotEmpty()
}
