# The client in a small virtual machine with a kernel of its own. SSTP needs a kernel module that a container
# must not load into the computer that runs the tests.
FROM univpn-lab-client
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      zstd virtme-ng qemu-system-x86 linux-image-virtual busybox-static virtiofsd udev systemd >/dev/null
COPY . /lab/
ENTRYPOINT ["/bin/bash", "/lab/vm.sh"]
