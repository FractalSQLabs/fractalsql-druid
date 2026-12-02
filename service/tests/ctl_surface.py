#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""The command-line client's contract: argument handling, output and exit statuses.

Usage: ctl_surface.py FSQLCTL SOCKET KEYFILE   (against a running daemon)

Exit statuses: 0 success, 1 failure reported by the daemon or the transport, 2 usage,
3 authentication or a closed connection, 4 unknown function.
"""
import os
import secrets
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor

ctl, sock, key = sys.argv[1:4]
work = tempfile.mkdtemp(prefix="ctl.")


def key_file(name, text, mode=0o600):
    path = os.path.join(work, name)
    with open(path, "w") as f:
        f.write(text)
    os.chmod(path, mode)
    return path


good = open(key).read()
other = key_file("other.key", secrets.token_hex(32) + "\n")
odd = key_file("odd.key", "abc\n")
wide = key_file("wide.key", good, 0o644)
spaced = key_file("spaced.key", " ".join(good.strip()) + "\r\n")

base = ["-s", sock, "-k", key]
cases = []   # (name, argv, exit status, text in standard output, text in standard error, environment)


def case(name, argv, status, out="", err="", env=None):
    cases.append((name, argv, status, out, err, env or {}))


def call(name, argv, status, out="", err="", env=None):
    case(name, base + ["call"] + argv, status, out, err, env)


case("ping", base + ["ping"], 0, "pong: protocol 2\n")
case("check", base + ["check"], 0, "ping: ok (protocol 2)\n")
case("socket and key from the environment", ["ping"], 0, "pong", env={"FSQLCTL_SOCKET": sock, "FSQLCTL_KEY": key})
case("options after the command", ["ping", "-s", sock, "-k", key], 0, "pong")
case("options joined to their values", ["-s" + sock, "-k" + key, "ping"], 0, "pong")
case("help", ["-h"], 0, "usage: fsqlctl")
case("no command", base, 2, err="usage: fsqlctl")
case("unknown option", ["-x", "ping"], 2, err="invalid option -- 'x'")
case("option without a value", ["ping", "-s"], 2, err="requires an argument -- 's'")
case("unknown command", base + ["frob"], 2, err="unknown command frob")
case("call without a name", base + ["call"], 2, err="call needs a function name")
case("cancel without an id", base + ["cancel"], 2, err="cancel needs a handle id")
case("another key", ["-s", sock, "-k", other, "ping"], 3, err="closed the connection")
case("a key that is not hex pairs", ["-s", sock, "-k", odd, "ping"], 1, err="cannot read a hex key")
case("a key file others can read", ["-s", sock, "-k", wide, "check"], 0, "ping: ok", "readable by group or others (mode 644)")
case("a key with spaces in it", ["-s", sock, "-k", spaced, "ping"], 0, "pong")
case("a missing key file", ["-s", sock, "-k", work + "/none", "check"], 1, err="No such file or directory")
case("no daemon at the socket", ["-s", work + "/none.sock", "-k", key, "ping"], 1, err="cannot reach fractalsqld at")
case("a socket path that is too long", ["-s", work + "/" + "x" * 120, "-k", key, "ping"], 1, err="socket path is too long")
call("unknown function", ["no_such_function"], 4, err="unknown function no_such_function")
call("too many arguments", ["fractal_version"] + ["x"] * 65, 2, err="at most 64 arguments")
call("a text result", ["fractal_edition"], 0, "\n")
call("an integer result", ["fractal_vector_dims", "[1,2,3]"], 0, "3\n")
call("a real result as C prints it", ["fractal_vector_norm", "[1,1]"], 0, "1.4142135623730951\n")
call("a typed string", ["fractal_vector_dims", "s:[1,2]"], 0, "2\n")
call("an argument the daemon refuses", ["fractal_vector_dims", "[1]", "[2]"], 1, err="failed:")
call("non-ASCII text in a C locale", ["fractal_config_set", "think", "s:\u00e9", "i:1"], 0, env={"LC_ALL": "C", "LANG": "C"})
for text in ("abc", "", "5 ", "0x10", "1.5", "9223372036854775808"):
    call("integer " + repr(text), ["fractal_t2s_config", "i:" + text], 2, err="integer argument is not a valid integer")
for text in (" 5", "+5", "-9223372036854775808"):
    call("integer " + repr(text), ["fractal_t2s_config", "i:" + text], 0, "max_attempts")
for text in ("", "1d", "2 ", "e5", "1e999", "1e-400", "0x"):
    call("real " + repr(text), ["fractal_vector_norm", "r:" + text], 2, err="real argument is not a valid number")
case("cancel of an unknown handle", base + ["cancel", "999999"], 1, err="cancel failed:")
case("cancel of a word", base + ["cancel", "abc"], 2, err="is not a valid handle id")


def run(item):
    name, argv, status, out, err, extra = item
    env = {k: v for k, v in os.environ.items() if not k.startswith("FSQLCTL_S") and k != "FSQLCTL_KEY"}
    env.update(extra)
    p = subprocess.run([ctl] + argv, capture_output=True, env=env, timeout=120)
    shown_out, shown_err = p.stdout.decode("utf-8", "replace"), p.stderr.decode("utf-8", "replace")
    if p.returncode != status or out not in shown_out or err not in shown_err:
        return f"{name}: exit {p.returncode} (expected {status}), out {shown_out[:120]!r}, err {shown_err[:200]!r}"
    return None


with ThreadPoolExecutor(max_workers=3) as pool:
    failures = [f for f in pool.map(run, cases) if f]
for f in failures:
    print(f)
print(f"{len(cases) - len(failures)} of {len(cases)} cases as expected")
sys.exit(1 if failures else 0)
