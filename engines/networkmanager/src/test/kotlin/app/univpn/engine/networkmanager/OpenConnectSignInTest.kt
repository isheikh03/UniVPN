package app.univpn.engine.networkmanager

import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.engine.EndReason
import app.univpn.engine.openconnect.OpenConnectSignIn
import app.univpn.engine.openconnect.SignInResult
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The conversation with openconnect, played by a script that writes what version 9.12 wrote in the lab. */
class OpenConnectSignInTest {
    @TempDir
    lateinit var dir: Path

    private val start = """
        #!/bin/sh
        echo "${'$'}@" > "${'$'}0.arguments"
        read -r password
        echo "POST https://vpn.example.com/" >&2
        echo "Please enter your username." >&2
        echo "Please enter your password." >&2
    """.trimIndent()
    private val success = "echo \"COOKIE='abc=; def'\"; echo \"HOST='192.0.2.1'\"; echo \"CONNECT_URL='https://vpn.example.com:443/'\"; echo \"FINGERPRINT='pin-sha256:xyz='\"\n"

    private fun run(script: String, credentials: Credentials = Credentials(emptyMap())): SignInResult = runBlocking {
        val program = Files.writeString(dir.resolve("openconnect"), "$start\n$script").also { it.toFile().setExecutable(true) }
        withTimeout(10.seconds) { OpenConnectSignIn("$program").run(listOf("--user=sam"), SecretValue.of("right"), credentials) }
    }

    private fun answers(text: String) = Credentials(emptyMap()) { prompt -> prompt.fields.associate { it.name to SecretValue.of(text) } }
    private fun ended(result: SignInResult) = assertIs<SignInResult.Stop>(result).ended

    @Test
    fun `the password goes through standard input and never into the arguments`() {
        val session = assertIs<SignInResult.Ok>(run("[ \"\$password\" = right ] || exit 1\n$success")).session
        assertEquals("abc=; def", session.cookie)
        assertEquals("https://vpn.example.com:443/", session.gateway)
        assertFalse("right" in Files.readString(dir.resolve("openconnect.arguments")))
    }

    @Test
    fun `a second question goes to the user in the server's words`() {
        val credentials = answers("123456")
        assertIs<SignInResult.Ok>(run("echo 'Please enter your OTP password.' >&2; printf 'Password:' >&2; read -r code; [ \"\$code\" = 123456 ] || exit 1\n$success", credentials))
        val prompt = credentials.prompts.single()
        assertEquals("Please enter your OTP password.", prompt.message)
        assertTrue(prompt.fields.single().let { it.oneTime && !it.visible })
    }

    @Test
    fun `a refused password is reported and not sent again`() {
        val credentials = answers("x")
        val ended = ended(run("echo 'Login failed.' >&2; echo 'Please enter your password.' >&2; printf 'Password:' >&2; read -r again; $success", credentials))
        assertEquals(EndReason.AUTHENTICATION to true, ended.reason to ended.canAskAgain)
        assertEquals(0, credentials.prompts.size)
        // A refused one-time code, without a word that says so.
        val second = answers("000000")
        val question = "echo 'Enter the code.' >&2; printf 'Response:' >&2; read -r code\n"
        assertEquals(EndReason.AUTHENTICATION, ended(run("$question$question$success", second)).reason)
        assertEquals(1, second.prompts.size)
    }

    @Test
    fun `problems are told apart`() {
        fun fails(message: String) = ended(run("echo '$message' >&2; exit 1"))
        assertEquals(EndReason.CONFIGURATION, fails("Server certificate verify failed: signer not found").reason)
        assertTrue("another name" in fails("Server certificate verify failed: certificate does not match hostname").message)
        assertEquals(EndReason.UNREACHABLE, fails("Failed to connect to vpn.example.com:443").reason)
        assertEquals(EndReason.CONFIGURATION, fails("Please complete the authentication process in the AnyConnect Login window.").reason)
        assertEquals(EndReason.AUTHENTICATION, fails("Got HTTP response: HTTP/1.1 401 Authentication failed").reason)
        assertEquals(EndReason.CANCELLED, ended(run("printf 'Password:' >&2; read -r x")).reason)
    }

    @Test
    fun `an untrusted server is refused without asking the user`() {
        val credentials = answers("yes")
        val question = "echo 'Server certificate verify failed: signer not found' >&2; echo 'Certificate from VPN server failed verification.' >&2; " +
            "printf \"Enter 'yes' to accept, 'no' to abort; anything else to view: \" >&2; read -r x; [ \"\$x\" = yes ] || exit 1\n$success"
        assertEquals(EndReason.CONFIGURATION, ended(run(question, credentials)).reason)
        assertEquals(EndReason.CONFIGURATION, ended(run("printf \"Do you accept it? \" >&2; read -r x; $success", credentials)).reason, "Also in other words")
        assertEquals(0, credentials.prompts.size)
    }

    @Test
    fun `cancelling ends the program at once`() = runBlocking {
        val program = Files.writeString(dir.resolve("openconnect"), "$start\necho \$\$ > \"\$0.pid\"\nexec sleep 60\n").also { it.toFile().setExecutable(true) }
        val work = launch { val unused = OpenConnectSignIn("$program").run(emptyList(), SecretValue.of("x"), Credentials(emptyMap())); check(unused === unused) }
        val pid = dir.resolve("openconnect.pid")
        while (!Files.exists(pid) || Files.readString(pid).isBlank()) delay(20)
        withTimeout(5.seconds) { work.cancelAndJoin() }
        assertFalse(ProcessHandle.of(Files.readString(pid).trim().toLong()).map { it.isAlive }.orElse(false))
    }
}
