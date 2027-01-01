# VPN engine integration

## Status

| Protocol | Route on Linux | Needs | Import | Connects |
|---|---|---|---|---|
| OpenVPN | NetworkManager plugin | `network-manager-openvpn` | `.ovpn` | **Yes** |
| WireGuard | NetworkManager, built in | Kernel module | `.conf` | **Yes** |
| IKEv2 | NetworkManager plugin | `network-manager-strongswan` | None | **Yes** |
| IPsec with a group and XAuth | NetworkManager plugin | `network-manager-vpnc` | None | **Yes** |
| L2TP/IPsec | NetworkManager plugin | `network-manager-l2tp` | None | **Yes** |
| SSTP | NetworkManager plugin | `network-manager-sstp` | None | **Yes** |
| PPTP | NetworkManager plugin | `network-manager-pptp` | None | No, insecure |
| Cisco AnyConnect | NetworkManager plugin using OpenConnect | `network-manager-openconnect` | None | **Yes** |
| Fortinet | The same | The same | None | **Yes**. Tested with a simulated gateway, and one real FortiGate |
| SSH tunnel | Built in, `sshj` library | Nothing | None | **Yes** |
| SOCKS5, HTTP, HTTPS | Built in | Nothing | None | **Yes** |
| Shadowsocks | Separate program | `sslocal` or `ss-local` | None | **Yes** |

Licenses must be reviewed before anything is distributed.

## Contract

`VpnEngine` in `:core:engine-spi`:

- `checkAvailability()` says whether the system has what the engine needs.
- `validate(profile)` lists problems without using the network.
- `connect(profile, credentials)` returns a flow. One collection is one session. Cancelling it disconnects, and the cancellation completes only when the system is clean.
- `cleanUp()` runs at startup and removes what a crashed session left.

Engines are listed in `AppGraph.kt`. The UI reads the registry, so a new engine needs no UI change.

## OpenVPN

`OpenVpnPlanner` turns the saved file into the plugin's settings.

- **Tested with a real server:** certificate, encrypted key, password, password with certificate, static challenge, wrong password, untrusted server, server loss, OpenVPN's own restart, crash. The server ran OpenVPN 2.6 and the client 2.7, over UDP and IPv4.
- **Written but not tested with a real server:** TCP, IPv6 servers, proxies, PKCS#12 bundles, `tls-auth`, `tls-crypt-v2`, dynamic challenges, compression, `tap` devices.
- **Refused:** `peer-fingerprint`, `remote-cert-ku`, unusual `remote-cert-eku`, proxies with a password, static key mode. The plugin cannot do these, and dropping a server check silently would be unsafe.
- **Not applied, noted in the history:** options without an equivalent, such as `block-ipv6`.

Files with a `cipher` but no `data-ciphers`, as older servers and Sophos firewalls hand them out, get that cipher offered after AES-GCM, unless it is outdated. OpenVPN 2.6 and newer would not offer it. If no common cipher is found, the server reports it like a wrong password, and so does UniVPN. This was tested with a server set up like a Sophos firewall (TCP, client certificate, code after the password), not with a real one.

An untrusted server and an unreachable one look the same to UniVPN, because the plugin reports only a timeout. OpenVPN's own message is in the system journal.

### Who decides about the internet

With "All traffic", the official OpenVPN sends the internet through the VPN only if the server or the file asks for it (`redirect-gateway`, or routes for all addresses).

- **Windows and macOS:** UniVPN does the same. Until version 0.15.4 it always asked for all traffic itself, so no website opened where the server had no internet to offer. What the server wants is in OpenVPN's log line `PUSH_REPLY`. The settings that block IPv6 and other name servers only fit a VPN with internet, and OpenVPN needs them before the server has answered. So UniVPN first assumes that they are needed. If not, it connects a second time without them, unless that would need another password or code from the user, and remembers it until it closes.
- **Linux:** NetworkManager's plugin always makes the VPN the way to the internet, and doesn't pass on what the server asked for. So "All traffic" means all traffic there, except in the case below.

For every type of VPN, UniVPN then checks whether websites open (`Websites`). If not, the Dashboard says so, and one button sets the profile to "Only the VPN's own networks" and connects again. UniVPN does this by itself only if all of this is true: the server named networks of its own (`TunnelInfo.ownNetworks`), nothing at all came back through the tunnel, two tries to open a website failed, no website has opened through this VPN since UniVPN was started, the kill switch is off, and the user wouldn't have to sign in again. It then says so, and the profile keeps the setting. In every other case the user decides, because some people need everything in the tunnel. Whoever wants to make sure of that turns on the kill switch.

**"The server isn't answering"** appears when data goes out and nothing comes back. For a VPN that carries only its own networks, UniVPN doesn't conclude that: NetworkManager checks each interface for internet access, and other programs send things there too, which nobody answers. OpenVPN with `keepalive`, WireGuard, IKEv2, AnyConnect and Fortinet notice a lost server themselves, and UniVPN then connects again. An OpenVPN server without `keepalive` is the exception: if it disappears, such a connection still looks connected.

## WireGuard

NetworkManager reports a WireGuard interface as active at once, even if no server exists. The engine therefore sends one small packet into the tunnel and waits until the kernel has counted received bytes. The kernel counts them only after the server has proven its key. Without an answer in 25 seconds the attempt fails.

- **Tested with a real server:** connecting, preshared key, IPv4 and IPv6 inside the tunnel, wrong server key, server loss and return, keepalive, crash.
- **Written but not tested with a real server:** all traffic through the tunnel (`0.0.0.0/0`), DNS through the tunnel, several peers, a server reached over IPv6.
- A server that is offline and one with other keys look the same, because WireGuard never answers unknown keys.
- A server that goes silent later is shown as "not responding". The tunnel stays up, because WireGuard recovers by itself.

## IKEv2, IPsec, L2TP and SSTP

`PluginEngine` handles these four with one plugin each. Each was tested with a real server in the [lab](BUILD_AND_RUN.md#vpn-lab): connecting, a wrong password, an unreachable server, untrusted certificates or wrong shared keys, a lost server, the network options and the kill switch.

| | Server used | Good to know |
|---|---|---|
| IKEv2 | strongSwan | Signs in with a username and password. Client certificates and smart cards are not supported |
| IPsec | strongSwan | IKEv1 with a group name, shared key and password, like older Cisco VPNs |
| L2TP | strongSwan and xl2tpd | Only one L2TP connection can exist on the computer. The engine waits until the last one is really gone |
| SSTP | SoftEther | No kill switch |

**What the plugins can report.** They often give one answer for different problems, so UniVPN can't always name the cause:

- IKEv2: a wrong password and a wrong certificate look the same.
- IPsec: a wrong password and a wrong shared key look the same.
- L2TP: a wrong shared key and an unreachable server look the same.
- SSTP: everything looks the same. UniVPN tests the server's certificate itself, which separates the cases.

**SSTP server check.** The program `sstpc` accepts a certificate that belongs to another name. UniVPN therefore opens a TLS connection first, checks the certificate and the name, and starts the VPN only if both are right. See the limit in [Security](SECURITY.md#known-limits).

**Passwords.** L2TP and SSTP are limited to MS-CHAPv2, because the older methods send the password itself or protect it even less.

## AnyConnect and Fortinet

`OpenConnectEngine` signs in with the `openconnect` program as the normal user, then gives the resulting session to the NetworkManager plugin. The password goes through standard input. A certificate that isn't trusted stops the sign-in. Only for a FortiGate is there a way on: the user confirms its fingerprint, see below.

- **Tested with a real server (ocserv):** password, one-time codes, wrong answers, untrusted certificates, IPv4 and IPv6, a session ended by the server.
- **Tested with a real FortiGate (29 December 2026):** password sign-in, a factory certificate, split tunneling, and traffic in both directions.
- **Otherwise tested only against `scripts/vpn-lab/server/fortinet.py`:** Fortinet, with realm, one-time code, split tunneling and a session ended by the server. That script was written from what `openconnect` expects, so a real FortiGate may behave differently.
- **FortiGates without a proper certificate:** `openconnect` refuses them first. UniVPN then reads the certificate (`ServerCertificate`, which never completes the handshake), shows its SHA-256 fingerprint and signs in with `--servercert` if the user agrees. The key is kept in `trusted_servers` in UniVPN's data folder.
- **Right after the plugin was installed:** Ubuntu's package creates the account `nm-openconnect` only after the system bus has read the rules for it. The bus then drops the plugin's `SetConfig`, and the connection hangs although the server accepted it. UniVPN asks the bus to read its rules again (`ReloadConfig`, open to every user) before each connection with this plugin. The lab's client starts in that state on purpose.
- **Gateways with split tunneling:** if the server only offers certain networks, only those go through the VPN, also with "All traffic". The Dashboard says so. FortiClient does the same.
- **Recognizing a FortiGate:** `FortiGate.answers` looks for Fortinet's name in the certificate, or for the page `/remote/info` on a server with a proper certificate. Add VPN uses this to correct profiles entered as SSTP or AnyConnect. Checked against one real FortiGate, without signing in.
- **Not supported:** sign-in through a browser (SAML), computer checks (CSD, HostScan) and client certificates. UniVPN recognizes the first two and says so.
- When the server ends a session, UniVPN signs in again with the saved password.

## What stays behind

These come from the plugins and happen without UniVPN too. They carry no traffic.

- OpenConnect leaves an empty interface, `vpn0`, and sometimes `vpn1`. It is used again next time and disappears at restart.
- strongSwan's service keeps running with one routing rule for an empty table.

## Network options and kill switch

`Routing` adds the same options to every VPN type. NetworkManager applies them, so it also undoes them.

| Option | How |
|---|---|
| Networks outside the VPN | A routing rule that sends them to the normal table |
| Only chosen networks in the VPN | Routes for these networks. For IKEv2 the server must agree to them |
| Own DNS servers | Replace the VPN's servers |
| No IPv6 outside the VPN | An "unreachable" IPv6 route, if the VPN has no IPv6 itself |

`RouteGuard` is the kill switch: a second, small connection with four routing rules. Traffic may go to the exceptions, the local network or the VPN's routing table; everything else is unreachable. After setting it up, UniVPN asks the kernel for a route to the internet, and connects only if there is none.

It is not bound to UniVPN's process, so it also holds after a crash. The next start finds it, and the user decides when to unblock.

**Interface names are never reused at once.** NetworkManager 1.54 crashed when a new interface took the name of one that it was still removing. `TunnelSystem.freeName` counts up instead, and a lab test replaces the kill switch 100 times.

## SSH, proxies and Shadowsocks

These are not network interfaces. UniVPN opens one port on `127.0.0.1` that speaks SOCKS5 and HTTP, and forwards each connection through the server. Names are looked up by the server. Only programs that use the proxy are covered, and the dashboard says so. On GNOME, a profile can also set the system's proxy setting.

| | How "Connected" is confirmed | How a loss is noticed |
|---|---|---|
| SSH | Signed in, and the server allows tunnels | Keepalive every 10 seconds, lost after about 30 |
| SOCKS5 | The proxy accepts the sign-in | Repeated every 30 seconds, lost after 3 failures |
| HTTP, HTTPS | The proxy answers a `CONNECT` to its own address like a proxy does | The same |
| Shadowsocks | A website, the profile's test address, answers through the server | Repeated every 5 minutes |

- **Tested with real servers:** OpenSSH (password, Ed25519, RSA, ECDSA, PuTTY 2 and 3 keys, encrypted keys, one-time code, forbidden tunnels, changed identity, lost server), Dante, tinyproxy, stunnel, shadowsocks-rust, and as client also Ubuntu's `shadowsocks-libev`.
- **Not supported:** UDP through the proxy, SSH agents, hardware keys, jump hosts, SSH config files, and proxies that sign in with NTLM, Kerberos or Digest.
- **Not tested:** IPv6 servers, SSH host certificates, company proxies such as Squid.
- **SSH servers that allow only certain targets** (`PermitOpen`) are reported as not allowing tunnels.
- **SSH identity:** a new server's fingerprint is shown and must be accepted. A changed one is always refused. The user's `~/.ssh/known_hosts` is read but never written.
- **Library choice:** `sshj` limits data per connection. With the alternative, JSch, one paused download can hold up all other connections.

### One at a time

UniVPN runs one connection at a time, whether VPN, SSH or proxy. A proxy or SSH tunnel can run next to a VPN that was started elsewhere, and then uses it. Two proxies would need different local ports. Running several at once is not planned for the first release.

## Windows

| Protocol | Route | Needs |
|---|---|---|
| IKEv2, L2TP, SSTP | The VPN client of Windows, through its Remote Access API | Nothing |
| OpenVPN | The service of the official OpenVPN, controlled through OpenVPN's management interface | OpenVPN Community |
| WireGuard | The tunnel service of the official WireGuard for Windows | Nothing. The installer brings `wireguard.exe`. An installed one goes before it |
| Shadowsocks | Separate program | Nothing. The installer brings `sslocal.exe` |
| SSH, proxies | Built in | Nothing |
| AnyConnect, Fortinet | OpenConnect, in a second copy of UniVPN with administrator rights | Nothing. The installer brings OpenConnect |
| IPsec with a group | None yet | |

- **OpenVPN:** `Connected` needs OpenVPN's own message and an adapter in Windows with the VPN's address. The service never closes OpenVPN's input, so that text ends with Ctrl+Z, which Windows programs take as the end. It also takes only 4,096 characters at the start, so only the keys go that way, and the rest is in a file. An RSA key of 4096 bits together with a `tls-crypt` key just fits. The management interface gets one order at a time, and the next one only after the answer: on Windows, OpenVPN reads on while it still works on an order, and two orders can get lost that way. After a connection, UniVPN waits until the service has hung up, because only then are all addresses, routes and name servers put back. The service lets the user do less with the running OpenVPN than Java asks for, so for Java's `ProcessHandle` it has always ended already. UniVPN therefore asks Windows itself, with only the rights that the service gives (`OtherProcess`). Administrators with debug rights, as on GitHub's test computers, and Wine don't show this difference.
- **WireGuard:** `Connected` needs an answer from the server. The driver counts handshakes as received data of the adapter, which every account can read. A server for all traffic (`0.0.0.0/0`) makes WireGuard for Windows block everything else, also the local network. UniVPN says so, and writes two halves instead when the profile has exceptions or UniVPN's own kill switch is on.
- **AnyConnect and Fortinet:** the sign-in is the same as on Linux and runs as the normal user. `OpenConnectHelper` then runs the tunnel with administrator rights. OpenConnect's script, `network.js`, only writes down what the server offers. `OpenConnectRequest.plan` checks it, and `AdapterSetup` gives the VPN's own adapter its addresses, routes and DNS servers. The way to the server is left out of the routes instead of being added to another adapter, so everything goes away with the VPN's adapter, also after a crash. The server decides whether the internet goes into the tunnel, as with NetworkManager on Linux: when it names networks of its own, only these do, also with "All traffic" in the profile. Until version 0.15.3, everything went in, and such servers threw most of it away. Not tested on a real Windows by the project itself yet.
- **Kill switch:** for all of these except SSTP, Shadowsocks, SSH and proxies. See [how it works](PLATFORM_INTEGRATION.md#kill-switch-on-windows). The coordinator lets the VPN's adapter through before it reports `Connected`. WireGuard does that itself, earlier, because it contacts the server only when something goes into the tunnel.
- **Tested so far:** see the [roadmap](ROADMAP.md#windows-step-by-step).

### WireGuard and Shadowsocks for Windows

`packaging/windows/programs.sh` takes `wireguard.exe` and `sslocal.exe` out of the official downloads, checks them against known sums and leaves them unchanged, so the signature of WireGuard's makers stays valid. Both have the MIT licence. The driver inside `wireguard.exe` has one of its own, which allows this together with a program that uses it through its official interface. The licences of all parts are in `LICENSES.txt` next to each program. `wg.exe` is left out: it has the GPL, and UniVPN doesn't need it. New versions of these programs only come with a new version of UniVPN, so look for security updates before each release.

### OpenConnect for Windows

The newest official one is from June 2024, and a program that is years behind shouldn't handle company sign-ins. `packaging/windows/openconnect/build.sh` compiles the current version, 9.21, from its signed source. `packaging/windows/build.sh` puts it into the installer, in a folder of its own.

| Part | Licence | What it asks for |
|---|---|---|
| OpenConnect | LGPL 2.1 | The licence text and the source code of exactly this version |
| GnuTLS, Nettle, GMP, libtasn1 | LGPL, some also GPL | The same. The files must stay replaceable |
| GCC runtime, libxml2, zlib, winpthreads, win-iconv | Permissive, or with an exception for programs like this | The licence text |
| Wintun | Its makers' licence for the finished file | Unchanged, and only together with a program that uses it through its official interface |

It runs as a separate, unchanged program, and all licence texts are in `openconnect/licences`. Whoever publishes such an installer must also offer the source code. `packaging/windows/openconnect/source.sh` puts it into a `.zip`, which belongs next to the installer. This is the reading of the author of the code, not legal advice.

## macOS

WireGuard and OpenVPN connected to real servers on a test Mac with Apple's processor and macOS 15. SSH, proxies and Shadowsocks work as described above.

| Type | Engine | Needs |
|---|---|---|
| WireGuard | The official `wireguard-go` | Nothing. `packaging/macos/build.sh` builds it from its source, and it comes with UniVPN together with its licenses (MIT, and BSD for the parts of Go) |
| OpenVPN | The official OpenVPN | `brew install openvpn`, or MacPorts. UniVPN doesn't include it |

Both run with administrator rights, through [a helper](PLATFORM_INTEGRATION.md#the-helper) that macOS asks for.

- **WireGuard:** `Connected` needs a handshake, which only succeeds when the server accepts the keys. The VPN's name servers are set after that. The tunnel gets the profile's networks without the server's own address, so a change of Wi-Fi doesn't need new routes.
- **OpenVPN:** the same session as on Windows (`:engines:clients`). OpenVPN sets its addresses and routes itself. Name servers come from what the server sends, and UniVPN sets them. The script for name servers that newer versions of OpenVPN bring along is turned off. Profiles with `dev tap` are refused, because macOS has no such interface.
- **Name servers:** a VPN for all traffic answers for all names. One for some networks answers only for the domains that its server names, or for all names if it names none.
- **Not there yet:** AnyConnect, Fortinet, IKEv2, L2TP, SSTP and the kill switch.

## Rules for adapters

1. GPL programs such as OpenVPN run as separate processes. They are not linked or bundled without a license review.
2. Report `Connected` only after the engine or NetworkManager confirms it.
3. Give NetworkManager secrets on request. Do not let it save them in its own files.
4. Declare a capability only when a test proves it.
