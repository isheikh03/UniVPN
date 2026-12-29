package app.univpn.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

/**
 * Hands certificates and keys to programs that only accept files. They are written to the user's
 * runtime folder, which is kept in memory and is private to the user, and removed as soon as possible.
 */
class RuntimeFiles(private val base: Path?) : AutoCloseable {
    private var folder: Path? = null

    val isAvailable: Boolean get() = base != null && Files.isDirectory(base)

    fun write(name: String, content: ByteArray): Path {
        val dir = folder ?: create().also { folder = it }
        val file = dir.resolve(name)
        Files.newByteChannel(file, setOf(CREATE_NEW, WRITE), *OwnerOnly.newFile).use { it.write(java.nio.ByteBuffer.wrap(content)) }
        return file
    }

    private fun create(): Path {
        val parent = checkNotNull(base) { "No runtime folder" }.resolve(FOLDER)
        if (!Files.isDirectory(parent)) Files.createDirectory(parent, *OwnerOnly.newFolder)
        return Files.createTempDirectory(parent, "session", *OwnerOnly.newFolder)
    }

    override fun close() {
        folder?.let(::remove)
        folder = null
    }

    /** Files of a session that crashed. */
    fun removeLeftovers() {
        base?.resolve(FOLDER)?.takeIf(Files::isDirectory)?.let(::remove)
    }

    private fun remove(dir: Path) = try {
        Files.walk(dir).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    } catch (_: IOException) {
        // The folder disappears at logout in any case.
    }

    companion object {
        private const val FOLDER = "univpn"
        fun default() = RuntimeFiles(System.getenv("XDG_RUNTIME_DIR")?.let(Path::of))
    }
}
