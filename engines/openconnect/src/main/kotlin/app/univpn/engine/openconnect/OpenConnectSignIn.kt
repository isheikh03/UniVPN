package app.univpn.engine.openconnect

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.charset.Charset
import kotlin.time.Duration.Companion.milliseconds

/** What a sign-in produced: a session that is worthless to anyone after it ends. Contains secrets, so it has no readable [toString]. */
class SignedIn(val gateway: String, val cookie: String, val fingerprint: String, val resolve: String?)

sealed interface SignInResult {
    class Ok(val session: SignedIn) : SignInResult
    /** [distrusted]: the server's certificate was refused, so nothing was sent. */
    class Stop(val ended: EngineEvent.Ended, val distrusted: Boolean = false) : SignInResult
}

/**
 * Signs in to a company gateway with the openconnect program, as the normal user. The password goes through its
 * standard input, never its command line. It checks the server's certificate before anything is sent. It reads text in [charset].
 */
class OpenConnectSignIn(private val program: String = "openconnect", private val charset: Charset = Charsets.UTF_8) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** With a [pin], the server must have exactly that key, whoever vouches for it. */
    suspend fun run(arguments: List<String>, password: SecretValue, credentials: CredentialSource, pin: String? = null): SignInResult = withContext(Dispatchers.IO) {
        if (!password.use { charset.newEncoder().canEncode(String(it)) }) return@withContext SignInResult.Stop(EngineEvent.Ended(EndReason.CONFIGURATION, UNKNOWN_LETTERS))
        val process = try {
            ProcessBuilder(listOf(program, "--authenticate", "--passwd-on-stdin") + listOfNotNull(pin?.let { "--servercert=$it" }) + arguments).apply { environment()["LC_ALL"] = "C" }.start()
        } catch (e: IOException) {
            log.warn("Could not start openconnect: {}", e.message)
            return@withContext SignInResult.Stop(EngineEvent.Ended(EndReason.SYSTEM, "The program openconnect couldn't be started."))
        }
        coroutineScope {
            try {
                val result = async { process.inputStream.bufferedReader().readText() }
                process.send(password.use { String(it) }, charset)
                val conversation = Conversation(credentials, process, charset, pin != null)
                val stopped = conversation.follow(chunks(process))
                if (stopped != null) return@coroutineScope stopped
                val session = if (process.waitFor() == 0) parse(result.await()) else null
                if (session != null) SignInResult.Ok(session) else failure(conversation.lines)
            } finally {
                process.destroyForcibly() // Also ends the readers, which this scope waits for.
            }
        }
    }

    private fun CoroutineScope.chunks(process: Process): ReceiveChannel<String> {
        val chunks = Channel<String>(Channel.UNLIMITED)
        launch {
            process.errorStream.reader().use { reader ->
                val buffer = CharArray(1024)
                while (true) {
                    val count = try { reader.read(buffer) } catch (_: IOException) { -1 }
                    if (count < 0) break
                    chunks.send(String(buffer, 0, count))
                }
            }
            chunks.close()
        }
        return chunks
    }

    /** openconnect writes for people: messages in whole lines, and questions in a line it leaves open. */
    private class Conversation(private val credentials: CredentialSource, private val process: Process, private val charset: Charset, private val pinned: Boolean) {
        val lines = mutableListOf<String>()
        private var open = ""
        private var round = 0
        private val seen = mutableSetOf<String>()

        /** Null when openconnect ended by itself. */
        suspend fun follow(chunks: ReceiveChannel<String>): SignInResult.Stop? {
            while (true) {
                val chunk = withTimeoutOrNull(PAUSE) { chunks.receiveCatching() }
                if (chunk == null) {
                    if (open.isNotBlank()) answer()?.let { return it }
                    continue
                }
                val text = open + (chunk.getOrNull() ?: return null)
                // It says this about a pinned server too, and then goes on because the key is the right one.
                lines += text.lines().dropLast(1).map(String::trim).filterNot { pinned && DISTRUST in it }
                open = text.lines().last()
            }
        }

        private suspend fun answer(): SignInResult.Stop? {
            // It would accept a server that nobody can vouch for. That is never decided here.
            if (TRUST.containsMatchIn(open) || lines.any { DISTRUST in it }) return failure(lines + "Server $DISTRUST")
            val messages = lines.drop(round).filter { it.isNotBlank() && !NOISE.containsMatchIn(it) }
            val question = open.trim().removeSuffix(":").trim()
            // The first question comes after the password was tried. The same text again means that it was refused.
            if (messages.any(REFUSED::containsMatchIn) || messages.lastOrNull()?.let { it in seen } == true) return SignInResult.Stop(REFUSAL)
            seen += messages
            round = lines.size
            val hidden = PASSWORD.containsMatchIn(question)
            val label = if (hidden && question.equals("password", ignoreCase = true)) "Answer" else question
            val reply = credentials.ask(CredentialPrompt(listOf(PromptField(ANSWER, label, visible = !hidden, oneTime = true)), messages.lastOrNull()))
                ?: return SignInResult.Stop(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            open = ""
            process.send(reply.getValue(ANSWER).consume { String(it) }, charset)
            return null
        }
    }

    companion object {
        private const val UNKNOWN_LETTERS = "Your password has letters that Windows can't hand over to OpenConnect with your language settings, so UniVPN did not sign in."
        private val PAUSE = 400.milliseconds
        private val ANSWER = SecretName("sign-in-answer")
        private val NOISE = Regex("^(POST|GET|Connected|Attempting|SSL|XML|Got|Failed to read|Using|Please enter your username)", RegexOption.IGNORE_CASE)
        private val REFUSED = Regex("fail|incorrect|invalid|denied|wrong|not match", RegexOption.IGNORE_CASE)
        private const val DISTRUST = "certificate verify failed"
        private const val OTHER_KEY = "specified via --servercert match"
        private val TRUST = Regex("accept|abort|certificate", RegexOption.IGNORE_CASE)
        private val PASSWORD = Regex("pass|pin|code|token|secret|response|answer", RegexOption.IGNORE_CASE)
        private val REFUSAL = EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)

        private fun Process.send(line: String, charset: Charset) = try {
            outputStream.write((line + "\n").toByteArray(charset))
            outputStream.flush()
        } catch (_: IOException) {
            // It has already ended. Its messages say why.
        }

        /** The output is shell assignments: NAME='value'. */
        fun parse(output: String): SignedIn? {
            val values = Regex("^([A-Z_]+)='(.*)'$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to it.groupValues[2] }
            val gateway = values["CONNECT_URL"] ?: values["HOST"] ?: return null
            return SignedIn(gateway, values["COOKIE"]?.takeIf { it.isNotEmpty() } ?: return null, values["FINGERPRINT"] ?: return null, values["RESOLVE"])
        }

        fun failure(lines: List<String>): SignInResult.Stop {
            fun line(vararg parts: String) = lines.firstOrNull { l -> parts.any { l.contains(it, ignoreCase = true) } }
            val distrust = line(DISTRUST, OTHER_KEY)
            val ended = when {
                distrust != null -> EngineEvent.Ended(
                    EndReason.CONFIGURATION,
                    if ("hostname" in distrust) "The server's certificate belongs to another name, so UniVPN did not sign in."
                    else "The server's certificate isn't trusted, so UniVPN did not sign in. If your company uses its own CA, add its certificate to this profile.",
                )
                line("hostscan", "CSD", "SAML", "SSO", "external browser", "login window") != null -> EngineEvent.Ended(
                    EndReason.CONFIGURATION, "This server wants a sign-in in a browser or a check of your computer. UniVPN doesn't support that yet.",
                )
                line("Login failed", "401", "Invalid credentials", "authentication failed", "Permission denied") != null -> REFUSAL
                line("Failed to connect", "getaddrinfo failed", "Failed to open HTTPS", "timed out", "unreachable") != null ->
                    EngineEvent.Ended(EndReason.UNREACHABLE, "The server can't be reached. Check your internet connection and the server address.")
                else -> EngineEvent.Ended(EndReason.AUTHENTICATION, "The sign-in didn't work. The server may not accept this kind of sign-in.", canAskAgain = true)
            }
            return SignInResult.Stop(ended, distrusted = distrust != null)
        }
    }
}
