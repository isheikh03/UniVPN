"""Lets the tests, which run on the client, break the network and see what leaves the client. Only a closed lab may have this."""
import http.server
import subprocess
import sys
import time

CLIENT = "(src host 10.71.1.10 or src host fd71:1::10 or src net 10.71.2.2/32)"
SERVERS = ["10.71.2.10", "10.71.2.11"]
FILE = "/tmp/capture.pcap"
capture = None


def shell(command):
    return subprocess.run(command, shell=True, capture_output=True, text=True).stdout


def drop():
    allow()
    for server in SERVERS:
        shell(f"iptables -I FORWARD -s {server} -j DROP; iptables -I FORWARD -d {server} -j DROP")


def allow():
    shell("iptables -F FORWARD")


def start():
    global capture
    stop()
    shell(f"rm -f {FILE}")  # It belongs to tcpdump's own user, so tcpdump could not replace it as root.
    device = shell("ip -o -4 addr show to 10.71.1.2").split()[1]
    capture = subprocess.Popen(["tcpdump", "-n", "-U", "--immediate-mode", "-i", device, "-w", FILE, CLIENT], stderr=subprocess.PIPE)
    first = capture.stderr.readline().decode()
    assert "listening on" in first, first


def stop():
    global capture
    if capture:
        time.sleep(0.3)
        capture.terminate()
        capture.wait()
        capture = None


def leaked():
    """Everything the client sent, except to the VPN servers and to its own network. Name lookups count wherever they go."""
    stop()
    inside = " or ".join(f"dst host {s}" for s in SERVERS) + " or dst net 10.71.1.0/24 or dst net fd71:1::/64 or dst net fe80::/10 or dst net ff00::/8 or dst net 224.0.0.0/4"
    return shell(f"tcpdump -n -r {FILE} 'port 53 or (not arp and not ({inside}))' 2>/dev/null")


def hangup():
    """Ends every VPN session from the server's side."""
    shell("pkill -TERM pppd; ipsec stroke down-nb 'ikev2[*]'; ipsec stroke down-nb 'xauth[*]'; occtl -s /run/occtl.sock disconnect user sam; pkill -HUP openvpn; pkill -HUP -f fortinet.p[y]")


COMMANDS = {"router": {"drop": drop, "allow": allow, "capture": start, "leaked": leaked}, "vpn": {"hangup": hangup}}[sys.argv[1]]


class Control(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        command = COMMANDS.get(self.path.strip("/"))
        body = ((command() or "") if command else "unknown").encode()
        self.send_response(200 if command else 404)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


http.server.HTTPServer(("0.0.0.0", 8080), Control).serve_forever()
