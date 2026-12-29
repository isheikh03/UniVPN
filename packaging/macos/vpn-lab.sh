#!/bin/bash
# Connects the UniVPN of build.sh to a WireGuard and an OpenVPN server on the same Mac, through macOS's own question for
# administrator rights. For a throwaway Mac only: from then on, that question is answered with yes, without a password.
set -euo pipefail
[ "${GITHUB_ACTIONS:-}" = true ] || { echo "This changes the security settings of the Mac. It only runs on GitHub." >&2; exit 1; }
root=$(cd "$(dirname "$0")/../.." && pwd)
lab="$root/build/macos-lab"; rm -rf "$lab"; mkdir -p "$lab"; chmod 700 "$lab"
apps=/Applications/UniVPN-lab
kind=$([ "$(uname -m)" = arm64 ] && echo arm64 || echo x64)
sudo -n true
sudo mkdir "$apps"; sudo chown "$(id -u)" "$apps"
ditto -xk "$root"/build/macos/UniVPN-*-mac-"$kind".zip "$apps"
HOMEBREW_NO_AUTO_UPDATE=1 brew install -q openvpn wireguard-tools
sudo security authorizationdb write system.privilege.admin allow
cleanup() { sudo pkill -f "$lab/server.conf" || true; sudo pkill -f "$apps" || true; sudo rm -rf "$apps"; }
trap cleanup EXIT

# WireGuard. The two ends are on the same computer, so only what the server doesn't answer itself goes through the tunnel.
wg genkey > "$lab/server.key"; wg genkey > "$lab/client.key"
wg pubkey < "$lab/server.key" > "$lab/server.pub"; wg pubkey < "$lab/client.key" > "$lab/client.pub"
sudo WG_TUN_NAME_FILE="$lab/server.name" "$apps/UniVPN.app/Contents/MacOS/wireguard-go" -f utun > "$lab/wireguard.log" 2>&1 &
for _ in $(seq 50); do sudo test -s "$lab/server.name" && break; sleep 0.1; done
device=$(sudo cat "$lab/server.name"); sleep 0.5
sudo wg set "$device" private-key "$lab/server.key" listen-port 51999 peer "$(cat "$lab/client.pub")" allowed-ips 10.77.0.2/32
sudo ifconfig "$device" inet 10.77.0.1/32 10.77.0.1 up

# OpenVPN.
openssl req -x509 -newkey rsa:2048 -nodes -keyout "$lab/tls.key" -out "$lab/tls.crt" -days 2 -subj /CN=server -addext keyUsage=digitalSignature,keyCertSign 2> /dev/null
printf '#!/bin/sh\n{ read -r u; read -r p; } < "$1"\n[ "$u" = tester ] && [ "$p" = secret ]\n' > "$lab/check.sh"; chmod 755 "$lab/check.sh"
cat > "$lab/server.conf" <<CONF
mode server
tls-server
dev null
ifconfig-noexec
proto udp4
local 127.0.0.1
port 11999
ca $lab/tls.crt
cert $lab/tls.crt
key $lab/tls.key
dh none
verify-client-cert none
username-as-common-name
script-security 2
auth-user-pass-verify $lab/check.sh via-file
topology subnet
push "topology subnet"
push "ifconfig 10.78.0.2 255.255.255.0"
push "route-gateway 10.78.0.1"
push "route 10.79.0.0 255.255.0.0"
push "dhcp-option DNS 10.78.0.1"
push "dhcp-option DOMAIN lab.example"
keepalive 1 10
CONF
sudo "$(brew --prefix)/sbin/openvpn" --config "$lab/server.conf" > "$lab/openvpn.log" 2>&1 &
sleep 2

result=0
UNIVPN_LAB="$lab" UNIVPN_LAB_APP="$apps/UniVPN.app/Contents/MacOS/UniVPN" "$root/gradlew" -p "$root" :app:test --tests '*MacVpnTest*' || result=$?
if [ $result != 0 ]; then for log in wireguard openvpn; do echo "$log:"; tail -30 "$lab/$log.log"; done; fi
exit $result
