package app.univpn.application.updates

import app.univpn.platform.OwnerOnly
import app.univpn.platform.UpdateException
import app.univpn.platform.UpdateInstaller
import app.univpn.platform.UpdateSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.util.HexFormat

/** Finds new versions, and brings them to this computer. [folder] is UniVPN's own and is emptied again. */
class UpdateService(
    private val current: String, private val source: UpdateSource, private val installer: UpdateInstaller, private val folder: Path,
    private val publisher: PublicKey = Release.PUBLISHER,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Null when this is the newest version. */
    suspend fun newest(): Release? = withContext(Dispatchers.IO) {
        tidyUp()
        val notice = online("UniVPN can't reach the website with its versions. Check your internet connection and try again.") {
            source.open(Release.NOTICE).use { it.readNBytes(Release.LONGEST_NOTICE) }
        }
        Release.read(notice, publisher).takeIf { it.isNewerThan(current) }
    }

    /** The file of [release] for this installation, or null if the user has to install it by hand. */
    fun fileOf(release: Release): ReleaseFile? = installer.ending?.let { ending -> release.files.firstOrNull { it.name.endsWith(ending) } }

    /** Downloads the file and checks that it is exactly the one that was signed. [progress] gets the part that is done, from 0 to 1. */
    suspend fun download(release: Release, progress: (Float) -> Unit): Path = withContext(Dispatchers.IO) {
        val file = fileOf(release) ?: throw UpdateException("There is no file for this installation of UniVPN.")
        tidyUp()
        Files.createDirectories(folder, *OwnerOnly.newFolder)
        val target = folder.resolve(file.name)
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        try {
            online("The download was interrupted. Check your internet connection and try again.") {
                source.open(file.name).use { from ->
                    DigestOutputStream(Files.newOutputStream(target, CREATE_NEW, WRITE), digest).use { to ->
                        val part = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val size = from.read(part)
                            if (size < 0) break
                            done += size
                            if (done > file.size) break
                            to.write(part, 0, size)
                            progress(done.toFloat() / file.size)
                        }
                    }
                }
            }
            if (done != file.size || HexFormat.of().formatHex(digest.digest()) != file.sha256) {
                log.error("{} is not the published file: {} of {} bytes", file.name, done, file.size)
                throw UpdateException("The downloaded file isn't the one that was published, so it was deleted. Try again in a few minutes.")
            }
            target
        } catch (e: Throwable) {
            tidyUp()
            throw e
        }
    }

    suspend fun install(file: Path): UpdateInstaller.FinalStep = installer.install(file)

    private inline fun <T> online(message: String, action: () -> T): T = try {
        action()
    } catch (e: IOException) {
        log.info("No answer about updates: {}", e.toString())
        throw UpdateException(message)
    }

    /** Right after an update, Windows may still use the file. Then the next time is early enough. */
    private fun tidyUp() {
        if (!Files.isDirectory(folder)) return
        try {
            Files.walk(folder).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        } catch (e: IOException) {
            log.debug("An old download is still there: {}", e.toString())
        }
    }
}
