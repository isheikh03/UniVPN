#!/usr/bin/env python3
"""Tells installed versions of UniVPN about a new one: writes the signed file UPDATE into a folder with packages.

    packaging/sign-update.py <folder> "<what is new, in a sentence or two>"

The folder has the packages of exactly one version. The private key is in $UNIVPN_UPDATE_KEY, or in ~/.config/univpn-release/update.key.
It must never get into the repository. Needs openssl 3.
"""
import base64, hashlib, os, pathlib, re, subprocess, sys, tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
RELEASE = ROOT / "core/application/src/main/kotlin/app/univpn/application/updates/Release.kt"
# What UniVPN looks for. See "ending" in LinuxUpdate, WindowsUpdate and MacUpdate.
ENDINGS = ("_amd64.deb", ".x86_64.rpm", "-x86_64.AppImage", "-setup.exe", "-mac-arm64.zip", "-mac-x64.zip")


def openssl(*arguments):
    return subprocess.run(["openssl", *map(str, arguments)], check=True, capture_output=True).stdout


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    folder, news = pathlib.Path(sys.argv[1]), " ".join(sys.argv[2].split())
    if not 1 <= len(news) <= 400:
        sys.exit("Say what is new in 1 to 400 characters.")
    key = pathlib.Path(os.environ.get("UNIVPN_UPDATE_KEY") or pathlib.Path.home() / ".config/univpn-release/update.key")
    if key.stat().st_mode & 0o077:
        sys.exit(f"Other people can read {key}. Run: chmod 600 {key}")
    public = base64.b64encode(openssl("pkey", "-in", key, "-pubout", "-outform", "DER")).decode()
    if "UNIVPN_UPDATE_KEY" not in os.environ and f'"{public}"' not in RELEASE.read_text():
        sys.exit("This is not the key that UniVPN trusts. Installed versions would ignore the update.")

    files, versions = [], set()
    for ending in ENDINGS:
        found = sorted(folder.glob("*" + ending))
        if len(found) != 1:
            sys.exit(f"The folder must have exactly one file that ends with {ending}, and has {len(found)}.")
        name = found[0].name
        versions.add(re.search(r"\d+\.\d+\.\d+", name).group())
        with found[0].open("rb") as file:
            files.append(f"{hashlib.file_digest(file, 'sha256').hexdigest()} {found[0].stat().st_size} {name}")
    if len(versions) != 1:
        sys.exit(f"The folder has files of several versions: {', '.join(sorted(versions))}.")
    version = versions.pop()

    text = "\n".join([f"UniVPN {version}", news, *files]).encode() + b"\n"
    with tempfile.TemporaryDirectory() as own:
        message, signature, half = (pathlib.Path(own) / name for name in ("message", "signature", "public"))
        message.write_bytes(text)
        openssl("pkeyutl", "-sign", "-rawin", "-inkey", key, "-in", message, "-out", signature)
        openssl("pkey", "-in", key, "-pubout", "-out", half)
        openssl("pkeyutl", "-verify", "-rawin", "-pubin", "-inkey", half, "-in", message, "-sigfile", signature)
        (folder / "UPDATE").write_bytes(base64.b64encode(signature.read_bytes()) + b"\n" + text)
    print(f"{folder / 'UPDATE'} offers version {version} with {len(files)} files.")


if __name__ == "__main__":
    main()
