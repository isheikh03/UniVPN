# Versions

The versions of UniVPN since 0.14.0, with their files. **Take the newest one** unless you have a reason not to: older versions have faults that were corrected later, and get no updates. The [installation guide](INSTALLATION.md) says how to install each file, and the [README](../README.md#download) what works on which system.

Each version has its own checksums. Compare them before you install a file.

## Going back to an older version

Your profiles and saved passwords stay, because all versions so far store them the same way. Make a copy anyway: **VPN Profiles > Export** in 0.15.0 or newer.

| System | How |
|---|---|
| Debian, Ubuntu | `sudo apt install --allow-downgrades ./<file>.deb` |
| Fedora, Red Hat family | `sudo dnf install ./<file>.rpm` |
| Windows | Remove UniVPN in **Settings > Apps** first, as the installer doesn't replace a newer version. Then install the older one |
| AppImage, macOS | Close UniVPN and use the older file instead |

Going back from 0.15.3 was tested with 0.13.3, a version before these, on Ubuntu 24.04 and Fedora, and in Wine instead of a real Windows.

## 0.16.1 (newest)

2027-01-01. On Linux, websites open as before when an OpenVPN server carries only its own networks: UniVPN notices it after connecting, and remembers it in the profile. Such a VPN is no longer said to be "not answering" when all is well.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.16.1_amd64.deb](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/univpn_0.16.1_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.16.1-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/univpn-0.16.1-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.16.1-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/UniVPN-0.16.1-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.16.1-setup.exe](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/UniVPN-0.16.1-setup.exe) | 73 MB |
| Windows | [UniVPN-0.16.1.msi](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/UniVPN-0.16.1.msi) | 73 MB |
| Mac with Apple's processor | [UniVPN-0.16.1-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/UniVPN-0.16.1-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.16.1-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/UniVPN-0.16.1-mac-x64.zip) | 55 MB |
| Source of OpenConnect | [UniVPN-0.16.1-openconnect-source.zip](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/UniVPN-0.16.1-openconnect-source.zip) | 80 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/54a8d9f69a8e9708286d74b518e9cd3eaae2c272/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/e90f79f1439a08060e99b9c0f53e471495a5da4f)

## 0.16.0

2027-01-01. UniVPN looks for new versions, and downloads, installs and opens them with one click under **About UniVPN**. It accepts only updates that its publisher signed. The daily check can be turned off in Settings.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.16.0_amd64.deb](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/univpn_0.16.0_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.16.0-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/univpn-0.16.0-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.16.0-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/UniVPN-0.16.0-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.16.0-setup.exe](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/UniVPN-0.16.0-setup.exe) | 73 MB |
| Windows | [UniVPN-0.16.0.msi](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/UniVPN-0.16.0.msi) | 73 MB |
| Mac with Apple's processor | [UniVPN-0.16.0-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/UniVPN-0.16.0-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.16.0-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/UniVPN-0.16.0-mac-x64.zip) | 55 MB |
| Source of OpenConnect | [UniVPN-0.16.0-openconnect-source.zip](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/UniVPN-0.16.0-openconnect-source.zip) | 80 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/eba6bcb2009e993dcb6d7a49e017ef6dd097683b/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/e8b558813ef76ad4d1a92c95d55d9086cb6be063)

## 0.15.5

2027-01-01. With OpenVPN on Windows and macOS, the server decides whether the internet goes through the VPN, so that websites open when it carries only its own networks. For every type of VPN, UniVPN says when no website opens, and can change the profile with one click.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.15.5_amd64.deb](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/univpn_0.15.5_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.15.5-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/univpn-0.15.5-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.15.5-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/UniVPN-0.15.5-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.15.5-setup.exe](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/UniVPN-0.15.5-setup.exe) | 73 MB |
| Windows | [UniVPN-0.15.5.msi](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/UniVPN-0.15.5.msi) | 73 MB |
| Mac with Apple's processor | [UniVPN-0.15.5-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/UniVPN-0.15.5-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.15.5-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/UniVPN-0.15.5-mac-x64.zip) | 55 MB |
| Source of OpenConnect | [UniVPN-0.15.5-openconnect-source.zip](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/UniVPN-0.15.5-openconnect-source.zip) | 80 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/e7171e6e2733c0b604d675249e2b728267352e18/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/ffcfebad5738a20f1fff754027a7906c897d79d4)

## 0.15.4

2026-12-30. On Windows, Fortinet and AnyConnect send only the company's networks through the VPN when the server wants that, so that websites open as on Linux. For these types and the kill switch, Windows asks for an administrator only once.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.15.4_amd64.deb](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/univpn_0.15.4_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.15.4-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/univpn-0.15.4-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.15.4-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/UniVPN-0.15.4-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.15.4-setup.exe](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/UniVPN-0.15.4-setup.exe) | 73 MB |
| Windows | [UniVPN-0.15.4.msi](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/UniVPN-0.15.4.msi) | 73 MB |
| Mac with Apple's processor | [UniVPN-0.15.4-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/UniVPN-0.15.4-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.15.4-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/UniVPN-0.15.4-mac-x64.zip) | 55 MB |
| Source of OpenConnect | [UniVPN-0.15.4-openconnect-source.zip](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/UniVPN-0.15.4-openconnect-source.zip) | 80 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/3f95177c3425985fd011556675fd7c7ddd16a85d/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/7a116154b80f98d13df246273e28e82a69cc6225)

## 0.15.3

2026-12-30. OpenVPN on Windows no longer gives up on ordinary accounts while it is still starting. If OpenVPN stops, its own reason is shown.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.15.3_amd64.deb](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/univpn_0.15.3_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.15.3-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/univpn-0.15.3-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.15.3-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/UniVPN-0.15.3-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.15.3-setup.exe](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/UniVPN-0.15.3-setup.exe) | 73 MB |
| Windows | [UniVPN-0.15.3.msi](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/UniVPN-0.15.3.msi) | 73 MB |
| Mac with Apple's processor | [UniVPN-0.15.3-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/UniVPN-0.15.3-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.15.3-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/UniVPN-0.15.3-mac-x64.zip) | 55 MB |
| Source of OpenConnect | [UniVPN-0.15.3-openconnect-source.zip](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/UniVPN-0.15.3-openconnect-source.zip) | 80 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/992579fc176095aebf71ef4bb35ae99462d09f4d/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/09a77f262c6a35821d0542e1bb388da7d8c0a3c1)

## 0.15.2

2026-12-30. WireGuard, Shadowsocks and OpenConnect come with the Windows installer, so only OpenVPN has to be installed separately.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.15.2_amd64.deb](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/univpn_0.15.2_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.15.2-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/univpn-0.15.2-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.15.2-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/UniVPN-0.15.2-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.15.2-setup.exe](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/UniVPN-0.15.2-setup.exe) | 73 MB |
| Windows | [UniVPN-0.15.2.msi](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/UniVPN-0.15.2.msi) | 73 MB |
| Mac with Apple's processor | [UniVPN-0.15.2-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/UniVPN-0.15.2-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.15.2-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/UniVPN-0.15.2-mac-x64.zip) | 55 MB |
| Source of OpenConnect | [UniVPN-0.15.2-openconnect-source.zip](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/UniVPN-0.15.2-openconnect-source.zip) | 80 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/c4ae35f38f16548914879c015121fd7aa13425bf/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/843bf9a9ce84287a541c7096cfec2b11b532703c)

## 0.15.1

2026-12-30. UniVPN opens by itself after installing. For Windows there is also a setup `.exe`.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.15.1_amd64.deb](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/univpn_0.15.1_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.15.1-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/univpn-0.15.1-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.15.1-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/UniVPN-0.15.1-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.15.1-setup.exe](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/UniVPN-0.15.1-setup.exe) | 60 MB |
| Windows | [UniVPN-0.15.1.msi](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/UniVPN-0.15.1.msi) | 60 MB |
| Mac with Apple's processor | [UniVPN-0.15.1-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/UniVPN-0.15.1-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.15.1-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/UniVPN-0.15.1-mac-x64.zip) | 55 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/bb8ab8ada31f61d2b86f06b14dbd621f63ec51f3/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/ced3f05818191b2fbad27e6d7e18d8eac633979f)

## 0.15.0

2026-12-30. Export and import of profiles, to move them to another computer. First packages for macOS.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.15.0_amd64.deb](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/univpn_0.15.0_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.15.0-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/univpn-0.15.0-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.15.0-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/UniVPN-0.15.0-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.15.0.msi](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/UniVPN-0.15.0.msi) | 60 MB |
| Mac with Apple's processor | [UniVPN-0.15.0-mac-arm64.zip](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/UniVPN-0.15.0-mac-arm64.zip) | 53 MB |
| Mac with an Intel processor | [UniVPN-0.15.0-mac-x64.zip](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/UniVPN-0.15.0-mac-x64.zip) | 55 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/9952c3cb37e37e06b73cef54665c88a45eadd994/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/23dab3501f133a7ecee5be6443fecc6456b4c6f4)

## 0.14.1

2026-12-29. OpenVPN no longer hangs on Windows while it starts.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.14.1_amd64.deb](https://github.com/isheikh03/UniVPN/raw/a98d2d6600b34fece10fd4f236a0a947b2096bc8/univpn_0.14.1_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.14.1-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/a98d2d6600b34fece10fd4f236a0a947b2096bc8/univpn-0.14.1-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.14.1-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/a98d2d6600b34fece10fd4f236a0a947b2096bc8/UniVPN-0.14.1-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.14.1.msi](https://github.com/isheikh03/UniVPN/raw/a98d2d6600b34fece10fd4f236a0a947b2096bc8/UniVPN-0.14.1.msi) | 60 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/a98d2d6600b34fece10fd4f236a0a947b2096bc8/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/fe161e21e199d09da3127e64ebd8e32ada20667f)

## 0.14.0

2026-12-29. Windows: OpenVPN, WireGuard, Shadowsocks, AnyConnect, Fortinet, a kill switch and the proxy setting. The packages are about half as large as before.

| System | Download | Size |
|---|---|---|
| Debian, Ubuntu | [univpn_0.14.0_amd64.deb](https://github.com/isheikh03/UniVPN/raw/074b875d2bb02cd85769e7282f606ad84e977490/univpn_0.14.0_amd64.deb) | 38 MB |
| Fedora, Red Hat family, openSUSE | [univpn-0.14.0-1.x86_64.rpm](https://github.com/isheikh03/UniVPN/raw/074b875d2bb02cd85769e7282f606ad84e977490/univpn-0.14.0-1.x86_64.rpm) | 38 MB |
| Other Linux systems | [UniVPN-0.14.0-x86_64.AppImage](https://github.com/isheikh03/UniVPN/raw/074b875d2bb02cd85769e7282f606ad84e977490/UniVPN-0.14.0-x86_64.AppImage) | 48 MB |
| Windows | [UniVPN-0.14.0.msi](https://github.com/isheikh03/UniVPN/raw/074b875d2bb02cd85769e7282f606ad84e977490/UniVPN-0.14.0.msi) | 60 MB |

[Checksums](https://github.com/isheikh03/UniVPN/raw/074b875d2bb02cd85769e7282f606ad84e977490/SHA256SUMS) · [Source code](https://github.com/isheikh03/UniVPN/tree/8d58e1c384a4cfd1dab40322dc124243ef5042ef)
