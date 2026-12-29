#!/bin/bash
# Makes a .dmg from each .zip of build.sh, in the same folder. Runs only on a Mac, because only macOS has the program for it.
set -euo pipefail
cd "$(dirname "$0")/../../build/macos"
for zip in UniVPN-*-mac-*.zip; do
  folder=$(mktemp -d)
  ditto -xk "$zip" "$folder"
  # What users see: the program, and next to it the folder to pull it into.
  ln -s /Applications "$folder/Applications"
  hdiutil create -quiet -ov -volname UniVPN -srcfolder "$folder" -format UDZO "${zip%.zip}.dmg"
  hdiutil verify -quiet "${zip%.zip}.dmg"
  rm -rf "$folder"
  shasum -a 256 "${zip%.zip}.dmg"
done
