#!/bin/sh
# Runs inside the test container: creates throwaway keys, writes client files to /out and answers on 10.213.78.1.
set -eu
umask 077
mkdir -p /wg && cd /wg
ip=$(hostname -i | cut -d' ' -f1)
for name in server client other; do wg genkey > "$name.key"; wg pubkey < "$name.key" > "$name.pub"; done
wg genpsk > shared.key

ip link add wg0 type wireguard
wg set wg0 listen-port 51820 private-key server.key \
  peer "$(cat client.pub)" preshared-key shared.key allowed-ips 10.213.78.2/32,fd77:78::2/128
ip addr add 10.213.78.1/24 dev wg0
ip addr add fd77:78::1/64 dev wg0 2>/dev/null || true
ip link set wg0 up

client() { # file, server public key, extra peer line
  cat > "/out/$1" <<C
[Interface]
PrivateKey = $(cat client.key)
Address = 10.213.78.2/32, fd77:78::2/128

[Peer]
PublicKey = $2
PresharedKey = $(cat shared.key)
AllowedIPs = 10.213.78.0/24, fd77:78::/64
Endpoint = $ip:51820
$3
C
}
client good.conf "$(cat server.pub)" ""
client keepalive.conf "$(cat server.pub)" "PersistentKeepalive = 5"
client wrong-key.conf "$(cat other.pub)" ""
chown -R "${OWNER:-0}" /out
touch /out/ready
exec sleep infinity
