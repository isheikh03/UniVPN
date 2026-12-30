#!/bin/bash
# Gets the official WireGuard for Windows and Shadowsocks, with the licences of everything inside them, into build/windows-programs.
# build.sh calls it and puts them into the installer. Needs Docker, and downloads much source the first time, only for the licences.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd)
work="$root/build/windows-tools/programs"; out="$root/build/windows-programs"
wireguard=1.1.1; shadowsocks=1.25.0
stamp="$wireguard $shadowsocks $(sha256sum "$0" | cut -c1-16)"
[ "$(cat "$out/.stamp" 2>/dev/null)" = "$stamp" ] && exit
fetch() { # name, address, checksum
  [ -f "$work/$1" ] || { mkdir -p "$work"; curl -sSfL -o "$work/$1.new" "$2"; mv "$work/$1.new" "$work/$1"; }
  echo "$3  $work/$1" | sha256sum -c --quiet
}
# The programs as their makers publish them, with their signatures. The same sums are in vpn-clients.ps1, whose tests connect with them.
fetch wireguard.msi "https://download.wireguard.com/windows-client/wireguard-amd64-$wireguard.msi" 7bfed60ad61b785c914b38b61555a975488e1d3ec472dbfb2fcdf498fca75242
fetch shadowsocks.zip "https://github.com/shadowsocks/shadowsocks-rust/releases/download/v$shadowsocks/shadowsocks-v$shadowsocks.x86_64-pc-windows-msvc.zip" 882151ea5c52941d4a3360ebd12c74c6d6bd1b599596089ef1811b379c705666
fetch wireguard-src.tar.gz "https://github.com/WireGuard/wireguard-windows/archive/refs/tags/v$wireguard.tar.gz" caa6377b40565bb38573ad9eb183fa917e2a8fdc267eea331255bac48c70a3ab
fetch shadowsocks-src.tar.gz "https://github.com/shadowsocks/shadowsocks-rust/archive/refs/tags/v$shadowsocks.tar.gz" 477a525e9b11d4c90ded6629552548d00a32675ec6f6f18ee45c98447e54b5f3
# wireguard.exe holds a finished wireguard.dll with a licence of its own.
fetch wireguard-nt.zip https://download.wireguard.com/wireguard-nt/wireguard-nt-1.1.zip dceb30a9bc4be48cce0f74160fc88a585a2c2627366e8f846fc6658f9038dace

rm -rf "$out"; mkdir -p "$out"/{wireguard,shadowsocks}
unzip -qj "$work/shadowsocks.zip" sslocal.exe -d "$out/shadowsocks"
# Without wg.exe, which has a stricter licence and isn't needed.
docker run --rm --network none -u "$(id -u):$(id -g)" -v "$work:/in:ro" -v "$out:/out" "$(docker build -q "$here")" sh -euc 'mkdir /tmp/x; cd /tmp/x; msiextract /in/wireguard.msi >/dev/null; cp WireGuard/wireguard.exe /out/wireguard/'

# The licence of each part, and each text only once.
collect='
  list() { # folder with one folder for each part
    cd "$1"; mkdir -p /tmp/texts
    find . -type f \( -iname "licen[sc]e*" -o -iname "copying*" -o -iname "notice*" -o -iname "unlicense*" -o -iname "copyright*" \) ! -name "*.go" ! -name "*.rs" ! -name "*.html" | sort | while read -r file; do
      sum=$(sha256sum "$file" | cut -c1-64); cp "$file" "/tmp/texts/$sum"; echo "${file#./}" >> "/tmp/texts/$sum.names"
    done
    for names in /tmp/texts/*.names; do printf "\n\n===== %s =====\n\n" "$(paste -sd, "$names" | sed "s/,/, /g")"; cat "${names%.names}"; done
  }'
docker run --rm --tmpfs /tmp:exec -u "$(id -u):$(id -g)" -e HOME=/tmp -e GOPATH=/tmp/go -e GOFLAGS=-modcacherw -v "$work:/in:ro" golang:1.26-alpine@sha256:4d2cf55d41880773be5cf6ad35fbdd53d3555d44e476a7892594482eac973bbe sh -euc "$collect"'
  mkdir /tmp/src; tar xzf /in/wireguard-src.tar.gz -C /tmp/src --strip-components=1; cd /tmp/src
  GOOS=windows go mod vendor >&2; mkdir -p vendor/go vendor/wireguard-windows; cp /usr/local/go/LICENSE vendor/go/; cp COPYING vendor/wireguard-windows/
  echo "WireGuard for Windows is by WireGuard LLC, and unchanged. It contains parts of Go and these libraries. \"WireGuard\" is a registered trademark of Jason A. Donenfeld."
  list /tmp/src/vendor' > "$out/wireguard/LICENSES.txt"
{ printf '\n\n===== wireguard.dll, which is inside wireguard.exe =====\n\n'; unzip -p "$work/wireguard-nt.zip" wireguard-nt/LICENSE.txt; } >> "$out/wireguard/LICENSES.txt"
docker run --rm --tmpfs /tmp:exec,size=6g -u "$(id -u):$(id -g)" -e HOME=/tmp -e CARGO_HOME=/tmp/cargo -v "$work:/in:ro" rust:1-alpine@sha256:8d4d01b8a90fa378730b35ca7a07c6dae02c95a3b4ca5e4905807206f26ae997 sh -euc "$collect"'
  mkdir /tmp/src; tar xzf /in/shadowsocks-src.tar.gz -C /tmp/src --strip-components=1; cd /tmp/src
  cargo vendor --locked --versioned-dirs /tmp/vendor >/dev/null 2>/tmp/log || { tail -20 /tmp/log >&2; exit 1; }
  mkdir /tmp/vendor/shadowsocks-rust; cp LICENSE /tmp/vendor/shadowsocks-rust/
  echo "Shadowsocks (sslocal.exe of shadowsocks-rust) is by its authors, and unchanged. It contains libraries from this list, unchanged too."
  echo "The source of each is at https://crates.io/crates/<name>, also that of option-ext, which its licence (MPL-2.0) asks to say."; echo
  cargo tree --locked --offline --config "source.crates-io.replace-with=\"v\"" --config "source.v.directory=\"/tmp/vendor\"" --all-features --target all -e normal --prefix none -f "  {p}  -  {l}" 2>/tmp/log | sed "s/ (\*)$//; s/ (proc-macro)//; s/ (\/tmp[^)]*)//" | sort -u > /tmp/parts
  grep -q option-ext /tmp/parts || { tail -20 /tmp/log >&2; exit 1; }
  cat /tmp/parts
  list /tmp/vendor' > "$out/shadowsocks/LICENSES.txt"
for file in wireguard/wireguard.exe shadowsocks/sslocal.exe wireguard/LICENSES.txt shadowsocks/LICENSES.txt; do [ -s "$out/$file" ] || { echo "Missing: $file" >&2; exit 1; }; done
echo "$stamp" > "$out/.stamp"
