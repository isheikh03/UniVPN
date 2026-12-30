#!/bin/bash
# Runs inside the container of build.sh.
set -euo pipefail
cp -r /work ~/w; cd ~/w; chmod -R u+w .
content=(--app-content THIRD-PARTY.txt --app-content wireguard --app-content shadowsocks --app-content service); more=(service/univpn-service.exe {wireguard,shadowsocks}/LICENSES.txt wireguard/wireguard.exe shadowsocks/sslocal.exe)
if [ -d openconnect ]; then content+=(--app-content openconnect); more+=(openconnect/openconnect.exe openconnect/wintun.dll openconnect/network.js openconnect/licences/README.txt); fi
# Java complains about parts of Windows that Wine doesn't have. The checks below decide whether it worked.
wine /jdk/bin/jpackage.exe --type app-image --dest out --name UniVPN --app-version "$VERSION" --vendor UniVPN --description "Simple, secure VPN client" \
  --icon univpn.ico --input input --runtime-image runtime "${content[@]}" --main-jar "$(cd input && ls "app-$VERSION"*.jar)" --main-class univpn.UniVPN \
  --java-options '-Dcompose.application.resources.dir=$APPDIR/resources' --java-options -Dcompose.application.configure.swing.globals=true \
  --java-options --enable-native-access=ALL-UNNAMED --java-options -Xmx384m --java-options -XX:-CreateCoredumpOnCrash \
  --java-options '-Dskiko.library.path=$APPDIR' > jpackage.log 2>&1 || { cat jpackage.log; exit 1; }
for file in UniVPN.exe THIRD-PARTY.txt app/UniVPN.cfg app/icudtl.dat app/skiko-windows-x64.dll runtime/bin/server/jvm.dll "${more[@]}"; do [ -s "out/UniVPN/$file" ] || { cat jpackage.log; echo "Missing: $file"; exit 1; }; done
chmod -R u+w out
(cd out/UniVPN && find . -type f -printf '%P\n' | sort | wixl-heat -p '' --directory-ref INSTALLDIR --component-group Files --var var.Files --win64) > files.wxs
wixl --arch x64 -D Version="$VERSION" -D Files=out/UniVPN -D Win64=yes -o "/tmp/UniVPN-$VERSION.msi" univpn.wxs files.wxs
# wixl only prints a warning when it leaves something out. 242 is: start a program, don't wait for it, ignore its result. 3186 is: start a
# program with administrator rights, wait for it, ignore its result.
msiinfo export "/tmp/UniVPN-$VERSION.msi" CustomAction | grep -q "^OpenUniVPN.242.EXPLORER." || { echo "The installer doesn't open UniVPN." >&2; exit 1; }
msiinfo export "/tmp/UniVPN-$VERSION.msi" CustomAction | grep -q "^RemoveServices.3186.SERVICE." || { echo "Uninstalling leaves the services behind." >&2; exit 1; }
