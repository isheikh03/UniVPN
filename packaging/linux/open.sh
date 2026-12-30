# Runs at the end of installing or updating the package, with administrator rights. It opens UniVPN for the person at the screen,
# through their own session, so UniVPN itself never gets these rights. Without such a person, as on a server, nothing happens.
# It must not fail or wait: the package is already installed.
open_univpn() {
  session=$(loginctl show-seat seat0 -p ActiveSession --value) && [ -n "$session" ] || return 0
  about() { loginctl show-session "$session" -p "$1" --value; }
  [ "$(about Class)" = user ] || return 0 # Not the screen for signing in.
  case $(about Type) in x11 | wayland) ;; *) return 0 ;; esac
  user=$(about User)
  # Somebody else may be installing it, for example over the network.
  by=${SUDO_UID:-${PKEXEC_UID:-$user}}
  [ "$user" != 0 ] && { [ "$by" = "$user" ] || [ "$by" = 0 ]; } || return 0
  in_session() { timeout 10 runuser -u "$(id -un "$user")" -- env XDG_RUNTIME_DIR="/run/user/$user" "$@"; }
  in_session systemctl --user show-environment | grep -qE '^(WAYLAND_)?DISPLAY=' || return 0
  in_session systemd-run --user --quiet --collect --slice=app.slice --description=UniVPN /opt/univpn/bin/UniVPN
}
open_univpn > /dev/null 2>&1 < /dev/null || true
