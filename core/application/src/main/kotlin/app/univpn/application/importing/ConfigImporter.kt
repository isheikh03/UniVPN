package app.univpn.application.importing

import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol

data class ImportProblem(val line: Int?, val message: String)

/** A line that could run programs or load code. Importing requires the user to agree to drop it. */
data class BlockedLine(val line: Int, val directive: String)

data class ImportedConfig(
    val protocol: VpnProtocol,
    val suggestedName: String,
    val values: Map<String, String>,
    val secrets: Map<SecretName, SecretValue>,
    /** The file with key material and unsafe lines removed, or null when [values] describe it completely. */
    val config: String?,
    val notices: List<String>,
    val blocked: List<BlockedLine>,
)

sealed interface ImportResult {
    data class Success(val imported: ImportedConfig) : ImportResult
    data class Failure(val problems: List<ImportProblem>) : ImportResult
}

/** Reads a file mentioned by a configuration. Returns null when it cannot be read. */
fun interface CompanionFiles {
    fun read(name: String): ByteArray?

    companion object {
        val NONE = CompanionFiles { null }

        /** Only plain names are looked up, so an imported file can never point at other parts of the disk. */
        fun isPlainName(name: String): Boolean =
            name.isNotBlank() && name.length <= 255 && !name.startsWith(".") && name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }
    }
}

interface ConfigImporter {
    fun accepts(fileName: String, text: String): Boolean
    fun parse(fileName: String, text: String, files: CompanionFiles): ImportResult
}
