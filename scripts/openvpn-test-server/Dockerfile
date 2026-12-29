FROM alpine:3.22
RUN apk add --no-cache openvpn openssl iproute2 iptables wireguard-tools
COPY server.sh /server.sh
ENTRYPOINT ["/bin/sh", "/server.sh"]
