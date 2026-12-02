#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""Every call of a SQL function shown in the guides gives the number of arguments Druid accepts.

Usage: check_doc_calls.py ROOT

A Calcite operator has a fixed arity, so an example that leaves an argument out, or shows an optional one, fails when it
is typed. A name shown with an ellipsis among its arguments is a mention, not a call.
"""
import glob
import os
import re
import sys

root = sys.argv[1] if len(sys.argv) > 1 else "."
registry = open(os.path.join(root, "druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalFn.java"),
                encoding="utf-8").read()
arity = {}
for m in re.finditer(r'\badd\(\s*\d+,\s*"(FRACTAL_[A-Z0-9_]+)",\s*RetType\.\w+,\s*new ArgType\[(?:0\]|\]\s*\{([^}]*)\})', registry):
    arity[m.group(1).lower()] = len([a for a in (m.group(2) or "").split(",") if a.strip()])
if len(arity) != len(re.findall(r'\badd\(\s*\d+,\s*"FRACTAL_', registry)) or not arity:
    sys.exit(f"only {len(arity)} functions read from the registry")


def arguments(text, start):
    """The arguments of the call whose opening parenthesis is at start, or None when it is not closed nearby."""
    depth, quote, parts, current = 0, "", [], ""
    for i in range(start, min(len(text), start + 1500)):
        c = text[i]
        if quote:
            current += c
            if c == quote:
                quote = ""
            continue
        if c in "'\"":
            quote = c
        elif c in "([{":
            depth += 1
            if depth == 1:
                continue
        elif c in ")]}":
            depth -= 1
            if depth == 0:
                parts.append(current)
                return [p.strip() for p in parts]
        elif c == "," and depth == 1:
            parts.append(current)
            current = ""
            continue
        current += c
    return None


bad = 0
checked = 0
for path in sorted(glob.glob(os.path.join(root, "docs/*.md")) + [os.path.join(root, "README.md")]):
    text = open(path, encoding="utf-8").read()
    for m in re.finditer(r"\bfractal_[a-z0-9_]+(?=\()", text, re.I):
        name = m.group(0).lower()
        if name not in arity:
            continue
        args = arguments(text, m.end())
        if args is None or any(a in ("…", "...") for a in args):
            continue
        if args == [""]:
            args = []
        # "name()" in running text names the function; it is a call only where the function takes no argument
        if not args and arity[name] and "SELECT" not in text[text.rfind("\n", 0, m.start()) + 1:m.start()].upper():
            continue
        checked += 1
        # "[, x]" and "x?" mark an optional argument, which Druid does not have
        if len(args) != arity[name] or any("[," in a or re.fullmatch(r"\w+\?", a) for a in args):
            bad += 1
            line = text.count("\n", 0, m.start()) + 1
            shown = " ".join(text[m.start():m.start() + 110].split())
            print(f"{os.path.relpath(path, root)}:{line}: {name} takes {arity[name]}, shows {len(args)}: {shown}")
print(f"{checked} calls checked against {len(arity)} functions, {bad} wrong")
sys.exit(1 if bad else 0)
