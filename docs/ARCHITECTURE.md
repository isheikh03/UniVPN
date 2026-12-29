# Architecture

UniVPN is a modular monolith with ports and adapters. The core knows nothing about the UI, SQLite, D-Bus or any VPN engine.

```mermaid
graph TD
    app[":app<br/>Compose UI, view models, wiring"]
    persistence[":infrastructure:persistence<br/>SQLite, Flyway"]
    security[":infrastructure:security<br/>Secret Service, Credential Manager and Keychain vaults"]
    linux[":platforms:linux<br/>NetworkManager, theme, autostart"]
    windows[":platforms:windows<br/>Credential Manager, network, theme, autostart"]
    macos[":platforms:macos<br/>Keychain, network, theme, autostart, tunnels"]
    nm[":engines:networkmanager<br/>all VPN types, kill switch"]
    oc[":engines:openconnect<br/>sign-in for AnyConnect and Fortinet"]
    ra[":engines:remoteaccess<br/>IKEv2, L2TP, SSTP on Windows"]
    wc[":engines:windowsclients<br/>OpenVPN, WireGuard, AnyConnect, Fortinet<br/>and the kill switch on Windows"]
    mc[":engines:macclients<br/>OpenVPN and WireGuard on macOS,<br/>and their helper with administrator rights"]
    cl[":engines:clients<br/>what OpenVPN needs on Windows and macOS alike"]
    px[":engines:proxy<br/>SSH, proxies, Shadowsocks"]
    application[":core:application<br/>use cases, ports, importers"]
    engine[":core:engine-spi"]
    platform[":core:platform-spi"]
    domain[":core:domain<br/>pure Kotlin"]

    app --> persistence & security & linux & windows & macos & nm & ra & wc & mc & px & application
    persistence --> application
    security --> application & windows & macos
    linux --> platform
    windows --> platform
    macos --> platform
    nm --> engine & linux & oc
    oc --> engine & platform
    ra --> engine & windows
    wc --> engine & windows & oc & cl
    mc --> engine & macos & cl
    cl --> engine & platform
    px --> engine & platform
    application --> domain & engine & platform
    engine --> domain
```

## Rules

1. `:core:domain` has no dependencies.
2. Core modules never import Compose, JDBC, D-Bus, Koin or AWT.
3. Screens never touch persistence, the vault, D-Bus or processes. They receive state and call a view model.
4. Only `AppGraph.kt` and `HostSystem.kt` know the concrete adapters. `HostSystem.kt` chooses the ones for the operating system.

`ArchitectureTest` fails the build when a rule is broken.

## Differences from the original specification

- **Plain Kotlin/JVM modules** instead of multiplatform source sets, because every target is a desktop JVM.
- **No empty modules.** Helper and other platform modules appear when they contain working code.
- **Shared NetworkManager engine module** for most Linux protocols, instead of one integration per protocol.

## State

View models expose one immutable `StateFlow` per screen and live as long as the window, so screens keep their state. Repositories re-run their queries after each committed write, so the UI follows the database without manual refreshes.
