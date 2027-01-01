#!/bin/bash
# The lab's three machines beyond the client. Chosen by the first argument:
#   router  passes traffic between the client and the "internet"
#   site    a website that answers with the visitor's address
#   vpn     every VPN server, with throwaway accounts: user "sam", password "right-Pass1", shared key "lab shared key"
set -u
case "$1" in
  router) python3 /lab/control.py router & exec dnsmasq --no-daemon --no-resolv --no-hosts --address=/vpn.lab.test/10.71.2.10 --address=/other.lab.test/10.71.2.10 --address=/site.lab.test/10.71.2.20 --address=/sstp.lab.test/10.71.2.11 --log-queries --log-facility=/var/log/dns.log ;;
  site)
    ip addr add 10.71.2.21/24 dev eth0
    dnsmasq --no-resolv --no-hosts --listen-address=10.71.2.21 --bind-interfaces --address=/custom.lab.test/10.71.2.20 --address=/site.lab.test/10.71.2.20
    ip route replace 10.71.1.0/24 via 10.71.2.2; ip -6 route replace fd71:1::/64 via fd71:2::2; exec python3 /lab/site.py ;;
esac

ip route replace 10.71.1.0/24 via 10.71.2.2; ip -6 route replace fd71:1::/64 via fd71:2::2
# A real server has a default route. Without one, replies to IKEv2 clients with narrow networks have nowhere to go.
ip route add 10.99.0.0/16 via 10.71.2.2
ip link add inside type dummy; ip addr add 10.99.0.1/32 dev inside; ip -6 addr add fd99::1/128 dev inside; ip link set inside up
iptables=$(command -v iptables-nft || command -v iptables)
$iptables -t nat -A POSTROUTING -s 10.99.0.0/16 -o eth0 -j MASQUERADE
ip6tables -t nat -A POSTROUTING -s fd99::/16 -o eth0 -j MASQUERADE

# --- certificates
mkdir -p /pki && cd /pki
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 30 -subj "/CN=Lab CA" -keyout ca.key -out ca.crt \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" 2>/dev/null
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 30 -subj "/CN=Other CA" -keyout other.key -out other.crt 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=vpn.lab.test" -keyout server.key -out server.csr 2>/dev/null
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -days 30 -out server.crt -extfile <(printf 'subjectAltName=DNS:vpn.lab.test,DNS:sstp.lab.test,IP:10.71.2.10\nextendedKeyUsage=serverAuth,1.3.6.1.5.5.8.2.2\nkeyUsage=digitalSignature,keyEncipherment') 2>/dev/null
cp ca.crt other.crt /out/; mkdir -p /out/sstp; cp server.crt server.key /out/sstp/

# --- IKEv2 with a password, L2TP/IPsec, IPsec with XAuth
cp ca.crt /etc/ipsec.d/cacerts/; cp server.crt /etc/ipsec.d/certs/; cp server.key /etc/ipsec.d/private/
cat > /etc/strongswan.d/lab.conf <<C
charon {
  # Windows names every CA that it trusts, which makes a longer message than the usual limit of 10000.
  max_packet = 60000
  # Tests start many connections from one address.
  dos_protection = no
  i_dont_care_about_security_and_use_aggressive_mode_psk = yes
  filelog {
    lab {
      path = /var/log/charon.log
      flush_line = yes
      default = 1
      cfg = 2
    }
  }
}
C
cat > /etc/ipsec.conf <<C
conn %default
  left=10.71.2.10
  right=%any
  auto=add
  dpdaction=clear
  dpddelay=30s
conn ikev2
  # Windows still asks for the old group modp1024 unless it is told otherwise.
  ike=aes256-sha256-modp2048,aes256-sha256-modp1024
  esp=aes256-sha256,aes256-sha1
  keyexchange=ikev2
  leftid=@vpn.lab.test
  leftcert=server.crt
  leftsendcert=always
  leftsubnet=0.0.0.0/0,::/0
  rightsourceip=10.99.1.0/24,fd99:1::/112
  rightdns=10.99.0.1
  rightauth=eap-mschapv2
  eap_identity=%any
conn l2tp
  keyexchange=ikev1
  type=transport
  authby=secret
  leftprotoport=17/1701
  rightprotoport=17/%any
  ike=aes256-sha1-modp2048,aes128-sha1-modp2048,aes256-sha256-modp2048,aes256-sha1-modp1024,aes128-sha1-modp1024!
  esp=aes256-sha1,aes128-sha1!
conn xauth
  keyexchange=ikev1
  aggressive=yes
  leftauth=psk
  rightauth=psk
  rightauth2=xauth
  leftsubnet=0.0.0.0/0
  rightsourceip=10.99.2.0/24
  rightdns=10.99.0.1
  ike=aes256-sha1-modp2048,aes128-sha1-modp2048,aes256-sha256-modp2048,aes256-sha1-modp1024,aes128-sha1-modp1024!
  esp=aes256-sha1,aes128-sha1,aes256-sha256!
C
cat > /etc/ipsec.secrets <<C
: RSA server.key
: PSK "lab shared key"
sam : EAP "right-Pass1"
sam : XAUTH "right-Pass1"
C
chmod 600 /etc/ipsec.secrets
ipsec start --nofork > /dev/null 2>&1 &

mkdir -p /var/run/xl2tpd
cat > /etc/xl2tpd/xl2tpd.conf <<C
[global]
port = 1701
[lns default]
ip range = 10.99.3.10-10.99.3.200
local ip = 10.99.3.1
require authentication = yes
pppoptfile = /etc/ppp/options.lab
C
cat > /etc/ppp/options.lab <<C
name lab
require-mschap-v2
ms-dns 10.99.0.1
mtu 1400
mru 1400
noccp
auth
logfile /var/log/pppd.log
C
echo 'sam * "right-Pass1" *' > /etc/ppp/chap-secrets; chmod 600 /etc/ppp/chap-secrets
xl2tpd -D > /var/log/xl2tpd.log 2>&1 &

# --- AnyConnect
echo -e 'right-Pass1\nright-Pass1' | ocpasswd -c /etc/ocserv/users sam 2>/dev/null
cat > /etc/ocserv/lab.conf <<C
auth = "plain[passwd=/etc/ocserv/users]"
tcp-port = 4443
udp-port = 4443
run-as-user = nobody
run-as-group = nogroup
socket-file = /run/ocserv.sock
use-occtl = true
occtl-socket-file = /run/occtl.sock
server-cert = /pki/server.crt
server-key = /pki/server.key
max-clients = 16
max-ban-score = 0
device = vpns
ipv4-network = 10.99.5.0
ipv4-netmask = 255.255.255.0
ipv6-network = fd99:5::/64
dns = 10.99.0.1
route = default
cisco-client-compat = true
dtls-legacy = true
isolate-workers = false
C
ocserv -f -c /etc/ocserv/lab.conf > /var/log/ocserv.log 2>&1 &
# The same with a one-time code after the password, on port 4444. The key is "12345678901234567890".
echo "HOTP/T30 sam - 3132333435363738393031323334353637383930" > /etc/ocserv/otp; chmod 600 /etc/ocserv/otp
sed -e 's/4443/4444/; s/^auth.*/auth = "plain[passwd=\/etc\/ocserv\/users,otp=\/etc\/ocserv\/otp]"/; s/ocserv\.sock/ocserv2.sock/; s/occtl\.sock/occtl2.sock/; s/device = vpns/device = vpno/' \
  -e 's/10.99.5.0/10.99.6.0/; s/fd99:5::/fd99:6::/' /etc/ocserv/lab.conf > /etc/ocserv/otp.conf
ocserv -f -c /etc/ocserv/otp.conf > /var/log/ocserv2.log 2>&1 &

# --- a stand-in for a Fortinet gateway, on port 4445
python3 /lab/fortinet.py > /var/log/fortinet.log 2>&1 &

# --- OpenVPN, IPv4 only, notices a lost connection quickly
cat > /pki/check.sh <<'C'
#!/bin/sh
[ "$(sed -n 1p "$1")" = sam ] && [ "$(sed -n 2p "$1")" = right-Pass1 ]
C
chmod 755 /pki/check.sh
cat > /pki/openvpn.conf <<C
dev tun
topology subnet
server 10.99.7.0 255.255.255.0
port 1194
proto udp4
ca /pki/ca.crt
cert /pki/server.crt
key /pki/server.key
dh none
verify-client-cert none
username-as-common-name
auth-user-pass-verify /pki/check.sh via-file
script-security 2
push "redirect-gateway def1"
push "dhcp-option DNS 10.99.0.1"
keepalive 2 8
C
openvpn --config /pki/openvpn.conf > /var/log/openvpn.log 2>&1 &
{ printf 'client\ndev tun\nproto udp\nremote vpn.lab.test 1194\nremote-cert-tls server\nauth-user-pass\n<ca>\n'; cat ca.crt; echo '</ca>'; } > /out/openvpn.ovpn

# --- OpenVPN the way a Sophos firewall sets it up: TCP, client certificates, a long certificate name, and a one-time code right after the password
openssl req -newkey rsa:2048 -nodes -subj "/C=GB/ST=Example/L=Example/O=Example Ltd/OU=OU/CN=Appliance_Certificate/emailAddress=it@example.com" -keyout sophos.key -out sophos.csr 2>/dev/null
openssl x509 -req -in sophos.csr -CA ca.crt -CAkey ca.key -days 30 -out sophos.crt -extfile <(printf 'extendedKeyUsage=serverAuth\nkeyUsage=digitalSignature,keyEncipherment') 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=sam" -keyout sam.key -out sam.csr 2>/dev/null
openssl x509 -req -in sam.csr -CA ca.crt -CAkey ca.key -days 30 -out sam.crt -extfile <(printf 'extendedKeyUsage=clientAuth\nkeyUsage=digitalSignature') 2>/dev/null
sed 's/right-Pass1/right-Pass1123456/' /pki/check.sh > /pki/check-code.sh; chmod 755 /pki/check-code.sh
sed -e 's/10\.99\.7\.0/10.99.10.0/; s/^port .*/port 8443/; s/^proto .*/proto tcp4-server/; s/server\.crt/sophos.crt/; s/server\.key/sophos.key/; s/check\.sh/check-code.sh/; /^verify-client-cert/d' \
  -e '$a data-ciphers AES-256-CBC\nauth SHA256' /pki/openvpn.conf > /pki/sophos.conf
openvpn --config /pki/sophos.conf > /var/log/sophos.log 2>&1 &
{
  printf 'client\ndev tun\nproto tcp\nverify-x509-name "C=GB, ST=Example, L=Example, O=Example Ltd, OU=OU, CN=Appliance_Certificate, emailAddress=it@example.com"\n'
  printf 'route remote_host 255.255.255.255 net_gateway\nresolv-retry infinite\nnobind\npersist-key\npersist-tun\n'
  for part in ca:ca.crt cert:sam.crt key:sam.key; do echo "<${part%%:*}>"; cat "${part#*:}"; echo "</${part%%:*}>"; done
  printf 'auth-user-pass\ncipher AES-256-CBC\nauth SHA256\n;can_save no\n;otp yes\nroute-delay 4\nverb 3\nreneg-sec 0\nremote vpn.lab.test 8443\n'
} > /out/sophos.ovpn

# --- OpenVPN that offers one network and drops everything else, like an AWS Client VPN endpoint with "split tunnel"
sed -e 's/10\.99\.7\.0/10.99.11.0/; s/^port .*/port 1195/; /^push/d; $a push "route 10.99.12.0 255.255.255.0"' /pki/openvpn.conf > /pki/office.conf
ip addr add 10.99.12.1/24 dev lo
iptables -I FORWARD -s 10.99.11.0/24 -j DROP
iptables -I INPUT -s 10.99.11.0/24 ! -d 10.99.12.0/24 -j DROP
openvpn --config /pki/office.conf > /var/log/office.log 2>&1 &
sed 's/ 1194$/ 1195/' /out/openvpn.ovpn > /out/office.ovpn

# --- WireGuard, IPv4 and IPv6
for name in server client; do wg genkey > "wg-$name.key"; wg pubkey < "wg-$name.key" > "wg-$name.pub"; done
ip link add wg0 type wireguard
wg set wg0 listen-port 51820 private-key wg-server.key peer "$(cat wg-client.pub)" allowed-ips 10.99.8.2/32,fd99:8::2/128
ip addr add 10.99.8.1/24 dev wg0; ip -6 addr add fd99:8::1/64 dev wg0; ip link set wg0 up
wireguard() { # file, addresses, allowed IPs
  printf '[Interface]\nPrivateKey = %s\nAddress = %s\nDNS = 10.99.0.1\n\n[Peer]\nPublicKey = %s\nAllowedIPs = %s\nEndpoint = vpn.lab.test:51820\n' \
    "$(cat wg-client.key)" "$2" "$(cat wg-server.pub)" "$3" > "/out/$1"
}
wireguard wireguard.conf "10.99.8.2/32, fd99:8::2/128" "0.0.0.0/0, ::/0"
wireguard wireguard4.conf "10.99.8.2/32" "0.0.0.0/0"

# --- names inside the VPN
dnsmasq --no-resolv --no-hosts --listen-address=10.99.0.1 --bind-interfaces --address=/inside.lab.test/10.99.0.1 --address=/site.lab.test/10.71.2.20 --log-queries --log-facility=/var/log/dns.log
python3 /lab/site.py &
python3 /lab/control.py vpn > /var/log/control.log 2>&1 &

chown -R "${OWNER:-0}" /out
for _ in $(seq 40); do ss -lntu | grep -q ':4443 ' && ss -lnt | grep -q ':4445 ' && ipsec status >/dev/null 2>&1 && break; sleep 0.25; done
touch /out/ready
exec sleep infinity
