package app.univpn.domain

/** Names one secret of a profile, for example `password` or `wireguard.private-key`. Not itself sensitive. */
@JvmInline
value class SecretName(val value: String) {
    init {
        require(PATTERN.matches(value)) { "Invalid secret name" }
    }

    companion object {
        private val PATTERN = Regex("[a-z0-9]+([.-][a-z0-9]+)*")
        val PASSWORD = SecretName("password")
        val PRESHARED_KEY = SecretName("preshared-key")
        val PRIVATE_KEY = SecretName("private-key")
        val KEY_PASSPHRASE = SecretName("key-passphrase")
        val WIREGUARD_PRIVATE_KEY = SecretName("wireguard.private-key")
        fun wireGuardPeerPsk(peer: Int) = SecretName("wireguard.peer.$peer.psk")

        /** Secret material lifted out of an .ovpn file, named after the directive it came from. */
        fun openVpn(directive: String) = SecretName("openvpn.$directive")
    }
}

/**
 * Holds a secret in memory. [toString] never reveals it and [close] wipes this copy.
 * The JVM may still hold other copies (for example text typed into a field), so wiping is best effort.
 */
class SecretValue private constructor(private val chars: CharArray) : AutoCloseable {
    val isBlank: Boolean get() = chars.all { it.isWhitespace() || it == '\u0000' }

    fun <T> use(block: (CharArray) -> T): T = block(chars)

    /** Like [use], and wipes this copy afterwards. */
    fun <T> consume(block: (CharArray) -> T): T = try { block(chars) } finally { close() }

    fun copy(): SecretValue = SecretValue(chars.copyOf())

    override fun close() = chars.fill('\u0000')

    override fun toString() = "SecretValue(hidden)"

    companion object {
        fun of(text: String) = SecretValue(text.toCharArray())
        fun of(chars: CharArray) = SecretValue(chars.copyOf())
    }
}
