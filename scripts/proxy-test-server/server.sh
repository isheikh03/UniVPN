#!/bin/sh
# Runs inside the test container. Creates throwaway keys and accounts, writes them to /out and starts every kind of server.
# A website on 127.0.0.1:8000 inside the container can only be reached through one of them.
set -eu
umask 077
ip=$(hostname -i | cut -d' ' -f1)
echo "$ip" > /out/address

mkdir -p /www && echo "inside the container" > /www/index.html
head -c 20000000 /dev/zero > /www/large
chmod -R a+rX /www
httpd -p 127.0.0.1:8000 -h /www

# SSH: alice (password), kate (key), carl (password and one-time code), nora (tunnels not allowed)
for user in alice kate carl nora; do adduser -D "$user"; echo "$user:right password" | chpasswd 2>/dev/null; done
ssh-keygen -q -t ed25519 -N '' -f /etc/ssh/ssh_host_ed25519_key
ssh-keygen -q -t rsa -b 3072 -N '' -f /etc/ssh/ssh_host_rsa_key
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub | cut -d' ' -f2 > /out/fingerprint
ssh-keygen -q -t ed25519 -N '' -f /out/plain
ssh-keygen -q -t rsa -b 3072 -N 'open sesame' -f /out/locked
ssh-keygen -q -t ecdsa -m PEM -N '' -f /out/pem
ssh-keygen -q -t rsa -b 3072 -m PEM -N 'open sesame' -f /out/lockedpem
echo 'open sesame' > /tmp/pass
puttygen /out/plain -o /out/plain.ppk -O private
puttygen /out/locked --old-passphrase /tmp/pass --new-passphrase /tmp/pass -o /out/locked.ppk -O private
puttygen /out/locked --old-passphrase /tmp/pass --new-passphrase /tmp/pass -o /out/locked2.ppk -O private --ppk-param version=2
mkdir -p /home/kate/.ssh && cat /out/plain.pub /out/locked.pub /out/pem.pub /out/lockedpem.pub > /home/kate/.ssh/authorized_keys && chown -R kate /home/kate/.ssh
# The secret of the examples in RFC 4226: the codes are 755224, 287082, 359152, ...
echo 'HOTP carl - 3132333435363738393031323334353637383930' > /etc/users.oath
cat > /etc/pam.d/sshd <<'P'
auth     required pam_unix.so
auth     [success=1 default=ignore] pam_succeed_if.so quiet user != carl
auth     required pam_oath.so usersfile=/etc/users.oath window=5 digits=6
auth     required pam_permit.so
account  required pam_permit.so
session  required pam_permit.so
P
cat > /etc/ssh/sshd_config <<'P'
HostKey /etc/ssh/ssh_host_ed25519_key
HostKey /etc/ssh/ssh_host_rsa_key
UsePAM yes
AllowTcpForwarding yes
PasswordAuthentication yes
KbdInteractiveAuthentication no
Match User carl
  KbdInteractiveAuthentication yes
  AuthenticationMethods keyboard-interactive
Match User kate
  AuthenticationMethods publickey
Match User nora
  AllowTcpForwarding no
P
mkdir -p /run/sshd /var/empty
/usr/sbin/sshd.pam

# SOCKS5: 1080 without and 1081 with a login
dante() { # port, method
  cat > "/etc/sockd$1.conf" <<P
internal: 0.0.0.0 port = $1
external: lo
external: eth0
external.rotation: route
socksmethod: $2
clientmethod: none
user.privileged: root
user.unprivileged: nobody
client pass { from: 0.0.0.0/0 to: 0.0.0.0/0 }
socks pass { from: 0.0.0.0/0 to: 0.0.0.0/0 }
P
  sockd -D -f "/etc/sockd$1.conf" -p "/run/sockd$1.pid"
}
dante 1080 none
dante 1081 username

# HTTP: 8888 without and 8889 with a login, and 8443 is 8889 behind TLS with a private certificate authority
proxy() { # port, extra line
  printf 'User nobody\nGroup nobody\nPort %s\nTimeout 60\nConnectPort 443\nConnectPort 8000\n%s\n' "$1" "$2" > "/etc/tinyproxy$1.conf"
  tinyproxy -c "/etc/tinyproxy$1.conf"
}
proxy 8888 ""
proxy 8889 "BasicAuth alice right"
openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/ca.key -out /out/ca.pem -days 2 -subj /CN=Test-CA 2>/dev/null
openssl req -newkey rsa:2048 -nodes -keyout /tmp/tls.key -out /tmp/tls.csr -subj /CN=proxy 2>/dev/null
echo "subjectAltName=IP:$ip" > /tmp/ext
openssl x509 -req -in /tmp/tls.csr -CA /out/ca.pem -CAkey /tmp/ca.key -CAcreateserial -days 2 -extfile /tmp/ext -out /tmp/tls.pem 2>/dev/null
cat /tmp/tls.key /tmp/tls.pem > /tmp/both.pem
printf 'pid = /run/stunnel.pid\n[proxy]\naccept = 8443\nconnect = 127.0.0.1:8889\ncert = /tmp/both.pem\n' > /etc/stunnel.conf
stunnel /etc/stunnel.conf

# Shadowsocks: 8388 with the classic and 8389 with the newer encryption
ssserver -s 0.0.0.0:8388 -m chacha20-ietf-poly1305 -k 'right "password"' > /dev/null 2>&1 &
openssl rand -base64 32 > /out/ss2022.key
ssserver -s 0.0.0.0:8389 -m 2022-blake3-aes-256-gcm -k "$(cat /out/ss2022.key)" > /dev/null 2>&1 &

# The matching client, for computers that have none installed
mkdir -p /out/bin/lib
cp /usr/bin/sslocal /out/bin/lib/sslocal.bin
for lib in $(ldd /usr/bin/sslocal | grep -o '/[^ ]*'); do cp -L "$lib" /out/bin/lib/; done
printf '#!/bin/sh\nhere=$(dirname "$0")/lib\nexec "$here/ld-musl-x86_64.so.1" --library-path "$here" "$here/sslocal.bin" "$@"\n' > /out/bin/sslocal
chmod -R u+rwx /out/bin

sleep 1
chown -R "${OWNER:-0}" /out
touch /out/ready
exec sleep infinity
