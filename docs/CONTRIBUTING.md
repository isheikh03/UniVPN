# Contributing

1. Read [ARCHITECTURE.md](ARCHITECTURE.md) and [SECURITY.md](SECURITY.md).
2. Keep changes within one phase of the [roadmap](ROADMAP.md).
3. Add tests for new behavior, including how it fails.
4. Run `./gradlew check`. If you touched the vault, also run `./gradlew :infrastructure:security:keyringTest`.
5. If you changed the UI, look at `app/build/screenshots` in both themes.

## Conventions

- Expected failures are return values with a message for the user. Exceptions are for adapters and bugs.
- Rethrow cancellation. Do not catch `Exception` around suspending calls.
- No feature is described as working until its real workflow is implemented and tested.
- Add a dependency only when the alternative is worse, and check its license. List it in `SystemScreens.kt`.

## Common tasks

- **New protocol field:** add it in `ProtocolForm.kt`. The wizard, editor and validation follow.
- **New setting:** `AppSettings`, `SqliteSettingsRepository`, then the Settings screen.
- **Schema change:** a new migration file, plus `Database.SUPPORTED_SCHEMA`.
