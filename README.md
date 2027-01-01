# UniVPN

A desktop VPN client for Linux, with an early version for Windows and a first one for macOS. Version 0.16.1 is complete for Linux, up to the points in the [roadmap](docs/ROADMAP.md#before-a-public-release) that need a decision, an account or another computer.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/dashboard-dark.png">
  <img src="docs/images/dashboard-light.png" alt="The UniVPN dashboard, connected to an example VPN: a large Disconnect button, the traffic of the connection and the list of saved VPNs">
</picture>

## Download

For 64-bit computers (x86-64), and for Macs with macOS 12 or newer. Java is included.

| System | Download |
|---|---|
| Debian, Ubuntu | [univpn_0.16.1_amd64.deb](https://github.com/isheikh03/UniVPN/raw/downloads/univpn_0.16.1_amd64.deb) |
| Fedora, Red Hat family, openSUSE | [univpn-0.16.1-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/downloads/univpn-0.16.1-1.x86_64.rpm) |
| Other Linux systems | [UniVPN-0.16.1-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.1-x86_64.AppImage) |
| Windows (early version) | [UniVPN-0.16.1-setup.exe](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.1-setup.exe) or [UniVPN-0.16.1.msi](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.1.msi)<br>Both install the same |
| Mac with Apple's processor, M1 or newer (first version) | [UniVPN-0.16.1-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.1-mac-arm64.zip) |
| Mac with an Intel processor (first version) | [UniVPN-0.16.1-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.1-mac-x64.zip) |

[How to install](docs/INSTALLATION.md) · [Older versions](docs/VERSIONS.md) · [Checksums](https://github.com/isheikh03/UniVPN/raw/downloads/SHA256SUMS)

> **Windows is an early version.** OpenVPN, WireGuard, IKEv2, L2TP, SSTP, SSH tunnels and Shadowsocks connected on a test computer with Windows, to servers made for the tests. Only OpenVPN needs [one more program](docs/INSTALLATION.md#what-the-vpn-types-need-on-windows). WireGuard, Shadowsocks and OpenConnect are included. AnyConnect, Fortinet, the kill switch and the proxy setting are new and not tested on Windows. IPsec with a group name can be saved, but not connected yet. The installer isn't signed, so Windows shows a warning. The [source code of OpenConnect](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.1-openconnect-source.zip) and its libraries is there for everyone who wants it.

> **macOS has a first version.** WireGuard and OpenVPN connected on a test Mac with Apple's processor and macOS 15, to servers made for the tests. The file for Intel was never tried on an Intel Mac. OpenVPN and Shadowsocks need [one more program](docs/INSTALLATION.md#macos). There is no kill switch, and the other VPN types can be saved, but not connected yet. UniVPN isn't signed with an Apple account, so macOS stops the first start until you [allow it in the system settings](docs/INSTALLATION.md#macos).

> **On Linux, every VPN type that UniVPN offers can connect, except PPTP**, which is insecure and hidden by default. Some types need an extra package from your system; UniVPN says which one.

## What works on Linux

| Area | Status |
|---|---|
| Profiles: create, edit, duplicate, delete, group, search, favorite, default | Works |
| Import of `.ovpn` and WireGuard `.conf` files | Works |
| Moving all or selected profiles to another computer with one file, with passwords and keys if you want. The file is then encrypted with a password you choose | Works. Tested on Linux and on Windows, but not yet from one to the other |
| Credentials in the system keyring (Secret Service) | Works |
| Dashboard list of all profiles with search, favorites and groups; connecting or switching with one click | Works |
| User Guideline: step-by-step setup for Sophos, FortiClient, Cisco, AWS, pfSense, routers, Windows Server, Synology, VPN services and every VPN type | Works. The examples are checked against the real forms |
| First-run setup, diagnostics, settings, light and dark themes | Works |
| Live network status, system VPN and plugin detection through NetworkManager | Works |
| Connecting OpenVPN: certificates, passwords, one-time codes, cancel, reconnect, traffic counters | Works, tested against a local server |
| SSH tunnels: passwords, OpenSSH, PEM and PuTTY keys, one-time codes, server identity check | Works, tested against a local server |
| SOCKS5, HTTP and HTTPS proxies, Shadowsocks, optional use as the GNOME system proxy | Works, tested against local servers |
| Connecting WireGuard: preshared keys, IPv4 and IPv6 in the tunnel, check that the server answers | Works, tested against a local server |
| IKEv2, IPsec (Cisco style), L2TP/IPsec, SSTP, Cisco AnyConnect | Works, tested against servers in a closed test network |
| Fortinet SSL VPN | Works. Connected to one real FortiGate with a username and password. Realms and one-time codes only tested against a simulated gateway |
| Kill switch that also holds when UniVPN crashes | Works, tested, for all VPN types except SSTP. Not for SSH and proxies |
| Split tunneling by network, own DNS servers, IPv6 blocking | Works, per profile |
| Local database with upgrades, integrity check, backup and restore | Works |
| `.deb`, `.rpm` and AppImage with bundled Java runtime | Work, tested on eight distributions |
| Updates from inside: UniVPN tells you about a new version, and downloads, installs and starts it with one click | Works, tested with the packages in containers. Not tried on a real Windows or a Mac yet |
| Running in the background with a tray icon and notifications, starting at sign-in, connecting at start | Works. The tray icon needs a desktop that shows them |
| Connection history with the steps of each connection | Works |
| PPTP, split tunneling by app | Not implemented |
| Windows | Early version, see [Download](#download) |
| macOS | First version, for WireGuard, OpenVPN, SSH tunnels, proxies and Shadowsocks. See [Download](#download) and the [roadmap](docs/ROADMAP.md#macos-step-by-step) |

## Quick start

```bash
./gradlew :app:run          # run from source
./gradlew check             # all automated tests
packaging/linux/build.sh    # build the .deb, .rpm and AppImage
packaging/windows/build.sh  # build the Windows installer, also on Linux
packaging/macos/build.sh    # build UniVPN.app for Macs, also on Linux
```

You need Java 17 or newer to start Gradle. It downloads JDK 25 for the build by itself.

## Documentation

[Architecture](docs/ARCHITECTURE.md) ·
[Technical design](docs/TECHNICAL_DESIGN.md) ·
[Database](docs/DATABASE_DESIGN.md) ·
[Security](docs/SECURITY.md) ·
[VPN engines](docs/VPN_ENGINE_INTEGRATION.md) ·
[Platforms](docs/PLATFORM_INTEGRATION.md) ·
[UI guidelines](docs/UI_UX_GUIDELINES.md) ·
[Build and run](docs/BUILD_AND_RUN.md) ·
[Installation](docs/INSTALLATION.md) ·
[Contributing](docs/CONTRIBUTING.md) ·
[Roadmap](docs/ROADMAP.md)
