#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""The MCP server against a Druid whose operator has set auto_execute to off (mock_druid.py, mode execoff).

A request to run model-written SQL must come back as an error that carries the node's refusal, even when this server
allows auto_execute; a request that only asks for the SQL must still succeed.

usage: mcp_auto_execute_off.py PATH_TO_SERVER
"""
import json
import os
import subprocess
import sys
import urllib.request

here = os.path.dirname(os.path.abspath(__file__))
binary = sys.argv[1]
failures = []


def check(name, cond, detail=""):
    print(("ok   " if cond else "FAIL ") + name + ("" if cond else "  " + str(detail)[:300]))
    if not cond:
        failures.append(name)


mock = subprocess.Popen([sys.executable, "-I", os.path.join(here, "mock_druid.py"), "0"], stdout=subprocess.PIPE, text=True)
url = "http://127.0.0.1:%d" % int(mock.stdout.readline())
urllib.request.urlopen(url + "/_mode/execoff", timeout=5).read()

env = dict(os.environ, DRUID_URL=url, FSQL_MCP_ALLOW_AUTO_EXECUTE="true")
env.pop("DRUID_FRACTALSQL_URL", None)
p = subprocess.Popen([binary], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=env, text=True)


def rpc(i, method, params=None):
    p.stdin.write(json.dumps({"jsonrpc": "2.0", "id": i, "method": method, "params": params or {}}) + "\n")
    p.stdin.flush()
    return json.loads(p.stdout.readline())


try:
    rpc(0, "initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}})
    n = 0
    for tool in ("fractal_sql_agent", "fractal_agent_data_analyst"):
        n += 1
        reply = rpc(n, "tools/call", {"name": tool, "arguments": {"question": "count the rows", "auto_execute": True}})
        result, text = reply.get("result", {}), json.dumps(reply)
        check(tool + ": a request to run is an error", result.get("isError") is True or "error" in reply, text)
        check(tool + ": the error carries the node's refusal", "execution is disabled" in text, text)
        n += 1
        reply = rpc(n, "tools/call", {"name": tool, "arguments": {"question": "count the rows", "auto_execute": False}})
        result, text = reply.get("result", {}), json.dumps(reply)
        check(tool + ": without execution the SQL comes back",
              result.get("isError") is not True and "error" not in reply and "SELECT 1" in text, text)
finally:
    p.stdin.close()
    p.wait(timeout=20)
    mock.kill()
print("%d failure(s)" % len(failures))
sys.exit(1 if failures else 0)
