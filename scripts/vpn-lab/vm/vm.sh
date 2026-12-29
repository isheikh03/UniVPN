#!/bin/bash
# Runs the given command in the virtual machine, next to a working NetworkManager.
printf '%s\n' '#!/bin/bash' 'modprobe -a ppp_async ppp_mppe tun dummy' \
  'ADDRESS=10.0.2.15/24,10.0.2.2 DNS=10.71.2.2 IPV6=method=disabled /bin/bash /lab/client.sh &' \
  'until [ -e /run/lab-ready ]; do sleep 0.2; done' "$*" > /inside.sh
cd / && exec vng -r /boot/vmlinuz-* --memory 3G --cpus 4 --user root --network user -- /bin/bash /inside.sh
