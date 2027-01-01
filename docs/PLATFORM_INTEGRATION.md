# Platform integration

## Linux

| Feature | How | Changes the system? |
|---|---|---|
| Network status, devices, routes, DNS, system VPNs | NetworkManager over the system D-Bus | No |
| OpenVPN, IKEv2, IPsec, L2TP, SSTP, AnyConnect, Fortinet | NetworkManager with a plugin for each | A temporary connection, removed on disconnect |
| Kill switch | Routing rules in a second NetworkManager connection | Until the user disconnects or unblocks, or the computer restarts |
| Permission to manage connections | `GetPermissions` | No |
| VPN plugin detection | `*.name` files in `/usr/lib/NetworkManager/VPN` and `/etc/NetworkManager/VPN` | No |
| WireGuard connections | NetworkManager and the kernel | A temporary connection, removed on disconnect |
| System proxy setting | `gsettings`, GNOME and related desktops | Only if the profile asks for it. The previous values are restored |
| WireGuard detection | Kernel module lists | No |
| Tunnel device detection | `/dev/net/tun` | No |
| Light or dark preference, with live changes | XDG desktop portal | No |
| Credentials | Secret Service: GNOME Keyring, KWallet or KeePassXC | Only UniVPN's own entries |
| Start at login | `~/.config/autostart/univpn.desktop` | Only that file |
| Tray icon and its menu | StatusNotifierItem and `com.canonical.dbusmenu` on the session bus | No |
| Notifications | `org.freedesktop.Notifications` | No |
| One running copy | A lock file, and the bus name `app.univpn.UniVPN` | No |

Only GNOME Keyring has been tested. The others implement the same standard.

The entry point `univpn.UniVPN` (in `Launcher.kt`) is named so that Java's window class matches the installed menu entry. Renaming it breaks the dock icon.

GNOME draws the title bar of X11 programs with round corners and leaves the lower corners square. `WindowCorners.kt` rounds them to match: the window gets a surface that can be transparent, and keeps GNOME's title bar. Maximized and snapped windows are square, and other desktops are not changed. The radius and the shadow were measured with GNOME 50; check them after a new GNOME version.

### How monitoring works

```mermaid
sequenceDiagram
    participant UI as Dashboard, Diagnostics
    participant M as NetworkManagerMonitor
    participant N as NetworkManager
    M->>N: GetManagedObjects, GetSettings
    N-->>M: complete state
    M-->>UI: NetworkSnapshot
    N->>M: signal (something changed)
    M->>M: wait 250 ms for the burst to end
    M->>N: read again
    M-->>UI: new snapshot, only if different
```

- Signals only trigger a new reading. Their contents are never trusted, so a missed or forged signal does no harm.
- Wi-Fi signal strength and traffic counters are ignored, because they change constantly.
- The state is also read every 60 seconds, which covers signals lost during sleep. If NetworkManager stops, monitoring resumes when it returns.
- UniVPN does not call `GetSecrets` on connections, and reads only the name, type and id of saved connections.
- `nmcli` is not used.

A tunnel is reported as belonging to another program when NetworkManager marks it external and its address matches no active system VPN. Virtual machine (`tap`) devices are not counted.

### How connections are made

UniVPN asks NetworkManager to add and start a connection with `AddAndActivateConnection2`, using two options:

- `persist: volatile` keeps it out of the disk, and NetworkManager deletes it when it ends.
- `bind-activation: dbus-client` ties it to UniVPN. If UniVPN crashes, NetworkManager disconnects and restores routes and DNS by itself.

UniVPN therefore never edits routes or DNS directly. It registers a secret agent that answers only NetworkManager, and only for its own running connection.

The connection is watched every second. NetworkManager can keep calling an OpenVPN tunnel active after OpenVPN has replaced its interface, which happens when the server hands out a different address. UniVPN notices the missing interface and starts a new session.

### Limits

- **Split tunneling by app:** NetworkManager can't do it. It needs a small helper with administrator rights, which a `.deb` or `.rpm` can install but an AppImage cannot.
- **Tested versions:** NetworkManager 1.54 on Ubuntu 26.04. IKEv2, IPsec, L2TP, SSTP, AnyConnect and Fortinet were tested in the [lab](BUILD_AND_RUN.md#vpn-lab), not on a desktop session.
- **Tray icon on GNOME:** GNOME shows tray icons only with an extension, such as the AppIndicator extension that Ubuntu includes. Without it UniVPN still runs in the background, and starting it again opens its window.

## Running in the background

- Closing the window quits UniVPN, unless a VPN is connected or **Keep running when I close the window** is on. With a VPN connected it asks first, and remembers "Keep running".
- **Quit** (Settings, the tray menu or Ctrl+Q) always disconnects, cleans up, and then ends the program. It waits at most 15 seconds.
- Starting UniVPN a second time opens the window of the running copy.
- At sign-in UniVPN starts with `--background`. Its window stays hidden only if running in the background is turned on.
- Java's own tray support is not used, because it is unreliable on current Linux desktops.
- Notifications appear when a VPN connects, drops, fails, stops answering or needs an answer. They are not shown while UniVPN's window is in front.

The tray and notifications were tested on Xfce and against a private message bus, not on GNOME or KDE.

## Updates

`UpdateService` finds and checks a new version, and an `UpdateInstaller` for each system puts it in place. The last step runs after the VPN has been disconnected. The new UniVPN is started with `--after <process>` and waits until the old one has ended.

| System | How |
|---|---|
| `.deb`, `.rpm` | `pkexec` with `apt-get`, `dnf` or `zypper`, while UniVPN still runs |
| AppImage | The file is exchanged in one step, when the VPN is off |
| Windows | `UniVPN-<version>-setup.exe /UPDATE /PID=<process>` waits for the end of UniVPN and runs the `.msi`. If that fails, it opens the old version |
| macOS | The `.zip` is unpacked next to `UniVPN.app`, and the two folders are exchanged. Not tried on a Mac yet |

systemd runs UniVPN as a service after the package was installed, and ends everything that belongs to a service together with it. Then UniVPN starts the new one in a scope of its own (`systemd-run --user --scope`).

## Windows

In progress. `HostSystem.kt` chooses the parts for each system, and nothing else in the app asks which one it is.

| Part | How |
|---|---|
| Calls to Windows | Java's Foreign Function API, without extra libraries. DLLs are loaded from the system folder by their full path |
| Passwords and keys | Windows Credential Manager. An entry holds 2,560 bytes, so longer keys are split. A key that was only half written is never used |
| Data | `%LOCALAPPDATA%\UniVPN`, inside the user's profile |
| Network status | IP Helper and the network hint of Windows, read every 3 seconds |
| Light or dark | Registry, `AppsUseLightTheme` |
| Start at sign-in | The `Run` key of the user. If the user turns UniVPN off in Task Manager, that counts |
| Tray and notifications | Java's own support, which is reliable on Windows |
| Second start | Leaves a file in `requests` in the data folder. The running copy sees it and shows its window |
| Trusted certificates | The stores of Windows |
| Engines | See [the engines](VPN_ENGINE_INTEGRATION.md#windows) |
| Helper programs | They are put into a job, so Windows ends them when UniVPN ends, also after a crash |
| Administrator rights | Asked for once to set up WireGuard, and once for AnyConnect, Fortinet and the kill switch together: UniVPN starts itself with these rights, adds services and ends. See [below](#remembered-permission-on-windows) |
| Proxy setting | `InternetSetOption` of WinINet, which Windows' own settings page uses too. The previous values are written down first. A second copy of UniVPN waits until the first one ends, also in a crash, and puts them back. After a power failure, a `RunOnce` entry does it at the next sign-in. A change that the user made meanwhile stays |

### Remembered permission on Windows

`HelperService` adds two services for the account that asked, one for company VPNs and one for the kill switch. Their rights let this account start and stop them, but not change them. Each runs `univpn-service.exe`, a small program in C (`packaging/windows/service`), because Windows expects answers from a service that a normal program doesn't give. It starts `UniVPN.exe` from its own installation with one fixed option, the port where the user's UniVPN waits, and that UniVPN's process number. Then both ends check each other:

- The user's UniVPN talks only to a process that this service has started.
- The helper talks only to the process with that number, and only if its program file is the installed `UniVPN.exe`.

The services never start by themselves, and end with the connection or with UniVPN. The uninstaller removes them, and an update keeps them. Without the program, for example in an installer made with Gradle on Windows, or if Windows refuses the services, UniVPN asks each time.

### Kill switch on Windows

`TrafficBlock` sets filters in the Windows Filtering Platform, which the firewall of Windows uses too. They apply to every program and to connections that are already open. The first rule that fits decides:

| Rule | Traffic |
|---|---|
| Allowed | This computer itself |
| Allowed | The addresses of the VPN's servers |
| Allowed | The VPN's adapter, once the VPN is up |
| **Blocked** | Name lookups (port 53) everywhere else, also to the router |
| Allowed | "Keep outside the VPN", getting an address (DHCP), and the local network |
| **Blocked** | Everything else, in both directions, IPv4 and IPv6, also from virtual machines behind this computer |

- **Rights:** a second copy of UniVPN sets the filters. Windows asks [once](#remembered-permission-on-windows). This copy takes only three orders: block, let this adapter through, open. It lets no real network card through.
- **Check:** UniVPN connects only after every filter is accepted and a test packet from UniVPN itself is refused. The packet goes to an address that is reserved for documentation. Every two seconds the second copy checks that the filters still exist.
- **After a crash:** the filters stay, because they belong to no program. A key in the registry that Windows keeps only in memory says that they are there, so the next UniVPN finds them.
- **Local network:** the second copy follows changes, for example to another Wi-Fi network.
- **IKEv2:** the server's certificate must match the name that Windows is given, so UniVPN can't replace the name with an address. If Windows forgets the address while the internet is blocked, reconnecting fails, and you have to select **Connect** again.

If the internet stays blocked, open UniVPN and select **Unblock internet**. If that doesn't work, choose **Restart** in the Start menu. **Shut down** may not be enough, because Windows' fast startup can keep the filters.

Not there yet: IPsec with a group. Add VPN marks the types that can't connect.

The kill switch, the proxy setting, AnyConnect and Fortinet are written, but **nothing of them has run on Windows yet**.

The installer puts UniVPN in Program Files, so only administrators can change it. `packaging/windows/test.ps1` tries the installer, and `.github/workflows/windows.yml` runs everything on a real Windows, when somebody starts it by hand on GitHub.

## macOS

A first version, tested only on GitHub's Macs, with Apple's processor and macOS 15. The names and values below come from Apple's published headers and source code.

| Part | How |
|---|---|
| Calls to macOS | Java's Foreign Function API, without extra libraries. Apple's libraries are loaded by their full path |
| Passwords and keys | The keychain "login", as one item each with the service `UniVPN`. Apple's newer keychain is only for programs signed with a paid account |
| Data | `~/Library/Application Support/UniVPN` |
| Network status | The dynamic store of SystemConfiguration, read every 3 seconds. macOS doesn't tell other programs whether the internet can really be reached, so UniVPN shows "Not known" |
| VPNs in the system settings | Shown with their state. UniVPN doesn't change them |
| Light or dark | The setting `AppleInterfaceStyle` |
| Start at sign-in | `~/Library/LaunchAgents/app.univpn.UniVPN.plist`. Only when UniVPN is in a folder where it stays |
| Menu bar, Dock, notifications | Java's own support. Quit in the menu and signing out both stop the VPN first. macOS waits for that |
| Background | UniVPN tells macOS that it is working, because macOS slows down programs without a visible window |
| Second start | macOS shows the running copy by itself. If the program file is started directly, it works as on Windows |
| Trusted certificates | The Keychain, only those that are trusted for websites |
| Shadowsocks | `sslocal` from Homebrew or MacPorts. A small shell process ends it when UniVPN ends, also after a crash |
| Proxy setting | Not changed yet, because macOS allows that only to administrators. The local proxy works, and UniVPN says how to enter it |
| WireGuard | The official `wireguard-go`, which comes with UniVPN. The helper sets it up through its control socket |
| OpenVPN | The official program from Homebrew or MacPorts. It gets its settings and keys through its input, never in a file |
| Administrator rights | Only for WireGuard and OpenVPN, see below |

### The helper

Only an administrator may create a VPN on macOS. When a VPN needs it for the first time, UniVPN starts a second copy of itself with `AuthorizationExecuteWithPrivileges`, and macOS asks for the password. UniVPN never sees that password. Apple calls this function outdated, but its replacement only works for programs signed with a paid account.

- **It stays ready until UniVPN ends**, so macOS asks once each time you use UniVPN. It ends its VPN when UniVPN ends or crashes.
- **Only UniVPN can talk to it.** macOS makes the line between the two, and no other program can open it.
- **It knows six orders:** start WireGuard, start OpenVPN, pass a line to OpenVPN, set the VPN's name servers, read the counters, stop. It checks everything in them again. No order can name a program or a file, and OpenVPN options that could run programs or read files are refused.

What a VPN changes, and how it goes away:

| Change | Taken back |
|---|---|
| Addresses and routes | They belong to the VPN's own interface (`utun`) and disappear with it, also after a crash. UniVPN never changes the route of your own network: it sends everything into the tunnel except the server's address |
| OpenVPN's route to its server | The only route outside the tunnel. OpenVPN removes it, or the helper if OpenVPN had to be killed |
| Name servers | An own entry in the dynamic store, next to those of your networks. macOS removes it when the helper ends, also after a crash |
| A VPN whose helper was killed | It keeps running. The next helper ends it before it does anything else |

IPv6 that a VPN doesn't carry is sent into the tunnel as well, where it ends.

`packaging/macos/build.sh` puts `UniVPN.app` together on Linux, from Java's own parts for macOS, and signs it without a name. The signature allows only what Java needs. It leaves out what would let other programs put code into UniVPN and read its passwords. `packaging/macos/dmg.sh` makes disk images, which only works on a Mac. `.github/workflows/macos.yml` builds and tests all of it on GitHub's Macs, when somebody starts it by hand. `packaging/macos/vpn-lab.sh` connects real WireGuard and OpenVPN servers there.

## System proxy

Before a change, the previous values are written to `system-proxy` in the data folder. A small shell process then waits until UniVPN closes its input. That also happens when UniVPN crashes. It restores the values, but only if the setting still points to UniVPN, so changes made by the user stay. After a power failure the next start restores them from the file.

While UniVPN reconnects, the setting is restored for a moment, so programs connect directly.
