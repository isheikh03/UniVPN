#!/bin/bash
# Installs the .zip of build.sh, starts UniVPN and ends it again. For a throwaway Mac only.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
out="$root/build/macos-test"; mkdir -p "$out"
app=/Applications/UniVPN.app
program="$app/Contents/MacOS/UniVPN"
log="$HOME/Library/Application Support/UniVPN/logs/univpn.log"
exec > >(tee "$out/result.txt") 2>&1

ok() { echo "ok      $1"; }
fail() {
  echo "FAILED  $1"
  screencapture -x "$out/failure.png" || true
  if [ -f "$log" ]; then cat "$log"; fi
  # What macOS itself says when it stops a program.
  cp "$HOME/Library/Logs/DiagnosticReports/"UniVPN* "$out/" 2>/dev/null || true
  log show --last 3m --style compact --predicate 'eventMessage CONTAINS "UniVPN" AND (process == "kernel" OR process == "amfid" OR process == "syspolicyd")' 2>/dev/null | tail -20 || true
  pkill -x UniVPN || true
  exit 1
}
wait_for() { # what, seconds, command
  local what=$1 seconds=$2; shift 2
  for _ in $(seq $((seconds * 2))); do if "$@"; then ok "$what"; return; fi; sleep 0.5; done
  fail "$what"
}
running() { pgrep -x UniVPN > /dev/null; }
ended() { ! running; }
started() { grep -q 'UniVPN started' "$log" 2>/dev/null; }

[ ! -e "$app" ] && [ ! -e "$HOME/Library/Application Support/UniVPN" ] || { echo "UniVPN is already on this Mac."; exit 1; }
sw_vers; uname -m
kind=$([ "$(uname -m)" = arm64 ] && echo arm64 || echo x64)
ditto -xk "$root"/build/macos/UniVPN-*-mac-"$kind".zip /Applications
codesign --verify --deep --strict --verbose=2 "$app" || fail 'the signature is complete'
ok 'the signature is complete'
codesign --display --entitlements - "$program" 2>&1 | grep -E 'flags|cs\.' || true

open "$app"
wait_for 'it starts' 60 started
sleep 8
running || fail 'it keeps running'
screencapture -x "$out/started.png" || true
cat "$log"
if grep -qE 'level=(ERROR|WARN)' "$log"; then fail 'the log has no errors'; fi
ok 'the log has no errors'
ps -axo rss,comm | awk '/MacOS\/UniVPN/ { printf "Memory: %d MB\n", $1 / 1024 }'

"$program" & second=$!
for _ in $(seq 30); do kill -0 $second 2>/dev/null || break; sleep 0.5; done
if kill -0 $second 2>/dev/null; then fail 'a second start ends by itself'; fi
ok 'a second start ends by itself'
running || fail 'the first one keeps running'

# The same as Quit in the menu, and what macOS does when the user signs out.
osascript -e 'tell application id "app.univpn.UniVPN" to quit' || true
wait_for 'it ends when macOS asks' 30 ended
grep -q 'UniVPN closed' "$log" || fail 'it closes properly'
ok 'it closes properly'
rm -rf "$app"
