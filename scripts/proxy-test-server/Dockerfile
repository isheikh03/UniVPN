FROM alpine:3.22
RUN apk add --no-cache openssh-server-pam openssh-keygen linux-pam oath-toolkit-pam_oath putty dante-server tinyproxy stunnel openssl \
    shadowsocks-rust-ssserver shadowsocks-rust-sslocal busybox-extras iproute2
COPY server.sh /server.sh
ENTRYPOINT ["/bin/sh", "/server.sh"]
