#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""Every SQL function that changes state is known to everything that has to refuse it.

Usage: check_function_lists.py ROOT

The extension asks a permission for the functions in FractalSqlAccess.MANAGE_FUNCTIONS, and the daemon refuses
model-written SQL that calls a name in SqlGate.DENIED. A function the registry marks stateful (class s) must be in the
first, and everything in the first must be matched by the second.
"""
import os
import re
import sys

root = sys.argv[1] if len(sys.argv) > 1 else "."


def read(*parts):
    with open(os.path.join(root, *parts), encoding="utf-8") as f:
        return f.read()


def block(text, start, end):
    a = text.index(start)
    return text[a:text.index(end, a)]


extension = ("druid-extension", "src", "main", "java", "com", "fractalsqlabs", "fractalsql", "druid")
daemon = ("service", "jvm", "src", "main", "java", "com", "fractalsqlabs", "fractalsql", "daemon")
sql = {n.lower() for n in re.findall(r'\badd\(\s*\d+,\s*"(FRACTAL_[A-Z0-9_]+)"', read(*extension, "FractalFn.java"))}
access = read(*extension, "FractalSqlAccess.java")
managing = {n.lower() for n in re.findall(r'"(FRACTAL_[A-Z0-9_]+)"', block(access, "MANAGE_FUNCTIONS = Set.of(", ");"))}
provider = {n.lower() for n in re.findall(r'"(FRACTAL_[A-Z0-9_]+)"', block(access, "PROVIDER_FUNCTIONS = Set.of(", ");"))}
denied = re.findall(r'"([a-z_]+)"', block(read(*daemon, "SqlGate.java"), "DENIED = {", "};"))
registry = re.findall(r"^X\((fractal_[a-z0-9_]+),\s*\w+,\s*(\w)\)", read("service", "protocol", "functions.def"), re.M)
if not sql or not managing or not provider or not denied or not registry:
    sys.exit("check_function_lists: a list could not be read")

problems = []
for name, kind in registry:
    if kind == "s" and name in sql and name not in managing:
        problems.append(name + " is stateful but needs no permission to call")
    if kind == "e" and name in sql and name not in managing | provider:
        problems.append(name + " calls the provider but needs no permission to call")
for name in sorted(managing | provider):
    if name not in sql:
        problems.append(name + " is guarded but is not a SQL function")
for name in sorted(managing):
    if not any(name.startswith(prefix) for prefix in denied):
        problems.append(name + " changes state but generated SQL may call it, as the daemon sees it")
for p in problems:
    print("check_function_lists: FAIL " + p)
if problems:
    sys.exit(1)
print("check_function_lists: PASS (%d state-changing, %d provider functions)" % (len(managing), len(provider)))
