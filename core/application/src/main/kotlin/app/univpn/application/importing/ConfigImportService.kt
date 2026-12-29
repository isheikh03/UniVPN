package app.univpn.application.importing

import app.univpn.application.transfer.ProfileFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Detects the format of a configuration file and parses it. The file is only ever read. */
class ConfigImportService(
    private val importers: List<ConfigImporter> = listOf(WireGuardImporter(), OpenVpnImporter()),
) {
    suspend fun import(path: Path): ImportResult = withContext(Dispatchers.IO) {
        val bytes = try {
            readLimited(path) ?: return@withContext failure("This file is too large to be a VPN configuration.")
        } catch (_: IOException) {
            return@withContext failure("The file could not be read. Check that it exists and that you may open it.")
        }
        val folder = path.toAbsolutePath().parent
        parse(path.fileName.toString(), bytes) { name ->
            if (folder == null || !CompanionFiles.isPlainName(name)) return@parse null
            val file = folder.resolve(name)
            // No symbolic links: a link next to the config could lead anywhere.
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) null
            else try { readLimited(file) } catch (_: IOException) { null }
        }
    }

    fun parse(fileName: String, bytes: ByteArray, files: CompanionFiles): ImportResult {
        if (ProfileFile.isOne(bytes)) return failure("This file has profiles exported from UniVPN. Open VPN Profiles and select Import.")
        val text = decode(bytes) ?: return failure("This is not a text file, so it can't be a VPN configuration.")
        val importer = importers.firstOrNull { it.accepts(fileName, text) }
            ?: return failure("UniVPN doesn't recognize this file. It can import OpenVPN (.ovpn) and WireGuard (.conf) files.")
        return importer.parse(fileName, text, files)
    }

    private fun readLimited(path: Path): ByteArray? = Files.newInputStream(path).use { input ->
        input.readNBytes(MAX_BYTES + 1).takeIf { it.size <= MAX_BYTES }
    }

    private fun decode(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").takeIf { '\u0000' !in it }
    } catch (_: CharacterCodingException) {
        null
    }

    private fun failure(message: String) = ImportResult.Failure(listOf(ImportProblem(null, message)))

    private companion object {
        const val MAX_BYTES = 1024 * 1024
    }
}

internal fun suggestName(fileName: String): String =
    fileName.substringBeforeLast('.').replace(Regex("[_\\s]+"), " ").filterNot(Char::isISOControl).trim().take(80)
        .ifEmpty { "Imported VPN" }
