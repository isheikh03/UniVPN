FROM ubuntu:26.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      network-manager network-manager-openvpn network-manager-strongswan network-manager-l2tp network-manager-sstp \
      network-manager-openconnect network-manager-vpnc network-manager-pptp openconnect libcharon-extauth-plugins libcharon-extra-plugins \
      libstrongswan-standard-plugins strongswan-starter systemd-resolved dbus iproute2 iputils-ping curl procps kmod \
      dnsutils ca-certificates >/dev/null
COPY . /lab/
ENTRYPOINT ["/bin/bash", "/lab/client.sh"]
