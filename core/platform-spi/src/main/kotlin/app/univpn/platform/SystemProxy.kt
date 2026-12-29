package app.univpn.platform

/** The desktop's proxy setting, which browsers and many other programs follow. */
interface SystemProxy {
    /** Null when supported; otherwise the reason it is not. */
    val unavailableReason: String?

    /**
     * Points the setting to a proxy on this computer that speaks SOCKS5 and HTTP. Closing the result
     * restores the previous values, which must also happen when UniVPN crashes.
     */
    suspend fun use(port: Int): AutoCloseable

    /** Restores what a session left behind when the computer lost power. */
    suspend fun recover()
}
