#!/bin/bash
# For automatic tests on a throwaway Mac: starts an SSH server of the user's own, only reachable from this computer, with new
# keys, and a small website. Tells the tests about them through GITHUB_ENV.
set -euo pipefail
dir="$RUNNER_TEMP/ssh"; mkdir -p "$dir/www"; chmod 700 "$dir"
ssh-keygen -q -t ed25519 -N '' -f "$dir/host"
ssh-keygen -q -t rsa -b 4096 -N '' -f "$dir/user"
cp "$dir/user.pub" "$dir/users"
cat > "$dir/config" <<C
Port 2222
ListenAddress 127.0.0.1
HostKey $dir/host
AuthorizedKeysFile $dir/users
PidFile $dir/pid
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
StrictModes no
AllowTcpForwarding yes
C
/usr/sbin/sshd -f "$dir/config" -E "$dir/log"
echo 'through the tunnel' > "$dir/www/index.html"
nohup "$JAVA_HOME/bin/jwebserver" -p 8000 -d "$dir/www" > "$dir/website.log" 2>&1 &
for port in 2222 8000; do
  for _ in $(seq 20); do nc -z 127.0.0.1 "$port" && continue 2; sleep 0.5; done
  echo "::error title=SSH server::Nothing answers at port $port"; cat "$dir/log"; exit 1
done
cat >> "$GITHUB_ENV" <<V
UNIVPN_SSH=$(id -un)@127.0.0.1:2222
UNIVPN_SSH_KEY=$dir/user
UNIVPN_SSH_HOST_KEY=$dir/host.pub
UNIVPN_SSH_PAGE=http://127.0.0.1:8000/index.html
V
echo 'The SSH server and the website answer.'
