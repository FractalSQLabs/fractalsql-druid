#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""The MCP server's own memory: repeated calls must not leave anything behind.

A JVM cannot be run under valgrind, so the Java MCP server has no leak check of
its own. This one measures the live heap (the heap after a forced collection)
before and after a fixed number of calls, and fails when the second is larger
than the first by more than the bound. The class histogram, taken at both ends,
names the class that grew when it does.

The calls run against the stand-in Druid, so no cluster is needed: one tool that
answers, one that reaches the engine, one refused for a missing argument and one
that names no tool, so the answer path, the error path and the refusal path all
run in every pass.

usage: mcp_heap_growth.py PATH_TO_SERVER
  FSQL_MCP_HEAP_GROWTH_KB   the bound in KiB (default 512)
  FSQL_MCP_HEAP_CALLS       the calls per pass (default 500)
"""
import json
import os
import re
import shutil
import subprocess
import sys

here = os.path.dirname(os.path.abspath(__file__))
binary = sys.argv[1]
bound_kb = int(os.environ.get("FSQL_MCP_HEAP_GROWTH_KB", "512"))
passes = int(os.environ.get("FSQL_MCP_HEAP_CALLS", "500"))
failures = []

CALLS = [
    ("fractal_version", {}),
    ("fractal_search_explore", {"table_name": "t", "vector_col": "emb", "query": [0.1, 0.2, 0.3]}),
    ("fractal_dimension_dfa", {}),
    ("fractal_no_such_tool", {}),
]


def check(name, cond, detail=""):
    print(("ok   " if cond else "FAIL ") + name + ("" if cond else "  " + str(detail)[:300]))
    if not cond:
        failures.append(name)


def jcmd(pid, what):
    out = subprocess.run(["jcmd", str(pid), what], capture_output=True, text=True)
    return out.stdout


def live_heap(pid):
    """The heap after a full collection: what the server still holds."""
    jcmd(pid, "GC.run")
    out = jcmd(pid, "GC.heap_info")
    total = 0
    for line in out.splitlines():
        m = re.search(r"generation\s+total\s+(\d+)K, used\s+(\d+)K", line)
        if m:
            total += int(m.group(2))
    return total


def histogram(pid):
    counts = {}
    for line in jcmd(pid, "GC.class_histogram").splitlines():
        m = re.match(r"\s*\d+:\s+(\d+)\s+\d+\s+(\S+)", line)
        if m:
            counts[m.group(2)] = int(m.group(1))
    return counts


if not shutil.which("jcmd"):
    print("FAIL jcmd is not available: a JDK, not a JRE, is needed to measure the heap")
    print("\n1 failure(s)")
    sys.exit(1)

mock = subprocess.Popen([sys.executable, "-I", os.path.join(here, "mock_druid.py"), "0"],
                         stdout=subprocess.PIPE, text=True)
port = int(mock.stdout.readline())
env = dict(os.environ, DRUID_URL="http://127.0.0.1:%d" % port)
server = subprocess.Popen([binary], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                           stderr=subprocess.DEVNULL, env=env, text=True)
# The launcher execs the JVM, so the process we started is the one to measure.
pid = server.pid
answered = 0


def rpc(i, method, params=None):
    global answered
    server.stdin.write(json.dumps({"jsonrpc": "2.0", "id": i, "method": method, "params": params or {}}) + "\n")
    server.stdin.flush()
    r = json.loads(server.stdout.readline())
    answered += 1
    return r


try:
    rpc(1, "initialize", {"protocolVersion": "2024-11-05", "capabilities": {},
                           "clientInfo": {"name": "heap", "version": "1"}})
    server.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n")
    server.stdin.flush()

    # A warm-up pass first: the classes a first call loads are not a leak.
    for i in range(20):
        for name, args in CALLS:
            rpc(1000 + i, "tools/call", {"name": name, "arguments": args})
    check("the server answered every call", answered == 20 * len(CALLS) + 1, answered)
    check("the server is still running", server.poll() is None, server.poll())

    before = live_heap(pid)
    before_hist = histogram(pid)
    for i in range(passes):
        for name, args in CALLS:
            rpc(100000 + i, "tools/call", {"name": name, "arguments": args})
    check("the server is still running after the calls", server.poll() is None, server.poll())
    after = live_heap(pid)
    after_hist = histogram(pid)

    growth = after - before
    check("the live heap does not grow by more than %d KiB over %d calls" % (bound_kb, passes * len(CALLS)),
          growth <= bound_kb, "grew %d KiB (%d KiB -> %d KiB)" % (growth, before, after))

    # What grew, when it did: the classes that gained the most instances.
    grew = sorted(((after_hist.get(c, 0) - before_hist.get(c, 0), c) for c in set(before_hist) | set(after_hist)),
                  reverse=True)[:5]
    print("      live heap %d KiB -> %d KiB over %d calls" % (before, after, passes * len(CALLS)))
    print("      the classes that gained the most: " + ", ".join("%s %+d" % (c, n) for n, c in grew if n > 0))
finally:
    server.terminate()
    mock.terminate()

print("\n%d failure(s)" % len(failures))
sys.exit(1 if failures else 0)
