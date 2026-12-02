#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""tests/check_version_consistency.py: the version, in every file that carries it, agrees.

usage: check_version_consistency.py [ROOT]

A release bumps the version in the pom, in the sources that answer it, and in the
scripts and the guides that expect it. Bumping some of them and not the others
breaks the build in a way that reads like a product fault rather than a missed
string, so the files are checked here instead.
"""
import os
import re
import sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else "."

# The files that carry the extension's version. Each must carry it.
MUST_CARRY = [
    "druid-extension/pom.xml",
    "mcp/manifest.json",
    "mcp/src/main/java/com/fractalsqlabs/fractalsql/mcp/Main.java",
    "mcp/src/main/resources/com/fractalsqlabs/fractalsql/mcp/tools.json",
    "service/jvm/src/main/java/com/fractalsqlabs/fractalsql/daemon/Dispatcher.java",
    "service/jvm/src/main/java/com/fractalsqlabs/fractalsql/daemon/AnalyticsFunctions.java",
    "tests/druid_sql.py",
    "tests/druid_multihost.py",
    "mcp/tests/mock_druid.py",
    "docs/getting-started.md",
    "docs/docker-demo.md",
    "docs/mcp-plugin.md",
    "packaging/rpm/fractalsql-druid.spec",
]

# The files that carry the extension's version and nothing else that looks like
# one, so a version left behind in them is the extension's old version.
ONLY_OURS = [
    "tests/druid_sql.py",
    "tests/druid_multihost.py",
    "mcp/tests/mock_druid.py",
    "docs/getting-started.md",
    "docs/docker-demo.md",
    "docs/mcp-plugin.md",
    "packaging/rpm/fractalsql-druid.spec",
]

IPV4 = re.compile(r"\b\d{1,3}(?:\.\d{1,3}){3}\b")
VERSION = re.compile(r"\b\d+\.\d+\.\d+\b")


def pom_version(root):
    text = open(os.path.join(root, "druid-extension/pom.xml"), encoding="utf-8").read()
    m = re.search(r"<version>([^<]+)</version>", text)
    return m.group(1) if m else None


def versions_in(path):
    text = open(path, encoding="utf-8", errors="replace").read()
    return sorted(set(VERSION.findall(IPV4.sub(" ", text))))


def main():
    want = pom_version(ROOT)
    if not want:
        print("could not read the version from druid-extension/pom.xml")
        return 1
    failures = []
    for rel in MUST_CARRY:
        path = os.path.join(ROOT, rel)
        if not os.path.exists(path):
            failures.append("%s is missing" % rel)
            continue
        if want not in versions_in(path):
            failures.append("%s does not carry the version %s (it has %s)"
                            % (rel, want, ", ".join(versions_in(path)) or "none"))
    # A file that carries the version and no other of its own is only stale if it
    # carries a version of the same series. A guide may name the version of
    # another product — Druid's, or DuckDB's — and that is not a stale ours.
    series = want.split(".")[0]
    for rel in ONLY_OURS:
        path = os.path.join(ROOT, rel)
        if not os.path.exists(path):
            continue
        others = [v for v in versions_in(path) if v != want and v.split(".")[0] == series]
        if others:
            failures.append("%s carries a version that is not %s: %s"
                            % (rel, want, ", ".join(others)))
    for f in failures:
        print("FAIL %s" % f)
    if failures:
        return 1
    print("every file that carries the version carries %s, and none carries an older one" % want)
    return 0


if __name__ == "__main__":
    sys.exit(main())
