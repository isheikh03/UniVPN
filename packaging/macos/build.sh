#!/bin/bash
# Builds UniVPN.app on Linux, as a .zip for each kind of Mac, into build/macos. Needs Docker, and downloads Java's parts for
# macOS the first time. A .dmg can only be made on a Mac, with dmg.sh. With "arm64" or "x64" it builds only that one.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
here="$root/packaging/macos"
version=$(sed -n 's/^univpn.version=//p' "$root/gradle.properties")
out="$root/build/macos"

# The Java for macOS, from Adoptium. It must be the same version as the one that Gradle uses.
java=25.0.5.1+2
tools="$root/build/macos-tools/$java"
fetch() { # name, address, checksum
  [ -d "$tools/$1" ] && return
  mkdir -p "$tools"; curl -sSfL -o "$tools/$1.tar.gz" "$2"
  echo "$3  $tools/$1.tar.gz" | sha256sum -c --quiet
  rm -rf "$tools/$1.new"; mkdir "$tools/$1.new"; tar -xzf "$tools/$1.tar.gz" -C "$tools/$1.new" --strip-components=1
  mv "$tools/$1.new" "$tools/$1"; rm "$tools/$1.tar.gz"
}
jmods="https://github.com/adoptium/temurin25-binaries/releases/download/jdk-${java/+/%2B}/OpenJDK25U-jmods"
fetch arm64 "${jmods}_aarch64_mac_hotspot_${java/+/_}.tar.gz" a0ed7960eb9c59bdbebfdb11597760ef76de4a2ac45487fa9cbeabf58ebe4e1a
fetch x64 "${jmods}_x64_mac_hotspot_${java/+/_}.tar.gz" e6bed093f82af7f89f010e2845a7ebb12659cd795495be342a546eccf157d3b8
# Signs programs for macOS without a Mac. It is only used here and isn't part of UniVPN.
fetch rcodesign https://github.com/indygreg/apple-platform-rs/releases/download/apple-codesign/0.29.0/apple-codesign-0.29.0-x86_64-unknown-linux-musl.tar.gz \
  dbe85cedd8ee4217b64e9a0e4c2aef92ab8bcaaa41f20bde99781ff02e600002

# The official WireGuard for the command line, which has no packages for macOS, so it is built here from its source. Go checks
# that the source is the published one, and the same source always gives the same program. Its licenses go along.
wireguard=v0.0.0-20250521234502-f333402bd9cb
go=golang:1.26-alpine@sha256:4d2cf55d41880773be5cf6ad35fbdd53d3555d44e476a7892594482eac973bbe
if [ ! -d "$tools/$wireguard" ]; then
  rm -rf "$tools/$wireguard.new"; mkdir -p "$tools/$wireguard.new"
  docker run --rm --tmpfs /tmp:exec -u "$(id -u):$(id -g)" -e HOME=/tmp -e GOPATH=/tmp/go -e GOCACHE=/tmp/cache -e CGO_ENABLED=0 -e GOOS=darwin \
    -v "$tools/$wireguard.new:/out" "$go" sh -euc '
      for kind in arm64 amd64; do
        GOARCH=$kind go install -trimpath -ldflags "-s -w -buildid=" "golang.zx2c4.com/wireguard@$0"
        cp "/tmp/go/bin/darwin_$kind/wireguard" "/out/wireguard-go-${kind/amd64/x64}"
      done
      { echo "wireguard-go is by its authors, and contains parts of Go and its additional libraries."
        for part in "/tmp/go/pkg/mod/golang.zx2c4.com/wireguard@$0" /usr/local/go /tmp/go/pkg/mod/golang.org/x/crypto@* /tmp/go/pkg/mod/golang.org/x/net@* /tmp/go/pkg/mod/golang.org/x/sys@*; do
          printf "\n\n===== %s =====\n\n" "${part##*/}"; cat "$part/LICENSE"
        done; } > /out/WireGuard-LICENSES.txt
      chmod -R u+w /tmp/go' "$wireguard"
  mv "$tools/$wireguard.new" "$tools/$wireguard"
fi

"$root/gradlew" -q -p "$root" :app:createDistributable :app:labClasspath
linux_java=$(dirname "$(dirname "$(cat "$root/app/build/lab/java")")")
grep -q "JAVA_RUNTIME_VERSION=\"$java" "$linux_java/release" || { echo "Gradle uses another Java than $java. Change the version in $0." >&2; exit 1; }
linux_app="$root/app/build/compose/binaries/main/app/UniVPN/lib/app"
skiko=$(tr ':' '\n' < "$root/app/build/lab/classpath" | grep -m1 'skiko-awt-runtime-all.*\.jar$')
signer=$(docker build -q -f "$here/Dockerfile" "$tools/rcodesign")
mkdir -p "$out"

for kind in ${1:-arm64 x64}; do
  work="$root/build/macos-work/$kind"; rm -rf "$work"
  contents="$work/UniVPN.app/Contents"; mkdir -p "$contents"/{MacOS,Resources,app/resources,runtime/Contents/MacOS}

  # The program is the same as on Linux, except for the graphics library. The launcher is the one that Java's own packager uses.
  cp "$linux_app"/*.jar "$contents/app/"
  "$root/packaging/slim.py" "Mac/$([ "$kind" = arm64 ] && echo aarch64 || echo x86_64)" "$contents/app"
  unzip -qo "$skiko" "libskiko-macos-$kind.dylib" -d "$contents/app"
  unzip -qp "$tools/$kind/jdk.jpackage.jmod" classes/jdk/jpackage/internal/resources/jpackageapplauncher > "$contents/MacOS/UniVPN" 2>/dev/null || [ -s "$contents/MacOS/UniVPN" ]
  cp "$tools/$wireguard/wireguard-go-$kind" "$contents/MacOS/wireguard-go"
  chmod 755 "$contents/MacOS/"*
  {
    echo '[Application]'
    # The order of the program's parts matters, so it is taken over.
    grep -E '^app\.(classpath|mainclass)=' "$linux_app/UniVPN.cfg"
    echo; echo '[JavaOptions]'
    printf 'java-options=%s\n' "-Djpackage.app-version=$version" '-Dcompose.application.resources.dir=$APPDIR/resources' -Dcompose.application.configure.swing.globals=true \
      '-Dskiko.library.path=$APPDIR' --enable-native-access=ALL-UNNAMED -Xmx384m -XX:-CreateCoredumpOnCrash \
      -Dapple.awt.application.appearance=system # The title bar follows the light or dark appearance.
  } > "$contents/app/UniVPN.cfg"

  "$linux_java/bin/jlink" --module-path "$tools/$kind" --output "$contents/runtime/Contents/Home" --strip-java-debug-attributes --no-header-files --no-man-pages --strip-native-commands \
    --add-modules java.base,java.desktop,java.logging,java.sql,java.naming,java.management,jdk.crypto.ec,jdk.security.auth,jdk.unsupported
  cp "$contents/runtime/Contents/Home/lib/libjli.dylib" "$contents/runtime/Contents/MacOS/"
  sed "s/@VERSION@/$version/" "$here/Info.plist" > "$contents/Info.plist"
  sed "s/@VERSION@/${java%%+*}/" "$here/Runtime-Info.plist" > "$contents/runtime/Contents/Info.plist"
  printf 'APPL????' > "$contents/PkgInfo"
  cp "$here/univpn.icns" "$contents/Resources/UniVPN.icns"
  cp "$root/packaging/THIRD-PARTY.txt" "$tools/$wireguard/WireGuard-LICENSES.txt" "$contents/Resources/"
  chmod -R u+w,go+rX,go-w "$work"

  # A signature without a name. Macs with Apple's own processors don't start a program that has none at all. It doesn't say who
  # made UniVPN, so macOS still warns: that needs a paid Apple account, see docs/ROADMAP.md.
  docker run --rm --network none --tmpfs /tmp -u "$(id -u):$(id -g)" -v "$work:/work" -v "$here/entitlements.plist:/entitlements.plist:ro" "$signer" \
    sign --code-signature-flags runtime --code-signature-flags Contents/MacOS/wireguard-go:runtime --entitlements-xml-file /entitlements.plist /work/UniVPN.app > "$work/sign.log" 2>&1 || { cat "$work/sign.log" >&2; exit 1; }
  signature=$(docker run --rm --network none -v "$work:/work:ro" "$signer" print-signature-info /work/UniVPN.app/Contents/MacOS/UniVPN)
  if grep -qE 'dyld-environment|cs\.debugger' <<< "$signature" || ! grep -q 'cs\.allow-jit' <<< "$signature"; then echo "The program has the wrong permissions." >&2; exit 1; fi
  docker run --rm --network none -v "$work:/work:ro" "$signer" print-signature-info /work/UniVPN.app/Contents/MacOS/wireguard-go | grep -q 'ADHOC | RUNTIME' || { echo "WireGuard was not signed." >&2; exit 1; }
  [ -s "$contents/_CodeSignature/CodeResources" ] || { echo "The program was not signed." >&2; exit 1; }

  zip="UniVPN-$version-mac-$kind.zip"; rm -f "$out/$zip"
  (cd "$work" && zip -9qry -X "$out/$zip" UniVPN.app)
  cd "$out"
  { grep -vF "$zip" SHA256SUMS 2>/dev/null || true; sha256sum "$zip"; } > SHA256SUMS.new && mv SHA256SUMS.new SHA256SUMS
  tail -1 SHA256SUMS
done
