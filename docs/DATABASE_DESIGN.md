# Database design

SQLite, created and upgraded automatically at `~/.local/share/univpn/univpn.db` (or under `$XDG_DATA_HOME`). Only the owner can read it.

```mermaid
erDiagram
    profile_group ||--o{ vpn_profile : groups
    vpn_profile ||--o{ profile_option : has
    vpn_profile ||--o{ profile_secret : "names, never values"
    vpn_profile |o--o{ connection_history : produced
    connection_history ||--o{ connection_event : contains

    profile_group { text id PK
        text name }
    vpn_profile { text id PK
        text name
        text protocol
        text server_host
        int server_port
        text username
        text group_id FK
        int is_favorite
        int is_default
        text config
        int created_at
        int updated_at
        int last_connected_at }
    profile_option { text profile_id PK
        text name PK
        text value }
    profile_secret { text profile_id PK
        text name PK }
    connection_history { text id PK
        text profile_id FK
        text profile_name
        text protocol
        text server
        int started_at
        int ended_at
        text outcome
        text detail
        int received_bytes
        int sent_bytes }
    connection_event { int id PK
        text history_id FK
        int at
        text phase
        text message }
    app_setting { text name PK
        text value }
```

## Decisions

- **Secrets:** `profile_secret` stores names such as `password`. The values are in the keyring. A constraint also rejects any `config` that contains a private key.
- **One default profile:** enforced by a partial unique index.
- **History outlives profiles:** the name and server are copied, and the reference becomes null when the profile is deleted.
- **Times** are milliseconds since 1970 in UTC.
- **Engine information** is not stored. Engines are detected when needed, so stored data could only be out of date.

## Upgrades and recovery

1. Migrations are Flyway files in `infrastructure/persistence/src/main/resources/app/univpn/persistence/migration`. Never edit a released one. Raise `Database.SUPPORTED_SCHEMA` with each new file.
2. Before an upgrade, a copy is saved to `backups/before-upgrade-*.db`.
3. Data from a newer UniVPN version is refused, not modified.
4. A damaged database is reported at startup. The user can start with empty data, and the damaged file is renamed and kept.
5. Restoring checks the backup first and keeps a copy of the current data in `backups/before-restore-*.db`.

Backups contain no passwords or keys. After restoring on another computer, UniVPN asks for them again. To move profiles together with their passwords, use **Export** in VPN Profiles: it writes its own encrypted file (`ProfileFile`), not a database.
