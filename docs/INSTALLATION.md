# Installation

UniVPN needs a 64-bit x86 computer, or a Mac of any kind. Java is included. The [downloads](../README.md#download) have a list of checksums, `SHA256SUMS`.

## Linux

| System | File | Install |
|---|---|---|
| Debian, Ubuntu | `univpn_0.16.0_amd64.deb` | `sudo apt install ./univpn_0.16.0_amd64.deb` |
| Fedora, Red Hat family | `univpn-0.16.0-1.x86_64.rpm` | `sudo dnf install ./univpn-0.16.0-1.x86_64.rpm` |
| openSUSE | the same | `sudo zypper install --allow-unsigned-rpm ./univpn-0.16.0-1.x86_64.rpm` |
| Others | `UniVPN-0.16.0-x86_64.AppImage` | Make it executable and start it. Nothing is installed |

After installing or updating the `.deb` or `.rpm`, UniVPN opens by itself for the person at the screen. It then also is in the application menu. If UniVPN was running while you installed a newer package by hand, quit it and start it again.

Installing, starting and removing were tested in containers on Debian 12 and 13, Ubuntu 22.04, 24.04 and 26.04, Fedora 45, Rocky Linux 9 and openSUSE Leap 16.1. The AppImage was tested on Debian 13 and Ubuntu 22.04.

The AppImage needs `fusermount3` from the package `fuse3`, which most desktops have. Without it, start it with `APPIMAGE_EXTRACT_AND_RUN=1`. If you move the file, turn "Start UniVPN when I sign in" off and on again.

If the downloads have a `SHA256SUMS.asc`, check the files first:

```bash
gpg --verify SHA256SUMS.asc && sha256sum --check --ignore-missing SHA256SUMS
```

## Updating

Since version 0.16.0, UniVPN looks for a new version once a day. If there is one, **Update available** appears at the bottom of the menu, and a notification once. **About UniVPN > Update now** downloads and installs it, closes UniVPN and opens the new version. A VPN that is connected is disconnected. Your profiles and passwords stay. **Check for updates** on the same page looks at once.

| System | What happens |
|---|---|
| `.deb`, `.rpm` | Your system asks for an administrator's permission |
| AppImage | The file is replaced and keeps its name. It must be in a folder where you may write |
| Windows | UniVPN closes, and then Windows asks for an administrator's permission. If you refuse, the old version opens again |
| macOS | `UniVPN.app` is replaced. This was not tried on a Mac yet. If it doesn't work, quit UniVPN and replace `UniVPN.app` in Applications by hand |

If this copy of UniVPN can't replace itself, the page leads to the downloads instead. Install the newer file like the first one. Versions before 0.16.0 have to be updated that way once.

To stop the daily check, turn off **Settings > Look for updates**. The check reads a public file on GitHub, and UniVPN installs only what is [signed by its publisher](SECURITY.md#updates).

## Windows

This is an early version. The [README](../README.md#download) says what works.

1. Open `UniVPN-0.16.0-setup.exe` or `UniVPN-0.16.0.msi`. Both install the same program, and each can update what the other installed. Windows asks for administrator rights, because UniVPN is installed for all users.
2. The installer isn't signed, so Windows can show "Windows protected your PC". Compare the checksum first: `Get-FileHash UniVPN-0.16.0-setup.exe` in PowerShell, or the same with the `.msi`, must give the value in `SHA256SUMS`. Then choose **More info > Run anyway**.
3. UniVPN opens by itself when the installation is done. Later, start it from the Start menu. For an installation without windows, run `UniVPN-0.16.0-setup.exe /S` or `msiexec /i UniVPN-0.16.0.msi /qn` as administrator. Then nothing opens.

A newer version replaces the old one and keeps your profiles. To remove UniVPN, use **Settings > Apps**. Your data stays in `%LOCALAPPDATA%\UniVPN`, and saved passwords in the Windows Credential Manager. To remove those too, choose **Settings > Saved credentials > Remove all** in UniVPN before you uninstall it.

### What the VPN types need on Windows

Only OpenVPN needs a program that you install yourself. Get it only from its own website. The others come with UniVPN, unchanged as their makers publish them, or compiled from the official source for OpenConnect. Each has its licences in its folder.

| VPN type | What you do |
|---|---|
| OpenVPN | "OpenVPN Community" from [openvpn.net/community](https://openvpn.net/community/). An account without administrator rights must be in the group "OpenVPN Administrators" |
| WireGuard | Nothing. At the first connection, Windows asks once for an administrator's permission. If WireGuard for Windows is installed, UniVPN uses that one |
| Shadowsocks | Nothing. To use another version, copy its `sslocal.exe` into `%LOCALAPPDATA%\UniVPN\programs` |
| Cisco AnyConnect, Fortinet | Nothing. At the first connection, Windows asks once for an administrator's permission. New, and hardly tested on Windows yet. They use OpenConnect, whose [source code](https://github.com/isheikh03/UniVPN/raw/downloads/UniVPN-0.16.0-openconnect-source.zip) you can get here too |
| IKEv2, L2TP, SSTP, SSH, proxies | Nothing |

The kill switch needs an administrator's permission once. It is the same one as for AnyConnect and Fortinet, so whichever you use first asks, and the other doesn't. It is new and hasn't been tested on Windows.

The permission counts for your Windows account, also after an update. It is taken back when you uninstall UniVPN.

IPsec with a group name can be saved, but not connected yet.

This installer was built on Linux. Installing, starting and removing it were tested with Wine. An installer made on Windows itself passed the same on a real Windows.

## macOS

This is a first version. It was tried only on a test Mac with Apple's processor and macOS 15, never on an Intel Mac. It needs macOS 12 or newer.

1. [Download](../README.md#download) the file for your Mac: `UniVPN-0.16.0-mac-arm64.zip` for Apple's own processors (M1 and newer), `UniVPN-0.16.0-mac-x64.zip` for Intel. **Apple menu > About This Mac** tells you which one you have.
2. Open the `.zip`, move `UniVPN.app` to your **Applications** folder and open it there.
3. macOS says that it can't check UniVPN, because it isn't signed with an Apple account. Open **System Settings > Privacy & Security**, scroll down and choose **Open Anyway**. This is needed once for each version. A program from a `.zip` can't open by itself on macOS.

SSH tunnels and SOCKS5, HTTP and HTTPS proxies need nothing else, and neither does WireGuard. OpenVPN needs `brew install openvpn` and Shadowsocks `brew install shadowsocks-rust`, both from [Homebrew](https://brew.sh). All other VPN types can be saved, but not connected yet.

For the first WireGuard or OpenVPN connection after each start of UniVPN, macOS asks for the name and password of an administrator. There is no kill switch on macOS yet.

UniVPN can't change the proxy setting of macOS yet. Set up your programs by hand, or enter the address in **System Settings > Network**, your connection, **Details > Proxies**. Remove it there when you disconnect.

After an update, macOS can ask whether UniVPN may use its saved passwords. Choose **Always Allow**.

To remove UniVPN, turn off "Start UniVPN when I sign in", choose **Settings > Saved credentials > Remove all**, quit it and move it to the Trash. Your data is in `~/Library/Application Support/UniVPN`.

## What the VPN types need on Linux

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

## Uninstall on Linux

```bash
sudo apt remove univpn      # or: sudo dnf remove univpn, sudo zypper remove univpn
```

For the AppImage, delete the file.

Your data stays. To remove it as well:

1. Before uninstalling, choose **Settings > Saved credentials > Remove all**.
2. If you turned on "Start UniVPN when I sign in", turn it off.
3. Delete `~/.local/share/univpn`.

## Not available yet

Packages for Windows and macOS that these systems trust without a warning, and Linux packages signed by a published key.
