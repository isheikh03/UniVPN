#!/usr/bin/env python3
"""Makes UniVPN's libraries smaller for a package. The build scripts of all three systems use it.

    slim.py <system, such as Linux/x86_64> <folder with the .jar files>

It leaves out the unused classes of Compose and BouncyCastle (ProGuard finds them, by the rules in slim.pro) and SQLite for other
systems. The .jar files are then stored without compression: a package compresses all of them together, which works much better.
Run `gradlew :app:createDistributable :app:labClasspath` first."""
import hashlib, io, os, pathlib, shutil, subprocess, sys, zipfile

root = pathlib.Path(__file__).resolve().parent.parent
rules = root / "packaging/slim.pro"
SLIMMED = ("androidx", "animation", "bcpkix", "bcprov", "bcutil", "collection-jvm", "foundation", "graphics-shapes", "kotlinx-", "lifecycle", "material",
           "navigationevent", "runtime", "savedstate", "ui-")
JAVA = 25


def entries(jar):
    with zipfile.ZipFile(jar) as z:
        return {i.filename: z.read(i) for i in z.infolist() if not i.is_dir()}


def store(files, jar):
    with zipfile.ZipFile(jar, "w", zipfile.ZIP_STORED) as z:
        # Flyway finds UniVPN's database scripts only if their folders are listed too.
        folders = {str(parent) + "/" for name in files for parent in pathlib.PurePosixPath(name).parents if parent.name}
        for name in sorted({**files, **dict.fromkeys(folders, b"")}, key=lambda n: (not "META-INF/MANIFEST.MF".startswith(n), n)):
            z.writestr(zipfile.ZipInfo(name), files.get(name, b""))


def one_version(files):
    """The classes for this Java take the place of those for older ones. The signature no longer fits then, and is most of the manifest."""
    for version in range(9, JAVA + 1):
        start = f"META-INF/versions/{version}/"
        files.update({n[len(start):]: c for n, c in files.items() if n.startswith(start)})
    manifest = files["META-INF/MANIFEST.MF"].replace(b"\r\n", b"\n").split(b"\n\n")[0].split(b"\n")
    files["META-INF/MANIFEST.MF"] = b"\n".join(line for line in manifest if not line.startswith(b"Multi-Release")) + b"\n\n"
    return {n: c for n, c in files.items() if not n.startswith("META-INF/versions/") and not (n.startswith("META-INF/") and n.endswith((".SF", ".RSA", ".DSA", ".EC")))}


def slimmed(jars):
    """The folder with the slimmed libraries. They are the same for every system, so they are made only once."""
    lab = root / "app/build/lab"
    tool, java = (lab / "slimmer").read_text(), pathlib.Path((lab / "java").read_text()).parent.parent
    key = hashlib.sha256(tool.encode() + rules.read_bytes() + pathlib.Path(__file__).read_bytes())
    for jar in jars:
        key.update(jar.name.encode() + hashlib.sha256(jar.read_bytes()).digest())
    done = root / "build/slim" / key.hexdigest()[:16]
    if done.is_dir():
        return done
    shutil.rmtree(root / "build/slim", ignore_errors=True)
    work = root / "build/slim/work"
    (work / "in").mkdir(parents=True), (work / "out").mkdir()
    subprocess.run([java / "bin/jimage", "extract", "--dir", work / "java", java / "lib/modules"], check=True)

    line, wanted = [], {}
    for jar in jars:
        if jar.name.startswith(SLIMMED):
            files = entries(jar)
            wanted[jar.name] = one_version(files) if jar.name.startswith("bc") else files
            store(wanted[jar.name], work / "in" / jar.name)
            line += ["-injars", f"{work / 'in' / jar.name}(!META-INF/versions/**)", "-outjars", work / "out" / jar.name]
    for jar in jars:
        if not jar.name.startswith(SLIMMED):
            line += ["-injars", f"{jar}(!META-INF/versions/**,!module-info.class,**.class)"]
    line += ["-outjars", work / "rest.jar"]
    for module in sorted((work / "java").iterdir()):
        if module.name.startswith(("java.", "jdk.unsupported", "jdk.net", "jdk.httpserver", "jdk.management", "jdk.security")):
            line += ["-libraryjars", f"{module}(!module-info.class)"]
    log = subprocess.run([java / "bin/java", "-Xmx3g", "-cp", tool, "proguard.ProGuard", f"@{rules}", *line], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    (root / "build/slim/log.txt").write_text(log.stdout)
    if log.returncode:
        sys.exit(f"{log.stdout[-6000:]}\nProGuard failed, see build/slim/log.txt")
    for name, files in wanted.items():
        # ProGuard only decides about classes. All other files, such as licences, stay as they were.
        used = {n: c for n, c in entries(work / "out" / name).items() if n.endswith(".class") and n != "module-info.class"} if (work / "out" / name).exists() else {}
        store({n: c for n, c in files.items() if not n.endswith(".class")} | used, work / "out" / name)
    (work / "out").rename(done)
    shutil.rmtree(work)
    return done


def main(system, folder):
    jars = sorted(pathlib.Path(folder).glob("*.jar"))
    before = sum(j.stat().st_size for j in jars)
    small = slimmed(jars)
    packed = 0
    for jar in jars:
        files = entries(small / jar.name if (small / jar.name).exists() else jar)
        if jar.name.startswith("sqlite-jdbc"):
            natives = "org/sqlite/native/"
            files = {n: c for n, c in files.items() if not n.startswith(natives) or n.startswith(f"{natives}{system}/")}
            if not any(n.startswith(natives) for n in files):
                sys.exit(f"SQLite has nothing for {system}")
        store(files, jar)
        memory = io.BytesIO()
        with zipfile.ZipFile(memory, "w", zipfile.ZIP_DEFLATED) as z:
            for name, content in files.items():
                z.writestr(name, content)
        packed += memory.tell()
    print(f"Libraries for {system}: {before / 1e6:.1f} MB before, {packed / 1e6:.1f} MB now (compared in the same form)")


main(*sys.argv[1:])
