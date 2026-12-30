#!/bin/bash
# Runs inside the container of build.sh. /app is the program with its Java runtime.
set -eu
umask 022
here=/packaging/linux; tree=/tmp/tree

# --- the files, the same for all packages
mkdir -p "$tree"/opt "$tree"/usr/{bin,share/applications,share/icons/hicolor/512x512/apps,share/doc/univpn}
cp -r /app "$tree/opt/univpn"; chmod -R u+w,go+rX,go-w "$tree/opt/univpn"
cp /packaging/THIRD-PARTY.txt "$tree/opt/univpn/lib/"
# The names inside of Java and the graphics library that only their developers need.
find "$tree/opt/univpn" -name '*.so' -exec strip --strip-unneeded {} +
ln -s ../../opt/univpn/bin/UniVPN "$tree/usr/bin/univpn"
sed 's|^Exec=UniVPN|Exec=/opt/univpn/bin/UniVPN|' "$here/univpn-UniVPN.desktop" > "$tree/usr/share/applications/univpn-UniVPN.desktop"
desktop-file-validate "$tree/usr/share/applications/univpn-UniVPN.desktop"
cp "$here/univpn.png" "$tree/usr/share/icons/hicolor/512x512/apps/univpn.png"
{ echo "UniVPN. All rights reserved."; echo; cat /packaging/THIRD-PARTY.txt; } > "$tree/usr/share/doc/univpn/copyright"
find "$tree" -exec touch -h -d "@$SOURCE_DATE_EPOCH" {} +

# --- .deb
cp -r --preserve=all "$tree" /tmp/deb; mkdir /tmp/deb/DEBIAN
sed "s/@VERSION@/$VERSION/; s/@SIZE@/$(du -sk "$tree" | cut -f1)/" "$here/control" > /tmp/deb/DEBIAN/control
# Packages before 0.9.0 can fail to remove their menu entry. Then dpkg asks this package whether to go on.
printf '#!/bin/sh\nexit 0\n' > /tmp/deb/DEBIAN/prerm; chmod 755 /tmp/deb/DEBIAN/prerm
{ printf '#!/bin/sh\n[ "$1" = configure ] || exit 0\n'; cat "$here/open.sh"; } > /tmp/deb/DEBIAN/postinst; chmod 755 /tmp/deb/DEBIAN/postinst
(cd /tmp/deb && find opt usr -type f -print0 | sort -z | xargs -0 md5sum > DEBIAN/md5sums)
dpkg-deb --root-owner-group -Zxz -z9 -Sextreme --build /tmp/deb "/out/univpn_${VERSION}_amd64.deb" >/dev/null

# --- .rpm
rpmbuild -bb --quiet --define "_topdir /tmp/rpm" --define "_dbpath /tmp/rpmdb" --define "version_ $VERSION" --define "tree $tree" --define "open $here/open.sh" --define "_rpmdir /out" --define '_rpmfilename %%{NAME}-%%{VERSION}-%%{RELEASE}.%%{ARCH}.rpm' \
  --define 'use_source_date_epoch_as_buildtime 1' --define 'build_mtime_policy clamp_to_source_date_epoch' --define '_buildhost localhost' --define '_binary_payload w9.xzdio' "$here/univpn.spec"

# --- AppImage
dir=/tmp/AppDir; mkdir -p "$dir"
cp -r --preserve=all "$tree/opt/univpn/." "$dir/"
cp "$here/univpn-UniVPN.desktop" "$dir/"; cp "$here/univpn.png" "$dir/univpn.png"; ln -s univpn.png "$dir/.DirIcon"; ln -s bin/UniVPN "$dir/AppRun"
cp /runtime /tmp/runtime
mksquashfs "$dir" /tmp/app.squashfs -quiet -no-progress -all-root -comp zstd -Xcompression-level 22 -b 1M >/dev/null
cat /tmp/runtime /tmp/app.squashfs > "/out/UniVPN-$VERSION-x86_64.AppImage"; chmod 755 "/out/UniVPN-$VERSION-x86_64.AppImage"
