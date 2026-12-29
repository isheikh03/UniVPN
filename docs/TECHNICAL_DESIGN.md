# Technical design

## Saving a profile

Secrets are written first. If the database write then fails, the new secrets are removed again.

```mermaid
sequenceDiagram
    participant W as Add VPN wizard
    participant S as ProfileService
    participant V as System keyring
    participant D as SQLite
    W->>S: create(draft with secrets)
    S->>S: validate
    S->>V: store each secret
    alt keyring locked or refused
        V-->>S: error
        S-->>W: explain, nothing saved
    else stored
        S->>D: save profile and secret names
        alt write fails
            S->>V: remove the new secrets
            S-->>W: explain, nothing saved
        else saved
            S-->>W: profile
        end
    end
```

Deleting works the other way around: credentials go first, so a failure cannot leave secrets that no profile refers to.

## Importing files

`ConfigImportService` reads at most 1 MiB, requires valid UTF-8 and picks an importer.

| Kind of `.ovpn` line | What happens |
|---|---|
| Known and harmless | Kept |
| Runs programs, loads code or opens a control channel (`up`, `plugin`, `management`, ...) | Blocked. The user must agree to import without it |
| Managed by UniVPN (`log`, `user`, `daemon`, ...) | Dropped with a notice |
| Unknown | Dropped with a notice |
| Keys (`key`, `tls-crypt`, `pkcs12`, ...) | Moved to the keyring |

Files without a way to verify the server are rejected. Certificates kept in separate files are read only from the same folder, and never through symbolic links. WireGuard files become structured fields, so their text is not kept.

## Connection lifecycle

`ConnectionCoordinator` owns the state and runs at most one session. An engine reports events; only its `Connected` event can produce the connected state.

```mermaid
stateDiagram-v2
    [*] --> Disconnected
    Disconnected --> Validating: connect
    Validating --> Authenticating
    Authenticating --> Connecting
    Connecting --> Connected: engine confirms the tunnel
    Connected --> Reconnecting: connection lost
    Reconnecting --> Connected
    Connected --> Disconnecting: disconnect
    Disconnecting --> Disconnected
    Validating --> Failed
    Authenticating --> Failed
    Connecting --> Failed
    Reconnecting --> Failed
    Failed --> Validating: try again
    Failed --> Disconnected
```

| Situation | Behavior |
|---|---|
| Credentials missing | The attempt waits in `NeedsInput` and continues with the answer |
| Credentials refused | Asks again, three attempts in total. Never resends without asking |
| No result after 60 seconds | Stops and explains. Time spent typing does not count |
| Tunnel lost after it worked | Tries again after 2, 5, 10, 20 and then 30 seconds, ten times. Waits up to 30 minutes for the network |
| First attempt fails | No automatic retry |
| Turned off in system settings | Treated as disconnected |
| Disconnect or cancel | The state stays "Disconnecting" until the engine has cleaned up |
| UniVPN closed or crashed | The tunnel ends. The open history record is marked as interrupted at the next start |

`ConnectionState.InProgress` rejects the `CONNECTED` phase, so progress can never be displayed as a connection.

## Errors

Expected failures are `Outcome.Failed` values whose message can be shown as is. Adapters throw only `StorageException` and `VaultException`, and the application layer turns them into outcomes.

## Logging

Logs are `key=value` lines in `~/.local/share/univpn/logs`, kept for 14 days and at most 20 MB. Every line, including stack traces, passes through `Redactor`. The "Detailed" setting affects only UniVPN's own messages, because library debug output could contain message contents.

## Performance

Measured with the package of version 0.9.0 in a container without graphics acceleration: the window opens after about 1.8 seconds, the program uses about 310 MB of memory, and about 0.2 % of one processor core while idle. Other garbage collectors, compact object headers and a class archive were tried and made no real difference, so the defaults stay.
