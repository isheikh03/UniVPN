#!/bin/bash
# A computer with its own NetworkManager. Its only way out is the lab's router, 10.71.1.2.
# In the virtual machine (see lab.sh) the way out is the machine's built-in network instead.
set -u
: "${ADDRESS:=10.71.1.10/24,10.71.1.2}" "${DNS:=10.71.1.2}" "${IPV6:=method=manual
address1=fd71:1::10/64,fd71:1::2}"
mknod /dev/ppp c 108 0 2>/dev/null; chmod 600 /dev/ppp
mkdir -p /run/dbus /run/systemd/{users,sessions,seats,resolve} /run/user/1000
chown 1000:1000 /run/user/1000; chmod 700 /run/user/1000
# NetworkManager only serves users with an active session. There is no login manager here, so say so by hand.
printf 'NAME=ubuntu\nSTATE=active\nRUNTIME=/run/user/1000\nSESSIONS=1\nACTIVE_SESSIONS=1\nSEATS=\n' > /run/systemd/users/1000
printf 'UID=1000\nUSER=ubuntu\nACTIVE=1\nSTATE=active\nREMOTE=0\nTYPE=wayland\nCLASS=user\n' > /run/systemd/sessions/1
echo 'nameserver 127.0.0.53' > /etc/resolv.conf
# As right after installing the openconnect plugin on Ubuntu: the bus started without its account, and refuses the plugin until it reloads.
grep '^nm-openconnect:' /etc/passwd > /tmp/account && sed -i '/^nm-openconnect:/d' /etc/passwd
dbus-daemon --system --fork
cat /tmp/account >> /etc/passwd
chown systemd-resolve /run/systemd/resolve
setpriv --reuid systemd-resolve --regid systemd-resolve --clear-groups --ambient-caps +net_bind_service,+net_raw --inh-caps +net_bind_service,+net_raw \
  /usr/lib/systemd/systemd-resolved > /var/log/resolved.log 2>&1 &
cat > /etc/NetworkManager/conf.d/lab.conf <<C
[main]
auth-polkit=false
plugins=keyfile
dns=systemd-resolved
no-auto-default=*
[device]
match-device=interface-name:eth0
managed=1
[logging]
level=INFO
C
rm -f /usr/lib/NetworkManager/conf.d/10-globally-managed-devices.conf
cat > /etc/NetworkManager/system-connections/home.nmconnection <<C
[connection]
id=home
uuid=6f2b6f0e-0000-4000-8000-000000000001
type=ethernet
interface-name=eth0
[ipv4]
method=manual
address1=$ADDRESS
dns=$DNS;
[ipv6]
$IPV6
C
chmod 600 /etc/NetworkManager/system-connections/home.nmconnection
NetworkManager --debug > /var/log/nm.log 2>&1 &
until nmcli -t -f RUNNING general 2>/dev/null | grep -q running; do sleep 0.2; done
nmcli connection up home >/dev/null && touch /run/lab-ready
wait
