#!/bin/bash
# Installs, starts, upgrades and removes the packages of build/packages on several distributions, in containers.
# Only what the package itself asks for is installed, so a missing dependency is found. Needs Docker.
#   test.sh [folder with older packages to upgrade from]
# ONLY=<text> chooses the distributions with this text in their name.
set -u
root=$(cd "$(dirname "$0")/../.." && pwd); new="${UNIVPN_PACKAGES:-$root/build/packages}"; old=${1:-}
out="$root/build/package-tests"; rm -rf "$out"; mkdir -p "$out"
screen=univpn-package-screen; failed=0
trap 'docker rm -f $screen univpn-package-test >/dev/null 2>&1; docker volume rm $screen >/dev/null 2>&1' EXIT
docker build -q -t $screen - >/dev/null <<'D'
FROM ubuntu:26.04
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends xvfb xdotool imagemagick >/dev/null
D
docker rm -f $screen >/dev/null 2>&1
docker run -d --name $screen -v "$screen:/tmp/.X11-unix" $screen Xvfb :99 -screen 0 1280x800x24 -ac >/dev/null

in_test() { docker exec univpn-package-test sh -c "$1"; }
as_user() { docker exec -u 1000 -e HOME=/home/sam -e DISPLAY=:99 -e XDG_RUNTIME_DIR=/tmp/run univpn-package-test sh -c "$1"; }
fail() { echo "FAILED $name: $1"; failed=1; }

# Starts the program, waits for its window, and closes it again.
starts() {
  docker exec -d -u 1000 -e HOME=/home/sam -e DISPLAY=:99 -e XDG_RUNTIME_DIR=/tmp/run univpn-package-test sh -c "exec $1 > /tmp/start.log 2>&1"
  local begin=$SECONDS
  until docker exec $screen env DISPLAY=:99 xdotool search --onlyvisible --name '^UniVPN$' >/dev/null 2>&1; do
    [ $((SECONDS - begin)) -gt 40 ] && { fail "no window after $2"; in_test 'cat /tmp/start.log' | head -20; return; }
    sleep 0.2
  done
  sleep 2; docker exec $screen sh -c 'DISPLAY=:99 import -window root png:-' > "$out/$name-$2.png"
  as_user 'grep -h "WARN\|ERROR" ~/.local/share/univpn/logs/*.log' > "$out/$name-$2.log"
  in_test 'for p in /proc/[0-9]*; do [ "${p#/proc/}" != $$ ] && grep -qi univpn "$p/cmdline" 2>/dev/null && kill "${p#/proc/}" 2>/dev/null; done; true'
  sleep 1.5
}

check() { # distribution, kind of package, how to install, how to remove, package with dbus-run-session
  name=$(echo "$1" | tr '/:' '--'); [[ $name == *"${ONLY:-}"* ]] || return; local kind=$2 install=$3 remove=$4 package older
  docker rm -f univpn-package-test >/dev/null 2>&1
  docker run -d --name univpn-package-test --init -v "$new:/new:ro" ${old:+-v "$old:/old:ro"} -v "$screen:/tmp/.X11-unix" "$1" sleep infinity >/dev/null
  in_test 'useradd -m -u 1000 sam 2>/dev/null || { usermod -l sam -d /home/sam -m "$(id -un 1000)"; }; mkdir -m 700 -p /tmp/run; chown 1000 /tmp/run'
  in_test 'find /opt /usr/share/applications /usr/share/icons /usr/bin -iname "*univpn*" 2>/dev/null' | grep -q . && fail "not a clean start"
  package=$(cd "$new" && ls *.$kind | grep "$version"); older=$([ -n "$old" ] && cd "$old" && ls *.$kind 2>/dev/null | head -1)
  if [ -n "$older" ]; then
    # Versions before 0.9.0 need a message bus to start, and their .deb needs these folders. Every desktop has both.
    if in_test "mkdir -p /usr/share/desktop-directories /usr/share/applications /etc/xdg/menus; $install $5" > /dev/null 2>&1 && in_test "$install /old/$older" > "$out/$name-install-old.txt" 2>&1; then
      in_test 'test -s /etc/machine-id || echo 0123456789abcdef0123456789abcdef > /etc/machine-id'
      starts "dbus-run-session /opt/univpn/bin/UniVPN" old
      as_user 'cd ~/.local/share/univpn && test -f univpn.db && echo mark > kept' || fail "the older version saved nothing"
    else
      echo "       $name: the older package can't be installed here"; older=
    fi
  fi
  in_test "$install /new/$package" > "$out/$name-install.txt" 2>&1 || { fail installing; tail -5 "$out/$name-install.txt"; return; }
  starts univpn new
  in_test 'test -f /usr/share/applications/univpn-UniVPN.desktop' || fail "no menu entry"
  [ -z "$older" ] || as_user 'grep -q mark ~/.local/share/univpn/kept' || fail "the upgrade lost data"
  in_test "$remove" > "$out/$name-remove.txt" 2>&1 || fail removing
  in_test 'find /opt /usr /etc -iname "*univpn*" 2>/dev/null' | grep . && fail "files left behind"
  as_user 'test -f ~/.local/share/univpn/univpn.db' || fail "the user's data is gone"
  echo "done   $name ${older:+(with upgrade)}"
}

appimage() { # distribution, how to install the libraries every desktop has
  name=$(echo "$1" | tr '/:' '--')-appimage; [[ $name == *"${ONLY:-}"* ]] || return
  docker rm -f univpn-package-test >/dev/null 2>&1
  docker run -d --name univpn-package-test --init -v "$new:/new:ro" -v "$screen:/tmp/.X11-unix" "$1" sleep infinity >/dev/null
  in_test 'useradd -m -u 1000 sam 2>/dev/null || usermod -l sam -d /home/sam -m "$(id -un 1000)"; mkdir -m 700 -p /tmp/run; chown 1000 /tmp/run'
  in_test "$2" > "$out/$name-install.txt" 2>&1 || fail libraries
  # Containers can't mount it, so it unpacks itself there.
  starts "env APPIMAGE_EXTRACT_AND_RUN=1 /new/UniVPN-$version-x86_64.AppImage" new
  echo "done   $name"
}

version=$(sed -n 's/^univpn.version=//p' "$root/gradle.properties")
apt='apt-get update -qq; DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends'
for d in debian:12 debian:13 ubuntu:22.04 ubuntu:24.04 ubuntu:26.04; do check $d deb "$apt" 'apt-get purge -y -qq univpn' dbus; done
for d in fedora:latest rockylinux/rockylinux:9; do check $d rpm 'dnf install -y -q --setopt=install_weak_deps=False' 'dnf remove -y -q univpn' dbus-daemon; done
check opensuse/leap:latest rpm 'zypper -n -q install --no-recommends --allow-unsigned-rpm' 'zypper -n -q remove univpn' dbus-1-daemon
libraries='libfreetype6 libfontconfig1 libgl1 libx11-6 libxext6 libxi6 libxrender1 libxtst6'
appimage ubuntu:22.04 "$apt $libraries"
appimage debian:13 "$apt $libraries"
[ $failed = 0 ] && echo "All packages work"; exit $failed
