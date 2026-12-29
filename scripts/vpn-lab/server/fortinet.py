"""
Plays a Fortinet gateway on port 4445, because there is no free one: the sign-in pages and PPP inside TLS, as the
openconnect program expects them. It shows that UniVPN handles this kind of VPN, not that a real FortiGate behaves like this.

Realms: none, "office" (gives another address), "code" (asks for the code 123456 after the password), and "split" (only
offers the network 10.99.9.0/24, like a gateway with split tunneling).
"""
import fcntl
import os
import secrets
import select
import signal
import socket
import socketserver
import ssl
import struct
import subprocess
import sys
import urllib.parse

ADDRESSES = {"": "10.99.9.10", "office": "10.99.9.20", "code": "10.99.9.30", "split": "10.99.9.40"}
sessions, tunnels = {}, []


class Ppp:
    """The server's half of PPP, without what this gateway doesn't need: retries, IPv6, compression."""
    LINK, IPV4_SETUP, IPV4 = 0xC021, 0x8021, 0x0021
    REQUEST, ACK, REJECT, STOP, STOPPED, UNKNOWN, ECHO, ECHOED = 1, 2, 4, 5, 6, 8, 9, 10

    def __init__(self, send, address):
        self.send_frame = send
        self.known = {self.LINK: {1, 2, 5}, self.IPV4_SETUP: {3}}
        self.ours = {self.LINK: b"", self.IPV4_SETUP: bytes([3, 6]) + socket.inet_aton("10.99.9.1")}
        self.asked, self.ready = set(), False
        self.device = os.open("/dev/net/tun", os.O_RDWR)
        name = fcntl.ioctl(self.device, 0x400454CA, struct.pack("16sH22x", b"forti%d", 0x1001))[:16].rstrip(b"\0").decode()  # TUNSETIFF, a tun device without extra header
        subprocess.run(["ip", "addr", "add", "10.99.9.1", "peer", address, "dev", name], check=True)
        subprocess.run(["ip", "link", "set", name, "mtu", "1350", "up"], check=True)

    def control(self, protocol, code, number, data):
        self.send_frame(b"\xff\x03" + protocol.to_bytes(2) + bytes([code, number]) + (len(data) + 4).to_bytes(2) + data)

    def received(self, frame):
        frame = frame.removeprefix(b"\xff\x03")
        protocol, body = int.from_bytes(frame[:2]), frame[2:]
        if protocol == self.IPV4:
            os.write(self.device, body)
        elif protocol not in self.known:
            self.control(self.LINK, self.UNKNOWN, 1, frame)
        else:
            code, number, data = body[0], body[1], body[4:int.from_bytes(body[2:4])]
            if code == self.REQUEST:
                options, rest = [], data
                while rest:
                    options.append(rest[:rest[1]])
                    rest = rest[rest[1]:]
                unknown = b"".join(o for o in options if o[0] not in self.known[protocol])
                self.control(protocol, self.REJECT if unknown else self.ACK, number, unknown or data)
                if protocol not in self.asked:
                    self.asked.add(protocol)
                    self.control(protocol, self.REQUEST, 1, self.ours[protocol])
            elif code == self.ACK and protocol == self.IPV4_SETUP:
                self.ready = True
            elif code == self.ECHO:
                self.control(protocol, self.ECHOED, number, bytes(4) + data[4:])
            elif code == self.STOP:
                self.control(protocol, self.STOPPED, number, b"")

    def packet(self):
        data = os.read(self.device, 2000)
        if self.ready and data[0] >> 4 == 4:
            self.send_frame(b"\xff\x03" + self.IPV4.to_bytes(2) + data)


class Gateway(socketserver.StreamRequestHandler):
    rbufsize = 0  # Nothing may wait in a buffer that select() does not know about.

    def handle(self):
        while line := self.rfile.readline().decode("latin-1").strip():
            method, target, _ = line.split(" ", 2)
            headers = {}
            while header := self.rfile.readline().decode("latin-1").strip():
                name, value = header.split(":", 1)
                headers[name.lower()] = value.strip()
            body = self.rfile.read(int(headers.get("content-length", 0))).decode()
            url = urllib.parse.urlsplit(target)
            cookie = headers.get("cookie", "").partition("SVPNCOOKIE=")[2].partition(";")[0]
            print(method, url.path, flush=True)
            if url.path == "/remote/sslvpn-tunnel":
                if cookie in sessions:
                    return self.tunnel(cookie)
                return self.answer("403 Forbidden", "")
            if url.path == "/remote/logincheck":
                self.sign_in(dict(urllib.parse.parse_qsl(body)))
            elif url.path == "/remote/fortisslvpn_xml" and cookie in sessions:
                split = "<split-tunnel-info><addr ip='10.99.9.0' mask='255.255.255.0'/></split-tunnel-info>" if sessions[cookie] == ADDRESSES["split"] else ""
                dns = "" if split else "<dns ip='10.99.0.1'/>"
                self.answer("200 OK", f"<?xml version='1.0' encoding='utf-8'?><sslvpn-tunnel ver='2' dtls='0' patch='1'><fos platform='LAB' major='7' minor='0' patch='0' build='1'/>"
                            f"<auth-timeout val='28800'/><ipv4>{dns}<assigned-addr ipv4='{sessions[cookie]}'/>{split}</ipv4></sslvpn-tunnel>")
            elif url.path == "/remote/login":
                self.answer("200 OK", "<html>Sign in</html>")
            elif url.path.strip("/") in ADDRESSES:
                realm = url.path.strip("/")
                self.answer("302 Found", "", "Location: /remote/login" + (f"?realm={realm}" if realm else ""))
            else:
                self.answer("403 Forbidden", "")

    def sign_in(self, form):
        realm = form.get("realm", "")
        good = form.get("username") == "sam" and realm in ADDRESSES
        if good and realm == "code" and "code" not in form and form.get("credential") == "right-Pass1":
            return self.answer("200 OK", "ret=2,reqid=7,polid=1-1-1,grp=staff,portal=full,magic=1-1,tokeninfo=ftk,chal_msg=Enter your token code")
        if good and (form.get("code") == "123456" and form.get("magic") == "1-1" if "code" in form else form.get("credential") == "right-Pass1" and realm != "code"):
            cookie = secrets.token_hex(24)
            sessions[cookie] = ADDRESSES[realm]
            return self.answer("200 OK", "ret=1,redir=/remote/fortisslvpn_xml", f"Set-Cookie: SVPNCOOKIE={cookie}; path=/; secure; httponly")
        self.answer("401 Unauthorized", "ret=0")

    def answer(self, status, body, *headers):
        lines = [f"HTTP/1.1 {status}", "Content-Type: text/html", f"Content-Length: {len(body)}", *headers, "", body]
        self.wfile.write("\r\n".join(lines).encode())

    def tunnel(self, cookie):
        """Every packet: its length with this header, the bytes 50 50, its length, and a PPP frame."""
        ppp = Ppp(lambda frame: self.connection.sendall((len(frame) + 6).to_bytes(2) + b"PP" + len(frame).to_bytes(2) + frame), sessions[cookie])
        tunnels.append(self.connection)
        try:
            while True:
                if not self.connection.pending() and ppp.device in select.select([self.connection, ppp.device], [], [])[0]:
                    ppp.packet()
                    continue
                header = self.exactly(6)
                size = int.from_bytes(header[4:])
                assert header[2:4] == b"PP" and int.from_bytes(header[:2]) == size + 6
                ppp.received(self.exactly(size))
        finally:
            # A new session needs a new sign-in, as after an administrator ended it.
            sessions.pop(cookie, None)
            tunnels.remove(self.connection)
            os.close(ppp.device)

    def exactly(self, size):
        data = self.rfile.read(size)
        if len(data) < size:
            raise EOFError("The client has gone")
        return data


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = daemon_threads = True

    def get_request(self):
        connection, address = super().get_request()
        connection.settimeout(20)
        return context.wrap_socket(connection, server_side=True, do_handshake_on_connect=False), address

    def handle_error(self, request, client_address):
        print("ended:", repr(sys.exception()), flush=True)


def hang_up(*_):
    for connection in list(tunnels):
        connection.shutdown(socket.SHUT_RDWR)


signal.signal(signal.SIGHUP, hang_up)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain("/pki/server.crt", "/pki/server.key")
Server(("0.0.0.0", 4445), Gateway).serve_forever()
