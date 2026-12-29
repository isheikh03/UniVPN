FROM ubuntu:26.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      strongswan-starter strongswan-swanctl libcharon-extauth-plugins libcharon-extra-plugins libstrongswan-extra-plugins libstrongswan-standard-plugins \
      xl2tpd ppp ocserv openvpn wireguard-tools dnsmasq iptables \
      openssl python3 iproute2 iputils-ping tcpdump procps ca-certificates >/dev/null
COPY . /lab/
ENTRYPOINT ["/bin/bash", "/lab/server.sh"]
