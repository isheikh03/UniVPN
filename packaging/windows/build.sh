#!/bin/bash
# Builds the Windows installer on Linux, as .msi and .exe, into build/packages. Needs Docker, and downloads the Java for Windows the first time.
# UNIVPN_PACKAGES=<full path> chooses another folder, so that a trial build leaves the published files alone.
# On Windows itself, `gradlew :app:packageMsi` makes one too.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
here="$root/packaging/windows"
out=${UNIVPN_PACKAGES:-$root/build/packages}
version=$(sed -n 's/^univpn.version=//p' "$root/gradle.properties")

# The Java for Windows, from Adoptium. It must be the same version as the one that Gradle uses.
java=25.0.5.1+2
base="https://github.com/adoptium/temurin25-binaries/releases/download/jdk-${java/+/%2B}"
tools="$root/build/windows-tools/$java"
fetch() {
  [ -d "$tools/$1" ] && return
  mkdir -p "$tools"; curl -sSfL -o "$tools/$1.zip" "$base/$2"
  echo "$3  $tools/$1.zip" | sha256sum -c --quiet
  rm -rf "$tools/$1.new"; unzip -q "$tools/$1.zip" -d "$tools/$1.new"; mv "$tools/$1.new" "$tools/$1"; rm "$tools/$1.zip"
}
fetch jdk "OpenJDK25U-jdk_x64_windows_hotspot_${java/+/_}.zip" 849d380ab0a64d9098e7d3a2de28beb73841c3b255c8284f019ccd8748c5eb5b
fetch jmods "OpenJDK25U-jmods_x64_windows_hotspot_${java/+/_}.zip" 27262773630249d4173336a35dd8c10636f18a167a648b1dede6380c07d0f39e

"$root/gradlew" -q -p "$root" :app:createDistributable :app:labClasspath
linux_java=$(dirname "$(dirname "$(cat "$root/app/build/lab/java")")")
grep -q "JAVA_RUNTIME_VERSION=\"$java" "$linux_java/release" || { echo "Gradle uses another Java than $java. Change the version in $0." >&2; exit 1; }

# The program is the same as on Linux, except for the graphics library.
work="$root/build/windows-work"; rm -rf "$work"; mkdir -p "$work/input/resources" "$out"
cp "$root"/app/build/compose/binaries/main/app/UniVPN/lib/app/*.jar "$work/input/"
"$root/packaging/slim.py" Windows/x86_64 "$work/input"
skiko=$(tr ':' '\n' < "$root/app/build/lab/classpath" | grep -m1 'skiko-awt-runtime-all.*\.jar$')
unzip -qo "$skiko" skiko-windows-x64.dll skiko-windows-x64.dll.sha256 icudtl.dat -d "$work/input"
"$linux_java/bin/jlink" --module-path "$tools/jmods/jdk-$java-jmods" --output "$work/runtime" --strip-java-debug-attributes --no-header-files --no-man-pages --strip-native-commands \
  --add-modules java.base,java.desktop,java.logging,java.sql,java.naming,java.management,jdk.crypto.ec,jdk.crypto.mscapi,jdk.security.auth,jdk.unsupported
find "$work/runtime" -name '*.lib' -delete # Only for compiling programs in C.
cp "$here/univpn.ico" "$here/univpn.wxs" "$here/package.sh" "$root/packaging/THIRD-PARTY.txt" "$work/"
# Programs by others that UniVPN runs, so that users don't have to install them.
"$here/programs.sh"
cp -r "$root"/build/windows-programs/{wireguard,shadowsocks} "$work/"
# UniVPN's own service, which remembers the permission for what needs administrator rights.
"$here/service/build.sh"
mkdir "$work/service"; cp "$root/build/windows-service/univpn-service.exe" "$work/service/"
# The licence of OpenConnect wants its source next to the installer, so that is made here too. UNIVPN_OPENCONNECT=0 leaves both out.
if [ "${UNIVPN_OPENCONNECT:-1}" = 1 ]; then
  [ -s "$root/build/windows-openconnect/openconnect.exe" ] || "$here/openconnect/build.sh"
  cp -r "$root/build/windows-openconnect" "$work/openconnect"
  "$here/openconnect/source.sh" "$out/UniVPN-$version-openconnect-source.zip"
fi
chmod -R a+rX "$work"

image=$(docker build -q "$here")
name="univpn-windows-build-$$"; trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
docker run --name "$name" --network none -e VERSION="$version" -v "$work:/work:ro" -v "$tools/jdk/jdk-$java:/jdk:ro" "$image" bash /work/package.sh
docker cp -q "$name:/tmp/UniVPN-$version.msi" "$out/"
cd "$out"
# Next to the Linux packages in the list, if packaging/linux/build.sh made one.
{ grep -vE '\.msi$|openconnect-source' SHA256SUMS 2>/dev/null || true; sha256sum "UniVPN-$version.msi"; [ "${UNIVPN_OPENCONNECT:-1}" != 1 ] || sha256sum "UniVPN-$version-openconnect-source.zip"; } > SHA256SUMS.new && mv SHA256SUMS.new SHA256SUMS
grep -E '\.msi$|openconnect-source' SHA256SUMS
UNIVPN_PACKAGES="$out" "$here/setup.sh"
