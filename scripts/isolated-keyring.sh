#!/usr/bin/env bash
# Runs a command with a private D-Bus session, a private home and an unlocked, empty gnome-keyring.
set -euo pipefail
if [[ "${UNIVPN_ISOLATED_KEYRING:-}" != "1" ]]; then
    work="$(mktemp -d)"
    trap 'rm -rf "$work"' EXIT
    mkdir -p "$work/data/keyrings" "$work/run" "$work/config"
    chmod 700 "$work/run"
    env -u DBUS_SESSION_BUS_ADDRESS -u GNOME_KEYRING_CONTROL -u SSH_AUTH_SOCK \
        HOME="$work" XDG_DATA_HOME="$work/data" XDG_CONFIG_HOME="$work/config" XDG_RUNTIME_DIR="$work/run" \
        UNIVPN_ISOLATED_KEYRING=1 dbus-run-session -- "$0" "$@"
    exit
fi
printf 'test-only' | gnome-keyring-daemon --unlock --components=secrets --foreground >/dev/null 2>&1 &
daemon=$!
trap 'kill "$daemon" 2>/dev/null || true' EXIT
for _ in $(seq 50); do
    busctl --user get-property org.freedesktop.secrets /org/freedesktop/secrets/aliases/default \
        org.freedesktop.Secret.Collection Locked >/dev/null 2>&1 && break
    sleep 0.1
done
"$@"
