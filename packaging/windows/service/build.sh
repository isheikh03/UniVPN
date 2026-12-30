#!/bin/bash
# Compiles univpn-service.c into build/windows-service. Needs Docker. packaging/windows/build.sh puts it into the installer.
set -eu
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../../.." && pwd); out="$root/build/windows-service"
mkdir -p "$out"
# The compiler is the one for OpenConnect.
docker run --rm --network none -u "$(id -u):$(id -g)" -v "$here:/in:ro" -v "$out:/out" "$(docker build -q "$here/../openconnect")" \
  x86_64-w64-mingw32-gcc -std=c17 -O2 -Wall -Wextra -Werror -municode -mwindows -static -s -D_WIN32_WINNT=0x0A00 -Wl,--dynamicbase,--nxcompat,--high-entropy-va -o /out/univpn-service.exe /in/univpn-service.c
ls -l "$out/univpn-service.exe"
