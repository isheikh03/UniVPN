# Build and run

## Requirements

- Linux on x86-64.
- Java 17 or newer to start Gradle. JDK 25 is downloaded on first use.
- For the packages: Docker without `sudo`.

## Commands

| Command | Result |
|---|---|
| `./gradlew :app:run` | Runs from source |
| `./gradlew check` | Runs all automated tests, without a display |
| `./gradlew :infrastructure:security:keyringTest` | Tests the vault with a temporary keyring. Needs `gnome-keyring-daemon`, `dbus-run-session` and `busctl` |
| `UNIVPN_LIVE_TESTS=1 ./gradlew :app:test --tests '*Live*'` | Connects this computer to a temporary VPN server in Docker. See below |
| `scripts/vpn-lab/lab.sh up`, then `test`, `test-sstp` and `down` | Tests all VPN types in a closed network. See below |
| `packaging/linux/build.sh` | Builds the `.deb`, `.rpm` and AppImage into `build/packages`. Needs Docker |
| `packaging/windows/build.sh` | Builds the Windows installer on Linux, as `.msi` and as `.exe`, into the same folder. Run it after the Linux one, so that `SHA256SUMS` lists all of them. Needs Docker, and downloads the Java for Windows the first time. It includes WireGuard, Shadowsocks and OpenConnect, and also makes a `.zip` with the source of OpenConnect. [Publish that together with the installer](VPN_ENGINE_INTEGRATION.md#openconnect-for-windows), or leave both out with `UNIVPN_OPENCONNECT=0` |
| `packaging/macos/build.sh [arm64 or x64]` | Builds `UniVPN.app` for Macs on Linux, into `build/macos`. Needs Docker, and downloads the Java for macOS and the source of WireGuard the first time. On a Mac, `packaging/macos/dmg.sh` then makes disk images |
| `packaging/linux/test.sh [folder]` | Installs, starts, upgrades and removes them on eight distributions, in containers. The folder holds older packages to upgrade from |
| `scripts/libraries.py check` | Looks up known vulnerabilities of all shipped libraries at osv.dev. Sends only their names and versions |
| `scripts/libraries.py notices` | Updates `packaging/THIRD-PARTY.txt`, the licenses of these libraries |
| `./gradlew :app:renderIcon` | Redraws the icon files |

`UNIVPN_PACKAGES=<full path of a folder>` makes the Linux and Windows builds write there, and `packaging/linux/test.sh` read from there. Use it for trial builds: without it they replace the published packages of the same version in `build/packages`.

### How the packages stay small

All three builds run `packaging/slim.py` on UniVPN's libraries. It only changes the packages, not `./gradlew :app:run` or the tests:

- **Compose, coroutines and BouncyCastle** lose the classes that UniVPN never reaches. ProGuard finds them by the rules in `packaging/slim.pro`. It renames and rewrites nothing. BouncyCastle keeps every algorithm that it offers.
- **SQLite** comes with a library for 20 systems. Only the one for the package's own system stays.
- **The `.jar` files** are stored without compression, because the package compresses all of them together, which works much better.

A class that is only found by its name while UniVPN runs is invisible to ProGuard. If a package fails with `ClassNotFoundException` or `NoSuchMethodError` but `./gradlew :app:run` works, add that class to `packaging/slim.pro`. The tests don't notice this, so after changing a library start the package and open every page.

### Live tests

They need Docker without `sudo`, NetworkManager with the OpenVPN plugin, and a `docker0` bridge. Each test creates a real, temporary connection. Only the test networks `10.213.77.0/24`, `10.213.78.0/24` and `fd77:78::/64` are routed, saved connections are not touched, and the containers are removed at the end. The servers are in `scripts/openvpn-test-server`, `scripts/wireguard-test-server` and `scripts/proxy-test-server`.

### VPN lab

`scripts/vpn-lab` builds a small closed network from Docker containers: a client with its own NetworkManager, a router, the VPN servers and a website. Your computer's connections are not used or changed. It needs Docker without `sudo`; the containers get network administration rights inside their own network only.

- `lab.sh test` runs everything, which takes about 11 minutes. `lab.sh test "kill switch"` runs the tests with that text in their name.
- The router records what leaves the client, so the tests can prove that nothing goes around the VPN.
- `lab.sh test-sstp` uses a small virtual machine, because SSTP needs a kernel module that containers can't load. It needs `/dev/kvm`.
- Fortinet has no free server. `server/fortinet.py` plays one.
- L2TP and IPsec make your computer's kernel load its standard modules for them. They stay until a restart and do nothing by themselves.
- Keep the lab closed: its accounts and keys are public.

### Separate data

To keep test data apart from your own profiles:

```bash
XDG_DATA_HOME=/tmp/univpn-dev ./gradlew :app:run
```

This does not separate the keyring. Passwords you save still go to your own keyring, under "UniVPN".

## Making a release

1. Raise `univpn.version` in `gradle.properties`.
2. Run `./gradlew clean check`, the live tests and the VPN lab.
3. Run `scripts/libraries.py check` and `scripts/libraries.py notices`.
4. Run `UNIVPN_SIGNING_KEY=<your GPG key> packaging/linux/build.sh`. It writes `SHA256SUMS` and signs it as `SHA256SUMS.asc`. The Windows build changes `SHA256SUMS`, so sign it again after that: `gpg --armor --detach-sign build/packages/SHA256SUMS`.
5. Run `packaging/linux/test.sh` with a folder of the last release's packages.
6. Publish the packages with both files, and your public key in a second place. The download links in the README point to the branch `downloads`, which holds only the packages. GitHub refuses files over 100 MB there; a GitHub release has more room and keeps the repository small.
7. Put the packages of all systems into one folder and run `packaging/sign-update.py <folder> "<what is new, in a sentence or two>"`. It writes `UPDATE`, which goes into the branch `downloads` with the packages. As soon as it is pushed, installed versions offer the update. The private key is in `~/.config/univpn-release/update.key` or `$UNIVPN_UPDATE_KEY`. Never put it into the repository, and keep a second copy in a safe place: without it, installed versions ignore every update. Run the script again after any change to a package.
8. After the branch `downloads` is pushed, put what `packaging/version-links.py` prints at the top of [VERSIONS.md](VERSIONS.md), with what is new and a link to the source code. Its links contain the commit, so never rewrite that branch.

The same source gives identical packages, if built on the same day or with the same `SOURCE_DATE_EPOCH`.

## Changing libraries

`gradle/verification-metadata.xml` pins the checksum of every library and build tool. The build stops when a download differs. After changing a version, run the following and review the difference:

```bash
./gradlew --write-verification-metadata sha256 check :infrastructure:security:keyringTest :app:createDistributable :app:listLibraries
```

Then build once with an empty cache, because Gradle leaves out some files that it already has:

```bash
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --no-daemon check
```

If that names a missing file, run the first command with `GRADLE_USER_HOME` set to another empty folder and `--dry-run` added. It writes `gradle/verification-metadata.dryrun.xml`. Compare the new checksums with Maven Central before you use them.

## Versions

All versions are in `gradle/libs.versions.toml`, and the app version is in `gradle.properties`. Gradle stays at 9.8.1 because that is the newest version Kotlin 2.5.0 officially supports. Compiler warnings fail the build.
