FROM alpine:3.22
RUN apk add --no-cache wireguard-tools iproute2
COPY server.sh /server.sh
ENTRYPOINT ["/bin/sh", "/server.sh"]
