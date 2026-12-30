#!/usr/bin/env python3
"""Prints the downloads of one published version for docs/VERSIONS.md.

    version-links.py [commit of the branch downloads, the newest without it]

Every release replaces the files on that branch, but Git keeps the old ones. A link with the commit in it always leads to the
same files, so the branch must never be rewritten."""
import subprocess, sys

SITE = "https://github.com/isheikh03/UniVPN"
SYSTEMS = (("Debian, Ubuntu", (".deb",)), ("Fedora, Red Hat family, openSUSE", (".rpm",)), ("Other Linux systems", (".AppImage",)), ("Windows", ("-setup.exe", ".msi")),
           ("Mac with Apple's processor", ("-mac-arm64.zip",)), ("Mac with an Intel processor", ("-mac-x64.zip",)), ("Source of OpenConnect", ("-openconnect-source.zip",)))


def git(*order):
    return subprocess.run(["git", *order], check=True, capture_output=True, text=True).stdout.strip()


commit = git("rev-parse", sys.argv[1] if len(sys.argv) > 1 else "origin/downloads")
sizes = {row.split("\t")[1]: int(row.split()[3]) for row in git("ls-tree", "-l", commit).splitlines()}
version = next(name for name in sizes if name.endswith(".deb")).split("_")[1]
print(f"## {version}\n\n{git('log', '-1', '--format=%cs', commit)}\n\n| System | Download | Size |\n|---|---|---|")
for system, ends in SYSTEMS:
    for name in (n for end in ends for n in sizes if n.endswith(end)):
        print(f"| {system} | [{name}]({SITE}/raw/{commit}/{name}) | {sizes[name] / 1e6:.0f} MB |")
print(f"\n[Checksums]({SITE}/raw/{commit}/SHA256SUMS)")
