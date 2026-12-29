package app.univpn.platform

import java.nio.file.Files
import java.nio.file.Path

/** The certificate authorities that the computer's administrator trusts, as one PEM file. */
object SystemCertificates {
    private val PLACES = listOf(
        "/etc/ssl/certs/ca-certificates.crt", // Debian, Ubuntu, Arch
        "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem", // Fedora, Red Hat
        "/etc/ssl/ca-bundle.pem", // openSUSE
    ).map(Path::of)

    fun file(places: List<Path> = PLACES): Path? = places.firstOrNull(Files::isReadable)
}
