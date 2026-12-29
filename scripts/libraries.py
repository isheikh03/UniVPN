#!/usr/bin/env python3
"""
Looks after the libraries that UniVPN ships.
  libraries.py check     asks osv.dev for known vulnerabilities. Sends only the names and versions of the libraries
  libraries.py notices   writes their licenses to packaging/THIRD-PARTY.txt
Both run Gradle first to get the current list.
"""
import collections
import glob
import json
import os
import re
import subprocess
import sys
import urllib.request
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CACHE = os.path.join(os.environ.get("GRADLE_USER_HOME", os.path.expanduser("~/.gradle")), "caches/modules-2/files-2.1")
# A version with known holes. If the service doesn't report it, the check itself is broken.
KNOWN_BAD = "ch.qos.logback:logback-core:1.2.3"


def lines(name):
    with open(f"{ROOT}/app/build/libraries/{name}.txt") as file:
        return file.read().splitlines()


def ask(url, data=None):
    request = urllib.request.Request(url, data and json.dumps(data).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as answer:
        return json.load(answer)


def check():
    libraries = lines("names") + [KNOWN_BAD]
    queries = [{"package": {"ecosystem": "Maven", "name": name.rsplit(":", 1)[0]}, "version": name.rsplit(":", 1)[1]} for name in libraries]
    results = ask("https://api.osv.dev/v1/querybatch", {"queries": queries})["results"]
    if len(results) != len(libraries) or not results[-1].get("vulns"):
        sys.exit("The answer is not usable: a library with known holes was not reported.")
    found = [(name, [v["id"] for v in result["vulns"]]) for name, result in zip(libraries[:-1], results) if result.get("vulns")]
    for name, ids in found:
        print(name)
        for vulnerability in ids:
            print(f"  https://osv.dev/{vulnerability}  {ask('https://api.osv.dev/v1/vulns/' + vulnerability).get('summary', '')}")
    print(f"{len(libraries) - 1} libraries, {len(found)} with known vulnerabilities")
    sys.exit(1 if found else 0)


def declared(group, module, version, depth=0):
    """The license names in the library's own description, or in that of its parent."""
    with open(glob.glob(f"{CACHE}/{group}/{module}/{version}/*/*.pom")[0], encoding="utf-8") as file:
        pom = file.read()
    if licenses := re.search(r"<licenses>(.*?)</licenses>", pom, re.S):
        return " or ".join(name.strip() for name in re.findall(r"<name>(.*?)</name>", licenses[1], re.S))
    parent = re.search(r"<parent>(.*?)</parent>", pom, re.S)
    if parent and depth < 5:
        return declared(*(re.search(f"<{tag}>(.*?)</{tag}>", parent[1], re.S)[1].strip() for tag in ("groupId", "artifactId", "version")), depth + 1)
    sys.exit(f"{group}:{module} names no license. Look it up and handle it here.")


def notices():
    texts, users, names = {}, collections.defaultdict(list), []
    extra = sorted(glob.glob(f"{ROOT}/packaging/licenses/*.txt"))
    for line in lines("jars"):
        name, jar = line.split("\t")
        license_name = declared(*name.split(":"))
        names.append(f"  {name}  -  {license_name}")
        with zipfile.ZipFile(jar) as archive:
            for entry in archive.namelist():
                if re.search(r"(^|/)(LICENSE|NOTICE|COPYRIGHT|ADDITIONAL_LICENSE_INFO)[^/]*$", entry) and not entry.endswith(".class"):
                    text = archive.read(entry).decode("utf-8", "replace").strip()
                    key = " ".join(text.split())
                    texts[key] = text
                    if name not in users[key]:
                        users[key].append(name)
    out = ["UniVPN contains the following software by others.", "", *names, "",
           "The Java runtime's licenses are in lib/runtime/legal. Texts without a library name below belong to parts inside these libraries.", ""]
    for path in extra:
        with open(path, encoding="utf-8") as file:
            out += ["=" * 100, os.path.basename(path).removesuffix(".txt"), "=" * 100, "", file.read().strip(), ""]
    for key, text in texts.items():
        out += ["=" * 100, *users[key], "=" * 100, "", text, ""]
    with open(f"{ROOT}/packaging/THIRD-PARTY.txt", "w", encoding="utf-8") as file:
        file.write("\n".join(out))
    print(f"{len(names)} libraries, {len(texts) + len(extra)} license texts")


if len(sys.argv) != 2 or sys.argv[1] not in ("check", "notices"):
    sys.exit(__doc__)
subprocess.run([f"{ROOT}/gradlew", "-q", "-p", ROOT, ":app:listLibraries"], check=True)
{"check": check, "notices": notices}[sys.argv[1]]()
