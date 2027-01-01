# Security

## What is protected, and how

| Risk | Protection | Tested by |
|---|---|---|
| Secrets on disk | Stored only in the system keyring. No fallback: without a keyring, secrets cannot be saved | `AppFlowTest` searches every byte written |
| Secrets in logs | Not logged, and masked as a second barrier | `SafetyTest` |
| Secrets seen on D-Bus | Encrypted Secret Service session (Diffie-Hellman, AES) | `SessionCipherTest`, `keyringTest` |
| Imported files running commands | Allow-list of directives; the rest is blocked or dropped | `ConfigImportTest` |
| Exported profiles in the wrong hands | Passwords and keys are only in the file if the user chooses a password for it. The whole file is then encrypted with AES-256-GCM, and the key is made from the password with 600,000 rounds of PBKDF2. Only the user may read the file, where the disk supports that | `ProfileTransferTest` |
| A manipulated file with exported profiles | It goes through the same checks as the forms and the `.ovpn` import. Unknown parts are left out, and existing profiles are never changed | `ProfileTransferTest` |
| Imported files reading other files | Same folder only, no symbolic links, 1 MiB limit | `ConfigImportTest` |
| Unverified servers | OpenVPN files without a CA are not connected. A server check that the plugin cannot perform blocks the connection | `OpenVpnPlannerTest`, `LiveOpenVpnTest` |
| Account lockout | A refused password is never sent again without asking | `OpenVpnEngineTest`, `LiveOpenVpnTest` |
| An impostor SSH server | The fingerprint must be accepted once. A changed or withdrawn key is refused | `TunnelEngineTest`, `LiveProxyTest` |
| An impostor HTTPS proxy | The certificate and name are always checked | `LiveProxyTest` |
| Websites abusing the local proxy | It accepts only proxy requests, and listens only on `127.0.0.1` | `LocalProxyTest` |
| The system proxy setting left behind | Restored by a separate process | `GnomeProxyTest`, `WindowsProxyTest` |
| A VPN server sending commands instead of addresses (AnyConnect and Fortinet on Windows) | OpenConnect's usual script puts the server's texts into command lines with administrator rights. UniVPN doesn't use it. It accepts only addresses and names, and hands them to functions of Windows | `OpenConnectForWindowsTest` |
| Other programs asking for secrets | The secret agent answers only NetworkManager, for one connection | `OpenVpnEngineTest` |
| Tunnel left behind after a crash | The connection is bound to UniVPN's process | `LiveOpenVpnTest`, `LiveWireGuardTest` |
| A WireGuard tunnel shown as connected without a server | Connected only after the kernel accepted the server's handshake | `WireGuardEngineTest`, `LiveWireGuardTest` |
| Traffic leaving outside the VPN when it drops | Optional kill switch, checked before connecting. On Windows it is new and has not been tested there | On Linux, `LabTest` records all traffic on a router. For Windows there are only `TrafficBlockTest` and `KillSwitchForWindowsTest`, which use stand-ins |
| An impostor company, IKEv2 or SSTP server | The certificate and name are checked before the password is sent. The user is never asked to accept a bad one, except for a FortiGate (next line) | `LabTest`, `LabSstpTest` |
| An impostor FortiGate | Many have only their factory certificate, which nobody vouches for. The user then compares its fingerprint once, as with SSH. From then on the server must have that key, and a change is refused. The password is sent only after that. With a CA certificate in the profile there is no question | `ServerIdentityTest`, `LabTest` |
| A false update | Installed only if UniVPN's publisher signed it, see [Updates](#updates) | `UpdateServiceTest` |
| Other users of the computer | Data folder `0700`, database `0600` | `SafetyTest`, `DatabaseTest` |
| SQL injection | Prepared statements with bound values throughout | Code review |

UniVPN runs without administrator rights. On its own it contacts servers for only two reasons: to look for updates, as described below, and to see whether websites open. After a VPN has connected, it checks once whether websites open. For that it opens a connection to `www.msftconnecttest.com`, `captive.apple.com` and `connectivity-check.ubuntu.com`, which operating systems use for the same question. It sends nothing and closes the connection at once. Only while none of them answers, it tries again every 15 seconds (`PublicWebsites`).

It reads the network state but never the secrets of other connections. The report copied from Diagnostics contains no names or addresses.

## Updates

Once a day UniVPN reads the small file `UPDATE` from its public repository on GitHub, and the package only when the user chooses **Update now**. GitHub sees the network address, as every website does. The request names UniVPN but not its version, and nothing about the user. The daily check can be turned off in Settings.

- `UPDATE` has the version, what is new, and the size and SHA-256 checksum of each package. It is signed with an Ed25519 key. UniVPN contains the public half and reads nothing before the signature is checked. Someone who can change the files on GitHub, but doesn't have the key, can therefore not offer an update.
- A downloaded file with another size or checksum is deleted. An older version is never offered, even with a valid signature.
- The private key isn't in the repository. Whoever has it can offer updates to every user, so it must stay secret. If it is lost, installed versions can't be updated from inside any more.
- UniVPN has no administrator rights for this. The system's package manager or installer does the work, after the system has asked the user.

Limits: someone who can change the files can also hold back a new version, so that UniVPN says it is up to date. And a harmful program that already runs as the same user could exchange the package between the check and the installation, as it could change the user's other files.

## Known limits

- **Programs running as the same user** can usually ask an unlocked keyring for its contents. This is how desktop keyrings work on Linux.
- **The local proxy has no password.** Like with `ssh -D`, other users of the same computer can use it while it is connected.
- **SOCKS5 and HTTP proxies are not encrypted.** The password and the names of websites can be read on the way to the proxy. The form says so.
- **Shadowsocks password as a file:** the client reads it from the private runtime folder. It is deleted once the connection works or fails.
- **OpenVPN keys as files:** OpenVPN reads keys only from files. UniVPN writes them to the user's runtime folder (`$XDG_RUNTIME_DIR`, held in memory, mode `0600`) and deletes them when the tunnel is up or the attempt ends. Under memory pressure the system could move them to swap.
- **OpenVPN on Windows:** the keys go straight into OpenVPN's input and never into a file. The other settings are in a file in your private folder while the VPN is connected. Its control line listens only on this computer and has a password for one session. UniVPN checks that OpenVPN itself is listening there before it says anything.
- **WireGuard on Windows:** WireGuard reads its settings from a file. UniVPN encrypts it with Windows' own encryption, in your private folder, and deletes it when the tunnel runs. After you allow it once, your account can start and stop this one tunnel without being asked, but not change its service. Programs that run as you could then start a tunnel too. If an administrator has turned on WireGuard's `DangerousScriptExecution`, they could also run commands with full rights, so leave that off.
- **Included programs on Windows:** WireGuard, Shadowsocks and OpenConnect get security updates only with a new version of UniVPN, so install updates soon.
- **AnyConnect and Fortinet on Windows:** a second copy of UniVPN runs with administrator rights while the VPN is connected. It gets the session of the VPN, never the password, and only from the UniVPN that started it. It uses only files from the folder of the installation.
- **The remembered permission on Windows:** the first time, UniVPN adds two services for your account, one for AnyConnect and Fortinet and one for the kill switch. From then on, your account can start them without being asked, and no other account without administrator rights can. They run with the rights of Windows itself, take orders only from the installed UniVPN, and check each of them. But a harmful program that already runs as you could take over UniVPN's own window and so connect such a VPN or block the internet without a question. Uninstalling UniVPN removes the services. If Windows can't add them, it asks each time.
- **Name lookups with AnyConnect and Fortinet on Windows:** Windows prefers the VPN's DNS servers, but can also ask those of your own network. Only the kill switch blocks that.
- **Shadowsocks on Windows and macOS:** the password is in the environment of the client program, which only you and administrators can read.
- **Opening after the installation:** installers have administrator rights, but UniVPN doesn't get them when it opens. On Linux it is started by the user's own session, and on Windows by Explorer.
- **The Keychain on macOS:** macOS asks before another program can read what UniVPN saved. UniVPN has no signature from Apple yet, so macOS takes each new version for another program and asks once for every password.
- **WireGuard and OpenVPN on macOS:** a second copy of UniVPN runs with administrator rights from the first VPN until UniVPN ends. Only UniVPN can talk to it, and it checks every order again. But programs that run as you may be able to change UniVPN in your Applications folder, and Homebrew's OpenVPN, because these folders usually belong to you. A harmful program could so wait until you give your password. Windows protects its folder for programs better. Enter the password only when you are connecting yourself.
- **Name lookups on macOS:** UniVPN gives macOS the VPN's name servers for all names. Whether macOS then never asks those of your own network has not been tested yet.
- **A VPN without internet:** if a server offers only its own networks and nothing else gets an answer, UniVPN stops sending the internet into the tunnel and tells the user. An attacker in the network who lets the sign-in through and blocks everything after it could cause this for a VPN that does offer the internet, if its server also names networks. It doesn't happen if websites have opened through this VPN since UniVPN was started, and never with the kill switch on.
- **The kill switch is off by default.** Without it, traffic uses the normal connection while a dropped tunnel comes back.
- **What the kill switch allows:** the VPN server, networks the user excluded, and the local network, so printers keep working. On a public Wi-Fi other devices there stay reachable. The server's name is looked up outside the VPN before connecting.
- **What can get around the kill switch:** programs with administrator rights, and another VPN with stronger routing rules. UniVPN refuses to connect if it finds a way out, but doesn't keep checking afterwards. After a restart of the computer the block is gone.
- **The kill switch on Windows:** a copy of UniVPN with administrator rights stays ready until UniVPN ends. It can only block the internet and open it again. Virtual machines that share the network card directly (a "bridged" or "external" network) are not covered, because their traffic doesn't pass Windows' own filters. Neither are encrypted name lookups to a server on your local network. After **Shut down** with fast startup the block can still be there, unlike after **Restart**.
- **No kill switch** for SSTP, SSH tunnels and proxies, and none at all on macOS yet.
- **SSTP server check:** UniVPN checks the certificate and name just before the SSTP program connects, because that program doesn't check the name. An attacker in the network who also has a certificate from an authority you trust could let the check pass and take over the second connection. MS-CHAPv2 then still hides the password itself, but it can be guessed from the recording. Prefer another VPN type if you can.
- **L2TP and SSTP** use MS-CHAPv2, which is weak without the encryption around it.
- **IPsec with a group** (IKEv1, aggressive mode) lets an attacker in the network try out the shared key. Use a long one, or IKEv2.
- **IPv6:** if a VPN carries only IPv4, UniVPN blocks IPv6 while it is connected. A profile can allow it; the dashboard then warns.
- **Memory:** UniVPN wipes its own copies of secrets where it can, but the Java runtime may keep others until they are collected.
- **Notifications and the tray menu** show profile names, and your desktop may show them on the lock screen. They never contain addresses or passwords. Notifications can be turned off in Settings.
- **Private key fields that span several lines** (SSH) are visible while you paste them.
- **The Secret Service transport** uses the 1024-bit group its specification requires. It protects against passive recording of the local bus, not a strong active attacker.
- **Exported profiles** are as safe as the password of the file. Someone who has the file can try out passwords for as long as they like, so choose a long one and delete the file after the move. A file without a password shows servers and usernames, and nobody notices if it was changed on the way.
- **Legacy PPTP** is hidden unless enabled in Settings, and always marked insecure.

## Review of version 0.9.0

On 29 December 2026 the author of the code went through every place that starts a program, writes a file, opens a connection, checks a certificate, handles a secret or reads foreign data. **This was not an independent audit.** What it changed:

| Found | Now |
|---|---|
| A crash of Java could write its memory, with passwords, to the disk | Turned off in the packages |
| A manipulated backup could contain a line break in a setting, which a system program might read as a setting of its own | Such a profile is refused before connecting |
| The database library unpacked itself into the shared `/tmp` | It uses UniVPN's private folder |
| Libraries were downloaded without comparing them to anything | Their checksums are pinned, and the build stops at a difference |
| The system's certificates were only found on Debian and Ubuntu | Also on Fedora, Red Hat and openSUSE |

`scripts/libraries.py check` found no known vulnerabilities in the 116 shipped libraries on that day. The Java runtime is not covered by it.

## Not done yet

- An independent security audit.
- Packages with a signature that Windows, macOS and Linux check themselves.
- Regular vulnerability scans. The script exists, but someone has to run it.

## Rules for contributors

Never log a secret, put one in a command line, or write one to a file. Never disable certificate checks: a server nobody vouches for is only used with a key that the user has confirmed. Never describe a protection as active unless the system confirmed it.
