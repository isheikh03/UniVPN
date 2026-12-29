# UniVPN

A desktop VPN client for Linux, with Windows and macOS planned. Version 0.13.3 is complete for Linux, up to the points in the [roadmap](docs/ROADMAP.md#before-a-public-release) that need a decision, an account or another computer.

> **Every VPN type that UniVPN offers can connect, except PPTP**, which is insecure and hidden by default. Some types need an extra package from your system; UniVPN says which one.

## What works

| Area | Status |
|---|---|
| Profiles: create, edit, duplicate, delete, group, search, favorite, default | Works |
| Import of `.ovpn` and WireGuard `.conf` files | Works |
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
| Running in the background with a tray icon and notifications, starting at sign-in, connecting at start | Works. The tray icon needs a desktop that shows them |
| Connection history with the steps of each connection | Works |
| PPTP, split tunneling by app | Not implemented |
| Windows | In progress: SSH tunnels and proxies. Not yet tested on a real Windows |
| macOS | Not implemented |

## Quick start

```bash
./gradlew :app:run          # run from source
./gradlew check             # all automated tests
packaging/linux/build.sh    # build the .deb, .rpm and AppImage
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
