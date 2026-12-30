#!/bin/bash
# Compiles OpenConnect for Windows from its signed source into build/windows-openconnect. Needs Docker.
# There is no current official one. packaging/windows/build.sh puts the result into the installer, and source.sh collects the source that belongs to it.
set -eu
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../../.." && pwd)
work="$root/build/windows-tools/openconnect"; out="$root/build/windows-openconnect"
fetch() { # name, address, checksum
  [ -f "$work/$1" ] || { mkdir -p "$work"; curl -sSfL -o "$work/$1.new" "$2"; mv "$work/$1.new" "$work/$1"; }
  echo "$3  $work/$1" | sha256sum -c --quiet
}
# Its signature by the maintainer (BE07 D9FD 5480 9AB2 C4B0  FF5F 6376 2CDA 67E2 F359) was checked when this sum was written down.
fetch openconnect.tar.gz https://www.infradead.org/openconnect/download/openconnect-9.21.tar.gz 5b32369467db6e5f317aa1ed12cfcbb81ed00bdbc765450b6bfcbdc300944a58
# The sum is on the website of its makers.
fetch wintun.zip https://www.wintun.net/builds/wintun-0.14.1.zip 07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51
cp "$here/compile.sh" "$work/"; chmod -R a+rX "$work"

image=$(docker build -q "$here")
name="univpn-openconnect-build-$$"; trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
docker run --name "$name" --network none -v "$work:/in:ro" "$image" bash /in/compile.sh
rm -rf "$out"; docker cp -q "$name:/home/u/out" "$out"
unzip -qoj "$work/wintun.zip" wintun/bin/amd64/wintun.dll -d "$out"
unzip -qp "$work/wintun.zip" wintun/LICENSE.txt > "$out/licences/Wintun.txt"
cp "$here/network.js" "$out/"
for file in openconnect.exe wintun.dll network.js licences/README.txt; do [ -s "$out/$file" ] || { echo "Missing: $file" >&2; exit 1; }; done
ls -l "$out"
