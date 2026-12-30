#!/bin/bash
# Puts the source of build/windows-openconnect into a .zip: source.sh <file>. The licences of OpenConnect and its libraries want
# that everybody who gets the programs can get exactly this source from the same place.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../../.." && pwd)
work="$root/build/windows-tools/openconnect"; parts="$root/build/windows-openconnect/licences/README.txt"
folder="$root/build/windows-tools/openconnect-source"; mkdir -p "$folder"
# The names are in the list that compile.sh wrote down. GCC's runtime has an exception that asks for nothing, and its source is huge.
wanted=(); while read -r package; do
  wanted+=("$package"); [ -f "$folder/$package" ] && continue
  [[ $package =~ ^(.+)-([^-]+)-([^-]+)\.src\.rpm$ ]]
  curl -sSfL -o "$folder/$package.new" "https://kojipkgs.fedoraproject.org/packages/${BASH_REMATCH[1]}/${BASH_REMATCH[2]}/${BASH_REMATCH[3]}/src/$package"
  mv "$folder/$package.new" "$folder/$package"
done < <(grep -oE '[^ ]+\.src\.rpm$' "$parts" | grep -v '^mingw-gcc-' | sort -u)
[ ${#wanted[@]} -ge 5 ]
for file in "$folder"/*.rpm; do [[ " ${wanted[*]} " == *" ${file##*/} "* ]] || rm "$file"; done
cp "$work/openconnect.tar.gz" "$folder/$(tar tzf "$work/openconnect.tar.gz" | head -1 | cut -d/ -f1).tar.gz"
cp "$here"/{build.sh,compile.sh,Dockerfile,network.js} "$parts" "$folder/"
rm -f "$1"; (cd "$folder" && zip -qX "$1" ./*)
