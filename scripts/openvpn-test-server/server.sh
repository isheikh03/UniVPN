#!/bin/sh
# Runs inside the test container: creates throwaway keys, writes client files to /out and starts OpenVPN.
set -eu
umask 077
mkdir -p /pki && cd /pki
ip=$(hostname -i | cut -d' ' -f1)

openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 2 -subj "/CN=UniVPN Test CA" \
  -addext "basicConstraints=critical,CA:TRUE" -keyout ca.key -out ca.crt 2>/dev/null
issue() { # name, extended key usage
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -subj "/CN=$1" -keyout "$1.key" -out "$1.csr" 2>/dev/null
  printf 'basicConstraints=CA:FALSE\nkeyUsage=digitalSignature\nextendedKeyUsage=%s\n' "$2" > "$1.ext"
  openssl x509 -req -in "$1.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -days 2 -extfile "$1.ext" -out "$1.crt" 2>/dev/null
}
issue server serverAuth
issue client clientAuth
openssl pkcs8 -topk8 -in client.key -out client-locked.key -passout pass:key-secret
openssl pkcs12 -export -in client.crt -inkey client.key -certfile ca.crt -passout pass:key-secret -out client.p12
openvpn --genkey secret tls-crypt.key

# Accepts the client certificate alone, tester/right-password, and mfa/right-password with the challenge response 123456.
cat > check.sh <<'S'
#!/bin/sh
user=$(sed -n 1p "$1"); pass=$(sed -n 2p "$1")
[ -z "$user" ] && [ "$common_name" = client ] && exit 0
[ "$user" = tester ] && [ "$pass" = right-password ] && exit 0
[ "$user" = mfa ] && [ "$pass" = "SCRV1:$(printf right-password | base64):$(printf 123456 | base64)" ] && exit 0
exit 1
S
chmod 700 check.sh

client() { # file, key file or empty, extra lines
  {
    printf 'client\ndev tun\nproto %s\nremote %s %s\nremote-cert-tls server\nauth-nocache\n%s\n' "${PROTO:-udp}" "$ip" "${PORT:-1194}" "$3"
    echo "<ca>"; cat "${CA:-ca.crt}"; echo "</ca>"
    if [ -n "$2" ]; then
      echo "<cert>"; openssl x509 -in client.crt; echo "</cert>"; echo "<key>"; cat "$2"; echo "</key>"
    fi
    echo "<tls-crypt>"; cat tls-crypt.key; echo "</tls-crypt>"
  } > "/out/$1"
}
client certificate.ovpn client.key ""
client locked-key.ovpn client-locked.key ""
client password.ovpn "" "auth-user-pass"
client challenge.ovpn "" "auth-user-pass
static-challenge \"Enter your code\" 1"
client both.ovpn client.key "auth-user-pass"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 2 -subj "/CN=Other CA" -keyout other.key -out other.crt 2>/dev/null
CA=other.crt client wrong-ca.ovpn "" "auth-user-pass"
chown -R "${OWNER:-0}" /out

cat > server.conf <<S
dev tun
topology subnet
server 10.213.77.0 255.255.255.0
port ${PORT:-1194}
proto ${PROTO:-udp}
ca ca.crt
cert server.crt
key server.key
dh none
tls-crypt tls-crypt.key
verify-client-cert optional
auth-user-pass-optional
auth-user-pass-verify /pki/check.sh via-file
script-security 2
duplicate-cn
tmp-dir /tmp
verb ${VERB:-3}
${EXTRA:-}
S
touch /out/ready
exec openvpn --config server.conf
