# The files are ready-made (see package.sh), so nothing is compiled, stripped or searched for dependencies.
%global debug_package %{nil}
%global __os_install_post %{nil}
%global _build_id_links none
Name:           univpn
Version:        %{version_}
Release:        1
Summary:        Simple, secure VPN client
License:        Proprietary
Group:          Productivity/Networking/Security
AutoReqProv:    no
Requires:       libc.so.6()(64bit) libstdc++.so.6()(64bit) libz.so.1()(64bit) libfreetype.so.6()(64bit) libfontconfig.so.1()(64bit) libGL.so.1()(64bit)
Requires:       libX11.so.6()(64bit) libXext.so.6()(64bit) libXi.so.6()(64bit) libXrender.so.1()(64bit) libXtst.so.6()(64bit)
Recommends:     NetworkManager xdg-utils

%description
Connects OpenVPN, WireGuard, IKEv2, IPsec, L2TP, SSTP, Cisco AnyConnect and
Fortinet VPNs, SSH tunnels, proxies and Shadowsocks from one window.

%install
mkdir -p %{buildroot}
cp -r --preserve=all %{tree}/. %{buildroot}/

%posttrans -f %{open}

%files
%defattr(-,root,root,-)
/opt/univpn
/usr/bin/univpn
/usr/share/applications/univpn-UniVPN.desktop
/usr/share/icons/hicolor/512x512/apps/univpn.png
/usr/share/doc/univpn
