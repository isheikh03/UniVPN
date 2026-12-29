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
| 8 | Windows and macOS | Windows in progress, see below. macOS not started |
| 9 | Security review, signing, AppImage and RPM, release testing | Done for Linux, see below |

Phase 7 leaves out two things: split tunneling by app, which needs a helper with administrator rights, and PPTP, which is insecure. Fortinet was tested against a simulated gateway and one real FortiGate.

## Windows, step by step

| Step | Content | Status |
|---|---|---|
| 1 | The app itself, Credential Manager, network status, tray, start at sign-in, installer, SSH tunnels and proxies | Written. SSH tunnels and the installer from GitHub passed on a real Windows. Proxies had no real server there yet |
| 2 | IKEv2, L2TP and SSTP with the VPN client that is part of Windows | Being tested. All three connected on a real Windows. Reconnecting quickly can fail, and the fix for that is not proven yet |
| 3 | OpenVPN, WireGuard and Shadowsocks with their official programs | Written. OpenVPN and Shadowsocks connected with the official Windows programs under Wine. WireGuard accepted UniVPN's settings there, but its driver needs a real Windows. Nothing is proven on a real Windows yet |
| 4 | Kill switch, AnyConnect and Fortinet, which need a current OpenConnect for Windows, the proxy setting of Windows | Planned |

## Before a public release

These need a decision, an account or another person:

- **A signing key.** The build can sign, but the key must belong to whoever publishes UniVPN.
- **Automatic updates.** They need a place to download from, such as a package repository, and the signing key. Until then, users install new versions by hand. UniVPN never checks for updates.
- **An independent security audit.** The review so far was done by the author of the code.
- **Real servers.** At least one real Cisco ASA and Windows VPN server, and a FortiGate with one-time codes.
- **Windows.** An installer without a paid code-signing certificate makes Windows show a warning.
- **macOS.** A paid Apple Developer account, for signing and for the Network Extension.
- **Accessibility** with a screen reader has not been tested.

## Open decisions

- **Order of phases.** The specification puts SSH and proxies before OpenVPN and WireGuard. They were swapped, because OpenVPN and WireGuard are the main use and share the NetworkManager work.
- **License of UniVPN.** Closed source is assumed. This affects which programs can be bundled.
