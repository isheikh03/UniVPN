#!/bin/bash
# Packs the .msi of build.sh into UniVPN-<version>-setup.exe, in the same folder. build.sh calls it. Needs Docker.
set -eu
here=$(cd "$(dirname "$0")" && pwd); root="$here/../.."
out=${UNIVPN_PACKAGES:-$root/build/packages}
version=$(sed -n 's/^univpn.version=//p' "$root/gradle.properties")
exe="UniVPN-$version-setup.exe"
docker run --rm --network none -u "$(id -u):$(id -g)" -e HOME=/tmp -v "$here:/here:ro" -v "$out:/out" "$(docker build -q "$here")" bash -euc '
  msi="/out/UniVPN-$0.msi"
  product=$(msiinfo export "$msi" Property | tr -d "\r" | sed -n "s/^ProductCode\t//p"); [ -n "$product" ]
  makensis -V2 -WX -NOCD -DVERSION="$0" -DMSI="$msi" -DPRODUCT="$product" -DOUT="/out/$1" /here/setup.nsi' "$version" "$exe"
cd "$out"
{ grep -vF "$exe" SHA256SUMS 2>/dev/null || true; sha256sum "$exe"; } > SHA256SUMS.new && mv SHA256SUMS.new SHA256SUMS
tail -1 SHA256SUMS
