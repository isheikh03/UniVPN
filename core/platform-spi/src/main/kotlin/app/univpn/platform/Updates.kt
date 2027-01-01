package app.univpn.platform

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Path

/** Where new versions come from. Whoever reads from it must check what comes back. */
fun interface UpdateSource {
    /** Opens a published file by its name. */
    fun open(name: String): InputStream
}

/** The packages in UniVPN's public repository. The request says nothing about the user, not even the version in use. */
object PublishedPackages : UpdateSource {
    private const val ADDRESS = "https://raw.githubusercontent.com/isheikh03/UniVPN/downloads/"
    private const val PATIENCE = 20_000

    override fun open(name: String): InputStream {
        val connection = URI(ADDRESS + name).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = PATIENCE
        connection.readTimeout = PATIENCE
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", "UniVPN")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            connection.disconnect()
            throw IOException("The server answered ${connection.responseCode}")
        }
        return connection.inputStream
    }
}

/** The message is for the user. */
class UpdateException(override val message: String) : IOException(message)

/** Puts a new version in the place of the running one, in the way of the operating system. */
interface UpdateInstaller {
    /** How the name of the file ends that fits this installation. Null if it can't be replaced from inside, for example in a folder of an administrator. */
    val ending: String?

    /**
     * Prepares everything that can be done while UniVPN runs, and asks for permission if the system wants that. The result does the
     * rest and starts the new version. It is called when the VPN is off and UniVPN is about to end.
     */
    @Throws(UpdateException::class)
    suspend fun install(file: Path): FinalStep

    fun interface FinalStep {
        @Throws(IOException::class)
        fun run()
    }

    companion object {
        /** UniVPN starts with this and the number of a process, which it lets end first. */
        const val AFTER = "--after"

        /** Java's launcher sets this for itself. A program that gets it from UniVPN takes its arguments for settings of Java, and ends. */
        const val LAUNCHER_MARK = "_JPACKAGE_LAUNCHER"

        /** The command that starts [program] as soon as this UniVPN has ended. */
        fun startAgain(program: Path): List<String> = listOf("$program", AFTER, "${ProcessHandle.current().pid()}")
    }
}
