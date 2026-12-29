#!/bin/bash
# Runs inside the container of build.sh. /in has the sources, and the result goes to ~/out.
set -euo pipefail
host=x86_64-w64-mingw32; bin=/usr/$host/sys-root/mingw/bin
cd ~; tar xf /in/openconnect.tar.gz; cd openconnect-*/
# The script and the network adapter are ours to add, so nothing is downloaded here.
mingw64-configure --disable-nls --disable-shared --enable-static --with-gnutls --without-openssl --without-libproxy --without-stoken --without-libpcsclite \
  --without-gssapi --without-java --disable-docs --with-vpnc-script=network.js > ~/configure.log 2>&1 || { tail -40 ~/configure.log; exit 1; }
make -j"$(nproc)" openconnect.exe > ~/make.log 2>&1 || { tail -40 ~/make.log; exit 1; }
mkdir -p ~/out/licences; exe=openconnect.exe; [ -f .libs/openconnect.exe ] && exe=.libs/openconnect.exe
cp "$exe" ~/out/openconnect.exe; $host-strip ~/out/openconnect.exe
# Every library that it needs and that Windows doesn't have, and what those need.
todo=(~/out/openconnect.exe)
while [ ${#todo[@]} -gt 0 ]; do
  file=${todo[0]}; todo=("${todo[@]:1}")
  for name in $($host-objdump -p "$file" | sed -n 's/^\s*DLL Name: //p'); do
    if [ -f "$bin/$name" ] && [ ! -f ~/out/"$name" ]; then cp "$bin/$name" ~/out/; todo+=("$bin/$name"); fi
  done
done
cp COPYING.LGPL ~/out/licences/OpenConnect-LGPL-2.1.txt
{
  echo "OpenConnect and its libraries. Each is a separate file here, unchanged, and can be replaced by your own version."
  echo; echo "  $(basename "$PWD")  -  LGPL-2.1  -  https://www.infradead.org/openconnect/"
  for name in $(cd ~/out && ls -- *.dll); do rpm -qf --qf '  %{NAME} %{VERSION}-%{RELEASE}  -  %{LICENSE}  -  %{SOURCERPM}\n' "$bin/$name"; done | sort -u
  echo "  wintun 0.14.1  -  Prebuilt Binaries License (Wintun.txt)  -  https://www.wintun.net/"
  echo; echo "The sources of the libraries are the named .src.rpm files of Fedora $(. /etc/os-release; echo "$VERSION_ID"): https://koji.fedoraproject.org/koji/"
} > ~/out/licences/README.txt
for name in $(cd ~/out && ls -- *.dll); do
  package=$(rpm -qf --qf '%{NAME}\n' "$bin/$name")
  for text in $(rpm -q --licensefiles "$package") ; do [ -f "$text" ] && cp "$text" ~/out/licences/"$package-$(basename "$text").txt"; done
done
true
