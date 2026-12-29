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
| 8 | Windows and macOS | In progress, see below |
| 9 | Security review, signing, AppImage and RPM, release testing | Done for Linux, see below |

Phase 7 leaves out two things: split tunneling by app, which needs a helper with administrator rights, and PPTP, which is insecure. Fortinet was tested against a simulated gateway and one real FortiGate.

## Windows, step by step

| Step | Content | Status |
|---|---|---|
| 1 | The app itself, Credential Manager, network status, tray, start at sign-in, installer, SSH tunnels and proxies | Written. SSH tunnels and the installer from GitHub passed on a real Windows. Proxies had no real server there yet |
| 2 | IKEv2, L2TP and SSTP with the VPN client that is part of Windows | L2TP and SSTP passed every test on a real Windows. IKEv2 connects and reconnects there too. Its message for a wrong password is fixed, but not proven yet |
| 3 | OpenVPN, WireGuard and Shadowsocks with their official programs | WireGuard and Shadowsocks passed on a real Windows, except for the question for administrator rights, which the test computer never asks. OpenVPN connects there too. Profiles with a certificate and a key, such as those from Sophos firewalls, failed because OpenVPN's service takes only a short text. That is fixed and not proven yet |
| 4 | The proxy setting of Windows. AnyConnect and Fortinet with an OpenConnect that UniVPN compiles itself | Written, not tested at all |
| 5 | Kill switch, with the network filters of Windows | Written, not tested at all. It needs a computer to test on that may lose its connection |
| 6 | IPsec with a group name | Open. No maintained client for Windows is known |

## macOS, step by step

| Step | Content | Status |
|---|---|---|
| 1 | The app itself, Keychain, network status, menu bar, start at sign-in, SSH tunnels, proxies, Shadowsocks, `UniVPN.app` for both kinds of Mac | Installs, starts and ends on a test Mac with Apple's processor and macOS 15, and keeps secrets in its Keychain. Never run on an Intel Mac |
| 2 | The proxy setting of macOS | Open. Can use the helper of step 3 |
| 3 | WireGuard and OpenVPN, with a helper that has administrator rights | Both connect to real servers on the test Mac, and clean up. The question for the administrator's password was never seen, because the test computer allows it without asking |
| 4 | AnyConnect and Fortinet with OpenConnect, then IKEv2 and L2TP | Open. Can use the helper of step 3 |
| 5 | Kill switch | Open. Can use the helper of step 3 |

## Before a public release

These need a decision, an account or another person:

- **A signing key.** The build can sign, but the key must belong to whoever publishes UniVPN.
- **Automatic updates.** They need a place to download from, such as a package repository, and the signing key. Until then, users install new versions by hand. UniVPN never checks for updates.
- **An independent security audit.** The review so far was done by the author of the code.
- **Real servers.** At least one real Cisco ASA and Windows VPN server, and a FortiGate with one-time codes.
- **Windows.** An installer without a paid code-signing certificate makes Windows show a warning.
- **macOS.** A Mac to test on, and a paid Apple Developer account. Without the account, macOS warns before the first start, and asks again for each saved password after every update.
- **Accessibility** with a screen reader has not been tested.

## Open decisions

- **How VPNs connect on macOS.** For now with the official programs and a helper that has administrator rights, as on Windows, because that needs no Apple account. Apple's own way is a Network Extension. It needs the paid account and a part written in Swift, and would make the helper unnecessary.
- **Order of phases.** The specification puts SSH and proxies before OpenVPN and WireGuard. They were swapped, because OpenVPN and WireGuard are the main use and share the NetworkManager work.
- **License of UniVPN.** Closed source is assumed. This affects which programs can be bundled.
- **OpenConnect in the Windows installer.** See [its licences](VPN_ENGINE_INTEGRATION.md#openconnect-for-windows). The published installer doesn't contain it.
