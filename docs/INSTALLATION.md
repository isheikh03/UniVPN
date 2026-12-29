# Installation

UniVPN needs 64-bit x86 Linux. Java is included.

| System | File | Install |
|---|---|---|
| Debian, Ubuntu | `univpn_0.13.3_amd64.deb` | `sudo apt install ./univpn_0.13.3_amd64.deb` |
| Fedora, Red Hat family | `univpn-0.13.3-1.x86_64.rpm` | `sudo dnf install ./univpn-0.13.3-1.x86_64.rpm` |
| openSUSE | the same | `sudo zypper install --allow-unsigned-rpm ./univpn-0.13.3-1.x86_64.rpm` |
| Others | `UniVPN-0.13.3-x86_64.AppImage` | Make it executable and start it. Nothing is installed |

UniVPN then appears in the application menu, except as an AppImage.

Installing, starting and removing were tested in containers on Debian 12 and 13, Ubuntu 22.04, 24.04 and 26.04, Fedora 45, Rocky Linux 9 and openSUSE Leap 16.1. The AppImage was tested on Debian 13 and Ubuntu 22.04.

The AppImage needs `fusermount3` from the package `fuse3`, which most desktops have. Without it, start it with `APPIMAGE_EXTRACT_AND_RUN=1`. If you move the file, turn "Start UniVPN when I sign in" off and on again.

If the release has a `SHA256SUMS.asc`, check the files first:

```bash
gpg --verify SHA256SUMS.asc && sha256sum --check --ignore-missing SHA256SUMS
```

## What the VPN types need

WireGuard needs nothing else. For the other VPN types, install the package for the ones you use. These are the names on Debian and Ubuntu. Fedora and openSUSE call them `NetworkManager-openvpn` and so on, and may not offer all of them.

| VPN type | Packages |
|---|---|
| OpenVPN | `network-manager-openvpn` |
| IKEv2 | `network-manager-strongswan libcharon-extra-plugins libcharon-extauth-plugins` |
| IPsec with a group (Cisco style) | `network-manager-vpnc` |
| L2TP/IPsec | `network-manager-l2tp` |
| SSTP | `network-manager-sstp` |
| Cisco AnyConnect, Fortinet | `network-manager-openconnect` |

For example:

```bash
sudo apt install network-manager-openvpn
```

Diagnostics shows which ones are installed, and each guide under User Guideline has the command to copy. The connections themselves were only tested on Ubuntu 26.04.

Shadowsocks profiles need `shadowsocks-libev`, or `shadowsocks-rust` for the encryption types that start with `2022-`:

```bash
sudo apt install shadowsocks-libev
```

SSH tunnels and SOCKS5, HTTP and HTTPS proxies need nothing else.

A system keyring is needed to save passwords. Standard GNOME and KDE desktops have one.

On GNOME, the tray icon needs the AppIndicator extension. Ubuntu includes it; turn it on in the Extensions app if the icon is missing. UniVPN also works without it.

## Upgrade

Install the newer package the same way. Profiles are kept, and the database is copied before it is upgraded.

## Uninstall

```bash
sudo apt remove univpn      # or: sudo dnf remove univpn, sudo zypper remove univpn
```

For the AppImage, delete the file.

Your data stays. To remove it as well:

1. Before uninstalling, choose **Settings > Saved credentials > Remove all**.
2. If you turned on "Start UniVPN when I sign in", turn it off.
3. Delete `~/.local/share/univpn`.

## Not available yet

A tested Windows package, a macOS package, automatic updates, and packages signed by a published key.
