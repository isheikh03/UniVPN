package app.univpn.domain

/** How UniVPN treats each OpenVPN directive of a profile. The importer drops everything that isn't listed here, with a notice. */
object OpenVpnDirectives {
    /** Run programs, load code, change the working environment or open a control channel. */
    val BLOCKED = setOf(
        "up", "down", "route-up", "route-pre-down", "ipchange", "client-connect", "client-disconnect",
        "client-crresponse", "learn-address", "auth-user-pass-verify", "tls-verify", "tls-crypt-v2-verify",
        "plugin", "iproute", "config", "cd", "chroot", "engine", "providers", "pkcs11-providers",
        "management", "management-client", "management-hold", "management-query-passwords",
        "management-query-remote", "management-query-proxy", "management-external-key", "management-external-cert",
        "management-up-down", "management-log-cache", "management-client-user", "management-client-group",
        "management-client-auth", "management-forget-disconnect", "management-signal",
    )

    val SERVER_ONLY = setOf("server", "server-ipv6", "server-bridge", "tls-server", "ifconfig-pool", "client-config-dir", "push")

    /** Harmless, but UniVPN decides these itself. */
    val MANAGED = setOf(
        "daemon", "log", "log-append", "status", "status-version", "writepid", "user", "group", "nice", "syslog",
        "suppress-timestamps", "machine-readable-output", "tmp-dir", "askpass", "up-restart", "up-delay",
        "script-security", "route-method", "register-dns", "block-outside-dns", "windows-driver", "service",
        "show-net-up", "dev-node", "ip-win32", "tap-sleep", "setenv-safe", "echo", "mlock",
    )

    val ALLOWED = setOf(
        "client", "dev", "dev-type", "proto", "remote", "remote-random", "remote-random-hostname", "resolv-retry",
        "nobind", "persist-key", "persist-tun", "persist-remote-ip", "persist-local-ip", "cipher", "data-ciphers",
        "data-ciphers-fallback", "ncp-ciphers", "ncp-disable", "auth", "auth-nocache", "auth-retry", "verb", "mute",
        "mute-replay-warnings", "comp-lzo", "comp-noadapt", "compress", "allow-compression", "key-direction",
        "remote-cert-tls", "remote-cert-ku", "remote-cert-eku", "ns-cert-type", "verify-x509-name", "tls-client",
        "tls-version-min", "tls-version-max", "tls-cipher", "tls-ciphersuites", "tls-groups", "ecdh-curve",
        "tls-cert-profile", "tls-timeout", "tls-exit", "reneg-sec", "reneg-bytes", "reneg-pkts", "hand-window",
        "tran-window", "ping", "ping-restart", "ping-exit", "ping-timer-rem", "keepalive", "explicit-exit-notify",
        "redirect-gateway", "redirect-private", "route", "route-ipv6", "route-metric", "route-ipv6-gateway",
        "route-delay", "route-nopull", "route-gateway", "pull", "pull-filter", "ifconfig", "ifconfig-ipv6",
        "ifconfig-nowarn", "topology", "tun-mtu", "tun-mtu-extra", "tun-mtu-max", "link-mtu", "mssfix", "fragment",
        "mtu-disc", "mtu-test", "sndbuf", "rcvbuf", "socket-flags", "txqueuelen", "port", "lport", "rport", "local",
        "bind", "float", "connect-retry", "connect-retry-max", "connect-timeout", "server-poll-timeout",
        "dhcp-option", "dns", "block-ipv6", "tun-ipv6", "http-proxy", "http-proxy-option", "http-proxy-retry",
        "http-proxy-timeout", "socks-proxy", "socks-proxy-retry", "fast-io", "push-peer-info", "peer-fingerprint",
        "static-challenge", "inactive", "session-timeout", "replay-window", "passtos", "ignore-unknown-option",
        "disable-dco", "key-method", "mode", "disable-occ", "shaper", "setenv",
    )

    /** Directives whose argument is a file, or that appear as an inline block. True marks secret content. */
    val FILES = mapOf(
        "ca" to false, "cert" to false, "extra-certs" to false, "dh" to false, "crl-verify" to false,
        "key" to true, "pkcs12" to true, "tls-auth" to true, "tls-crypt" to true, "tls-crypt-v2" to true, "secret" to true,
    )
}
