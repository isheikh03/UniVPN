# Roadmap

| Phase | Content | Status |
|---|---|---|
| 1 | Foundation, UI, profiles, import, keyring, `.deb` | Done |
| 2 | NetworkManager integration: state, plugins, devices, monitoring | Done |
| 3 | Engine contract, connection lifecycle, progress and errors, OpenVPN engine | Done |
| 4 | WireGuard engine | Done |
| 5 | SSH tunnels, SOCKS5, HTTP and HTTPS proxies, Shadowsocks | Done |
| 6 | Tray, notifications, background operation | Done |
| 7 | IKEv2/IPsec, company VPNs, kill switch, split tunneling, DNS, IPv6 | Done, see the note |
| 8 | Windows and macOS | Waiting for a Windows and a macOS computer |
| 9 | Security review, signing, AppImage and RPM, release testing | Done for Linux, see below |

Phase 7 leaves out two things: split tunneling by app, which needs a helper with administrator rights, and PPTP, which is insecure. Fortinet was tested against a simulated gateway and one real FortiGate.

## Before a public release

These need a decision, an account or another person:

- **A signing key.** The build can sign, but the key must belong to whoever publishes UniVPN.
- **Automatic updates.** They need a place to download from, such as a package repository, and the signing key. Until then, users install new versions by hand. UniVPN never checks for updates.
- **An independent security audit.** The review so far was done by the author of the code.
- **Real servers.** At least one real Cisco ASA and Windows VPN server, and a FortiGate with one-time codes.
- **Windows and macOS.** Each needs its own engines, credential storage and installer, built and tested there. macOS also needs a paid Apple Developer account.
- **Accessibility** with a screen reader has not been tested.

## Open decisions

- **Order of phases.** The specification puts SSH and proxies before OpenVPN and WireGuard. They were swapped, because OpenVPN and WireGuard are the main use and share the NetworkManager work.
- **License of UniVPN.** Closed source is assumed. This affects which programs can be bundled.
