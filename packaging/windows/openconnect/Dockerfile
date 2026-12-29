# Compiles OpenConnect for Windows. Fedora is the only big distribution that maintains GnuTLS for Windows.
FROM fedora@sha256:a7d72ba2745b100a3351087472e5ee7b2450af7cf331e7673007e3817612839c
RUN dnf -y --setopt=install_weak_deps=False install mingw64-gcc mingw64-gnutls mingw64-libxml2 mingw64-zlib make pkgconf-pkg-config gettext diffutils file findutils tar gzip && dnf clean all
RUN useradd -m u
USER u
