#!/usr/bin/env python3
"""Turns the results of the tests into notes on the page of the GitHub run, so that nobody has to search the log."""
import pathlib
import re
import xml.etree.ElementTree as xml

root = pathlib.Path(__file__).resolve().parents[2]


def note(kind, title, text):
    print(f"::{kind} title={title}::" + text[:3500].replace("%", "%25").replace("\r", "").replace("\n", "%0A"))


count = failed = 0
real, left = [], []
for file in sorted(root.rglob("test-results/**/TEST-*.xml")):
    suite = xml.parse(file).getroot()
    short = suite.get("name").rsplit(".", 1)[-1]
    for case in suite.iter("testcase"):
        count += 1
        name = f"{short}: {case.get('name')}"
        problem = case.find("failure")
        if problem is not None:
            failed += 1
            note("error", short, f"{case.get('name')}\n{problem.text}")
        elif case.find("skipped") is not None:
            left.append(name)
        elif short in ("MacAppTest", "MacVpnTest") or "real" in name:
            real.append(f"{name} ({case.get('time')} s)")
    if short in ("MacAppTest", "MacPlatformTest", "MacVpnTest"):
        lines = (suite.findtext("system-out") or "").split("\n")
        note("notice", "What macOS answered", "\n".join(line for line in lines if not re.match(r"\d\d:\d\d", line)))
note("notice", "Tests", f"{count} tests, {failed} failed, {len(left)} skipped\n\nRan against macOS:\n" + "\n".join(real) + "\n\nSkipped:\n" + "\n".join(left))
result = root / "build/macos-test/result.txt"
if result.exists():
    note("notice", "The program itself", result.read_text())
