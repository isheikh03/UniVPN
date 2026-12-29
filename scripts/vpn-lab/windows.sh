#!/bin/bash
# The VPN servers of the lab for a Windows client: runs as root in the Linux that Windows brings along (WSL 2).
# packaging/windows/vpn-lab.ps1 starts it. The servers are not hidden behind address translation, so Windows reaches them
# through routes: vpn 10.71.2.10 and sstp 10.71.2.11. It has none to the website at 10.71.2.20, which must be visited through the VPN.
set -eu
here=$(cd "$(dirname "$0")" && pwd); state=/var/lib/univpn-lab
if ! command -v dockerd >/dev/null; then apt-get update -qq; DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends docker.io docker-buildx iptables curl tcpdump >/dev/null; fi
if ! docker info >/dev/null 2>&1; then
  (setsid dockerd > /var/log/dockerd.log 2>&1 &)
  for _ in $(seq 60); do docker info >/dev/null 2>&1 && break; sleep 0.5; done
fi
for module in ppp_generic ppp_async ppp_synctty ppp_mppe ppp_deflate xfrm_user esp4 l2tp_ppp; do modprobe "$module" 2>/dev/null || echo "no kernel module $module"; done
echo "kernel $(uname -r), ppp: $(ls /dev/ppp 2>&1)"
mkdir -p "$state/out"
docker build -q -t univpn-lab-server "$here/server" >/dev/null
docker network create --subnet 10.71.2.0/24 --gateway 10.71.2.1 univpn-lab-wan >/dev/null
common="-d --cap-add NET_ADMIN --cap-add NET_RAW --device /dev/net/tun"
ppp=$([ -e /dev/ppp ] && echo "--device /dev/ppp" || true)
docker run $common $ppp --sysctl net.ipv4.ip_forward=1 --name univpn-lab-vpn --network univpn-lab-wan --ip 10.71.2.10 -v "$state/out:/out" univpn-lab-server vpn >/dev/null
docker run $common --name univpn-lab-web --network univpn-lab-wan --ip 10.71.2.20 --entrypoint python3 univpn-lab-server /lab/site.py >/dev/null
for _ in $(seq 80); do [ -e "$state/out/ready" ] && break; sleep 0.5; done
docker run -d --cap-add NET_ADMIN --name univpn-lab-sstp --network univpn-lab-wan --ip 10.71.2.11 -v "$state/out/sstp:/pki:ro" softethervpn/vpnserver:stable >/dev/null
# Docker only lets in what it was told to publish.
iptables -P FORWARD ACCEPT; iptables -I DOCKER-USER -j ACCEPT; iptables -t raw -F PREROUTING 2>/dev/null || true; iptables -I FORWARD -j ACCEPT
# The server must see the real address of the client.
iptables -t nat -I POSTROUTING -d 10.71.2.0/24 -j ACCEPT
for _ in $(seq 40); do
  docker exec -i univpn-lab-sstp sh -c 'cat > /tmp/in; vpncmd localhost:443 /SERVER /IN:/tmp/in' > /tmp/sstp.log <<C && break
Hub DEFAULT
UserCreate sam /GROUP:none /REALNAME:none /NOTE:none
UserPasswordSet sam /PASSWORD:right-Pass1
SecureNatHostSet /MAC:none /IP:10.99.4.1 /MASK:255.255.255.0
DhcpSet /START:10.99.4.10 /END:10.99.4.200 /MASK:255.255.255.0 /EXPIRE:7200 /GW:10.99.4.1 /DNS:10.99.4.1 /DNS2:none /DOMAIN:none /LOG:no
SecureNatEnable
ServerCertSet /LOADCERT:/pki/server.crt /LOADKEY:/pki/server.key
SstpEnable yes
C
  sleep 0.5
done
echo "servers: $(docker ps --format '{{.Names}}' | tr '\n' ' ')"
docker exec univpn-lab-vpn ipsec statusall 2>&1 | head -2
# IPsec needs this from the kernel.
docker exec univpn-lab-vpn sh -c 'ip xfrm state add src 192.0.2.1 dst 192.0.2.2 proto esp spi 1 mode transport enc "cbc(aes)" 0x00112233445566778899aabbccddeeff auth "hmac(sha1)" 0x00112233445566778899aabbccddeeff00112233 && ip xfrm state flush && echo "IPsec works in this kernel"; ls -la /dev/ppp' 2>&1
