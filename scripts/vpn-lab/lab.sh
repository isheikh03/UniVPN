#!/bin/bash
# A closed network for testing VPNs, including kill switch and leaks, without touching this computer's connections.
#   lab.sh up         builds and starts it
#   lab.sh test X...  runs the lab tests inside the client: all of them, or those with X in their name
#   lab.sh test-sstp  runs the SSTP tests in a virtual machine, because SSTP needs a kernel module (needs /dev/kvm)
#   lab.sh down       removes it
#
#   client 10.71.1.10 -- router 10.71.1.2 | 10.71.2.2 -- vpn 10.71.2.10, sstp 10.71.2.11, site 10.71.2.20      (and the same on fd71:1::, fd71:2::)
set -eu
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd)
state=${UNIVPN_LAB_STATE:-/tmp/univpn-lab-$(id -u)}
machines="client router vpn site sstp"

down() {
  for m in $machines; do docker rm -f "univpn-lab-$m" >/dev/null 2>&1 || true; done
  for n in lan wan; do docker network rm "univpn-lab-$n" >/dev/null 2>&1 || true; done
  rm -rf "$state"
}

sstp() {
  docker exec -i univpn-lab-sstp sh -c 'cat > /tmp/in; vpncmd localhost:443 /SERVER /IN:/tmp/in' >/dev/null <<C
Hub DEFAULT
UserCreate sam /GROUP:none /REALNAME:none /NOTE:none
UserPasswordSet sam /PASSWORD:right-Pass1
SecureNatHostSet /MAC:none /IP:10.99.4.1 /MASK:255.255.255.0
DhcpSet /START:10.99.4.10 /END:10.99.4.200 /MASK:255.255.255.0 /EXPIRE:7200 /GW:10.99.4.1 /DNS:10.99.4.1 /DNS2:none /DOMAIN:none /LOG:no
SecureNatEnable
ServerCertSet /LOADCERT:/pki/server.crt /LOADKEY:/pki/server.key
SstpEnable yes
C
}

# The tests run in the real application code, with this computer's Java and build output, but inside the client.
run_tests() {
  (cd "$root" && ./gradlew -q :app:labClasspath)
  java=$(cat "$root/app/build/lab/java"); script="exec '$java' --enable-native-access=ALL-UNNAMED -Djava.awt.headless=true -cp '$(cat "$root/app/build/lab/classpath")' app.univpn.desktop.LabKt"
  where=$1; shift
  if [ "$where" = vm ]; then
    docker build -q -t univpn-lab-vm "$here/vm" >/dev/null
    docker run --rm --device /dev/kvm --network univpn-lab-wan -v "$state/out:/out:ro" -v "$root:$root:ro" -v "$HOME/.gradle:$HOME/.gradle:ro" univpn-lab-vm \
      "setpriv --reuid ubuntu --regid ubuntu --init-groups env HOME=/tmp XDG_RUNTIME_DIR=/run/user/1000 UNIVPN_LAB=vm sh -c \"$script $*\""
  else docker exec -u ubuntu -w /tmp -e XDG_RUNTIME_DIR=/run/user/1000 -e UNIVPN_LAB=container univpn-lab-client sh -c "$script \"\$@\"" tests "$@"; fi
}

up() {
  down; mkdir -p "$state/out"
  docker build -q -t univpn-lab-server "$here/server" >/dev/null
  docker build -q -t univpn-lab-client "$here/client" >/dev/null
  docker network create --internal --ipv6 --subnet 10.71.1.0/24 --gateway 10.71.1.1 --subnet fd71:1::/64 --gateway fd71:1::1 univpn-lab-lan >/dev/null
  docker network create --internal --ipv6 --subnet 10.71.2.0/24 --gateway 10.71.2.1 --subnet fd71:2::/64 --gateway fd71:2::1 univpn-lab-wan >/dev/null
  net() { echo "--network univpn-lab-$1 --ip 10.71.$2 --ip6 fd71:$3"; }
  v6="--sysctl net.ipv6.conf.all.disable_ipv6=0 --sysctl net.ipv6.conf.default.disable_ipv6=0"
  forward="--sysctl net.ipv4.ip_forward=1 --sysctl net.ipv6.conf.all.forwarding=1"
  common="-d --cap-add NET_ADMIN --cap-add NET_RAW --device /dev/net/tun $v6"
  docker run $common $forward --name univpn-lab-router $(net lan 1.2 1::2) univpn-lab-server router >/dev/null
  docker network connect --ip 10.71.2.2 --ip6 fd71:2::2 univpn-lab-wan univpn-lab-router
  docker run $common --name univpn-lab-site $(net wan 2.20 2::20) univpn-lab-server site >/dev/null
  docker run $common $forward --device /dev/ppp --name univpn-lab-vpn $(net wan 2.10 2::10) -e OWNER="$(id -u)" -v "$state/out:/out" univpn-lab-server vpn >/dev/null
  docker run $common --device-cgroup-rule 'c 108:0 rwm' --name univpn-lab-client --hostname client \
    --sysctl net.ipv4.conf.all.src_valid_mark=1 $(net lan 1.10 1::10) \
    -v "$state/out:/out:ro" -v "$root:$root:ro" -v "$HOME/.gradle:$HOME/.gradle:ro" univpn-lab-client >/dev/null
  # Ubuntu's package of this server doesn't answer SSTP, but its makers' own image does.
  docker run -d --cap-add NET_ADMIN --name univpn-lab-sstp --network univpn-lab-wan --ip 10.71.2.11 -v "$state/out/sstp:/pki:ro" softethervpn/vpnserver:stable >/dev/null
  for _ in $(seq 60); do [ -e "$state/out/ready" ] && docker exec univpn-lab-client test -e /run/lab-ready && sstp && return; sleep 0.5; done
  echo "The lab did not start" >&2; docker logs univpn-lab-vpn | tail; docker exec univpn-lab-client tail -20 /var/log/nm.log; exit 1
}

case "${1:-}" in
  up) up ;;
  test) shift; run_tests container "$@" ;;
  test-sstp) shift; run_tests vm "$@" ;;
  down) down ;;
  *) sed -n 2,9p "$0" ;;
esac
