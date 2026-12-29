#!/bin/bash
# Builds the .deb, the .rpm and the AppImage from the same files, into build/packages. Needs Docker.
# With UNIVPN_PACKAGES=<full path of a folder> they go there, so that a trial build leaves the published files alone.
# With UNIVPN_SIGNING_KEY=<GPG key> it also signs the list of checksums.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
out=${UNIVPN_PACKAGES:-$root/build/packages}
version=$(sed -n 's/^univpn.version=//p' "$root/gradle.properties")
"$root/gradlew" -q -p "$root" :app:createDistributable :app:labClasspath
work="$root/build/linux-work"; rm -rf "$work"; mkdir -p "$work"
cp -r "$root/app/build/compose/binaries/main/app/UniVPN" "$work/app"
"$root/packaging/slim.py" Linux/x86_64 "$work/app/lib/app"
image=$(docker build -q "$root/packaging/linux")
mkdir -p "$out"
docker run --rm --network none -u "$(id -u):$(id -g)" -e HOME=/tmp -e VERSION="$version" -e SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-$(date -d "$(date +%F)" +%s)}" \
  -v "$root/packaging:/packaging:ro" -v "$work/app:/app:ro" -v "$out:/out" "$image" bash /packaging/linux/package.sh
cd "$out" && ls -1 "univpn_${version}_amd64.deb" "univpn-$version-1.x86_64.rpm" "UniVPN-$version-x86_64.AppImage" | xargs sha256sum | tee SHA256SUMS
rm -f SHA256SUMS.asc
if [ -n "${UNIVPN_SIGNING_KEY:-}" ]; then gpg --armor --detach-sign --local-user "$UNIVPN_SIGNING_KEY" SHA256SUMS && echo "Signed: SHA256SUMS.asc"; fi
