#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""A function that is closed to queries is asked of /fractalsql/call instead, against a stand-in Druid.

usage: mcp_closed_functions.py PATH_TO_SERVER

The stand-in refuses the SQL of the guarded functions as the extension does on a cluster with authorization. The server
must then post the function and its arguments to /fractalsql/call with the same login, answer with its result, pass a
refusal there on to the caller, and leave every other failure alone.
"""
import base64
import http.server
import json
import os
import subprocess
import sys
import threading

binary = os.path.abspath(sys.argv[1])
CLOSED = ("fractalsql: %s() is not available in queries on a cluster with authorization. "
          "Call it with POST /fractalsql/call")
seen = []
mode = {"call": "allow"}
failures = []
passed = 0


def check(name, cond, detail=""):
    global passed
    if cond:
        passed += 1
    else:
        print("FAIL " + name + "  " + str(detail)[:400])
        failures.append(name)


class Druid(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, status, doc):
        out = json.dumps(doc).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        seen.append((self.path, body, self.headers.get("Authorization")))
        if self.path == "/fractalsql/call":
            if mode["call"] == "deny":
                self.reply(403, {"error": "this needs CONFIG WRITE on the resource \"fractalsql\""})
            elif mode["call"] == "garbled":
                self.reply(200, ["no result here"])
            else:
                self.reply(200, {"result": 7 if "ledger" in body["function"] else "from-the-endpoint"})
            return
        query = body.get("query", "")
        name = query.split("(")[0].replace("SELECT ", "").upper()
        if "reason" in query or "ledger_flush" in query or "config_set" in query:
            self.reply(500, {"error": "Plan validation failed", "errorMessage": CLOSED % name})
        elif "diversify" in query:
            self.reply(500, {"errorMessage": "some other failure"})
        else:
            self.reply(200, [[1]])


def run(calls):
    stand_in = "http://127.0.0.1:%d" % server.server_port
    env = {k: v for k, v in os.environ.items() if not k.startswith(("DRUID_", "FSQL_MCP_"))}
    env.update(DRUID_URL=stand_in, DRUID_FRACTALSQL_URL=stand_in, DRUID_USER="u", DRUID_PASSWORD="p")
    lines = [{"jsonrpc": "2.0", "id": 0, "method": "initialize",
              "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}}]
    for n, (name, args) in enumerate(calls, 1):
        lines.append({"jsonrpc": "2.0", "id": n, "method": "tools/call", "params": {"name": name, "arguments": args}})
    p = subprocess.run([binary], input="".join(json.dumps(x) + "\n" for x in lines), env=env, capture_output=True,
                       text=True, timeout=60)
    replies = {}
    for line in p.stdout.splitlines():
        r = json.loads(line)
        replies[r.get("id")] = r
    return [replies.get(n, {}).get("result", {}) for n in range(1, len(calls) + 1)]


def calls_to_endpoint():
    return [(b, a) for p, b, a in seen if p == "/fractalsql/call"]


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Druid)
threading.Thread(target=server.serve_forever, daemon=True).start()
login = "Basic " + base64.b64encode(b"u:p").decode()

flush, reason, config = run([("fractal_ledger_flush", {}), ("fractal_reason", {"query": "why"}),
                             ("fractal_config_set", {"key": "reasoning_model", "value": "m"})])
asked = sorted(calls_to_endpoint(), key=lambda c: c[0]["function"])   # calls are served side by side
check("each closed function is asked of the endpoint once",
      [b["function"] for b, a in asked] == ["fractal_config_set", "fractal_ledger_flush", "fractal_reason"], asked)
check("with the same login", all(a == login for b, a in asked), asked)
check("with the arguments of the SQL call",
      len(asked) == 3 and asked[1][0]["args"] == [] and asked[2][0]["args"] == ["why", "{}"]
      and asked[0][0]["args"][:2] == ["reasoning_model", "m"] and len(asked[0][0]["args"]) == 3, asked)
check("a call with a number for an answer succeeds", flush and not flush.get("isError"), flush)
check("the endpoint's text is the answer",
      not reason.get("isError") and "from-the-endpoint" in json.dumps(reason), reason)
check("a session setting goes the same way", config and not config.get("isError"), config)

seen.clear()
mode["call"] = "deny"
refused, = run([("fractal_ledger_flush", {})])
check("a refusal there reaches the caller", refused.get("isError") and "CONFIG WRITE" in json.dumps(refused), refused)
mode["call"] = "garbled"
garbled, = run([("fractal_ledger_flush", {})])
check("a reply with no result is an error", bool(garbled.get("isError")), garbled)

seen.clear()
mode["call"] = "allow"
other, plain = run([("fractal_diversify_enable", {}), ("fractal_version", {})])
check("another failure is passed on, not retried",
      other.get("isError") and "some other failure" in json.dumps(other) and not calls_to_endpoint(), (other, seen))
check("a function that is not closed uses SQL alone", not plain.get("isError") and not calls_to_endpoint(), plain)

server.shutdown()
print("closed functions: %d checks passed, %d failed" % (passed, len(failures)))
sys.exit(1 if failures else 0)
