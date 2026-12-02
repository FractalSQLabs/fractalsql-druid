#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""What the MCP server owes a caller it has not admitted, and one admitted caller owes nothing to another.

usage: mcp_audit_access.py MCP_BINARY
  a request with no valid token is answered from its headers, so it cannot hold a connection by sending its body slowly;
  a cancel reaches only the requests of the credential that sends it, even when two clients use one request id;
  a resource is read only by a credential allowed the tool that reads the same.
"""
import hashlib
import http.server
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time

binary = os.path.abspath(sys.argv[1])
work = tempfile.mkdtemp(prefix="mcp-audit-access.")
failures = []
release = threading.Event()
asked = threading.Event()


def check(name, cond, detail=""):
    print(("ok   " if cond else "FAIL ") + name + ("" if cond else "  " + str(detail)[:300]))
    if not cond:
        failures.append(name)


class Druid(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        if "fractal_edition" in body.lower():
            asked.set()
            release.wait(20)
        out = b'[["held"]]'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)


druid = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Druid)
threading.Thread(target=druid.serve_forever, daemon=True).start()
policy = os.path.join(work, "policy.json")
with open(policy, "w") as f:
    json.dump({"tokens": [
        {"name": "one", "sha256": hashlib.sha256(b"token-one").hexdigest(), "tools": "*"},
        {"name": "two", "sha256": hashlib.sha256(b"token-two").hexdigest(), "tools": "*"},
        {"name": "narrow", "sha256": hashlib.sha256(b"token-narrow").hexdigest(), "tools": ["fractal_version"]}]}, f)
s = socket.socket()
s.bind(("127.0.0.1", 0))
port = s.getsockname()[1]
s.close()
env = {k: v for k, v in os.environ.items() if not k.startswith(("DRUID_", "FSQL_MCP_"))}
env.update(DRUID_URL="http://127.0.0.1:%d" % druid.server_port, FSQL_MCP_TOKEN_POLICY_FILE=policy,
           FSQL_MCP_AUTH_TOKEN="token-fixed", FSQL_MCP_MAX_CONNECTIONS="2")
log = open(os.path.join(work, "server.log"), "w")
server = subprocess.Popen([binary, "--http", str(port)], env=env, cwd=work, stdin=subprocess.DEVNULL, stdout=log, stderr=log)


def read(sock):
    data = b""
    try:
        while True:
            chunk = sock.recv(65536)
            if not chunk:
                break
            data += chunk
    except OSError:
        pass
    return data


def open_request(head, timeout=15):
    c = socket.create_connection(("127.0.0.1", port), timeout)
    c.sendall(head.encode())
    return c


def post(token, message, headers=()):
    body = json.dumps(message).encode()
    head = "POST /mcp HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer %s\r\n%sContent-Length: %d\r\n\r\n" % (
        token, "".join("%s: %s\r\n" % h for h in headers), len(body))
    c = socket.create_connection(("127.0.0.1", port), 30)
    c.sendall(head.encode() + body)
    raw = read(c)
    c.close()
    top, _, rest = raw.partition(b"\r\n\r\n")
    hdrs = dict((k.strip().lower(), v.strip()) for k, _, v in (x.partition(":") for x in top.decode().split("\r\n")[1:]))
    return (int(top.split()[1]) if top else 0), hdrs, rest.decode()


def session(token):
    status, hdrs, text = post(token, {"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": {
        "protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "a", "version": "1"}}})
    return [("Mcp-Session-Id", hdrs.get("mcp-session-id", ""))]


try:
    for _ in range(100):
        try:
            socket.create_connection(("127.0.0.1", port), 0.3).close()
            break
        except OSError:
            time.sleep(0.05)
    time.sleep(0.5)
    for name, auth, status in (("no token", "", b" 401 "), ("a wrong token", "Authorization: Bearer nonsense\r\n", b" 401 "),
                               ("a foreign origin", "Authorization: Bearer token-one\r\nOrigin: http://example.com\r\n", b" 403 ")):
        held = [open_request("POST /mcp HTTP/1.1\r\nHost: x\r\n%sContent-Length: 33554432\r\n\r\n" % auth) for _ in range(2)]
        answers = [read(c) for c in held]   # no byte of any body is sent
        check("%s: answered from the headers" % name, all(status in a[:20] for a in answers), answers)
        for c in held:
            c.close()
        time.sleep(0.3)
        c = open_request("GET /healthz HTTP/1.1\r\nHost: x\r\n\r\n")
        reply = read(c)
        check("%s: the connections are free again" % name, b" 200 " in reply[:20], reply[:60])
        c.close()

    one, two = session("token-one"), session("token-two")
    narrow = session("token-narrow")
    listed = json.loads(post("token-narrow", {"jsonrpc": "2.0", "id": 1, "method": "resources/list"}, narrow)[2])
    uris = [r["uri"] for r in listed["result"]["resources"]]
    check("the resources are listed", len(uris) >= 6, uris)
    for number, uri in enumerate(uris, 10):
        text = post("token-narrow", {"jsonrpc": "2.0", "id": number, "method": "resources/read",
                                     "params": {"uri": uri}}, narrow)[2]
        if uri == "fractalsql://agents":
            check("a resource that holds nothing from the cluster is still read",
                  "allowlist" not in text and "contents" in text, text)
        else:
            check("a credential without the tool cannot read %s" % uri, "allowlist" in text, text)
    status, _, text = post("token-one", {"jsonrpc": "2.0", "id": 3, "method": "resources/read",
                                         "params": {"uri": "fractalsql://config"}}, one)
    check("a credential with the tool reads it", "contents" in text, text)

    for sender, headers, cancelled in (("another credential", ("token-two", two), False), ("its own credential", ("token-one", one), True)):
        release.clear()
        asked.clear()
        got = {}
        call = threading.Thread(target=lambda: got.update(r=post("token-one", {
            "jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "fractal_version", "arguments": {}}}, one)))
        call.start()
        check("the call reaches the stand-in", asked.wait(15))
        post(headers[0], {"jsonrpc": "2.0", "method": "notifications/cancelled", "params": {"requestId": 7}}, headers[1])
        release.set()
        call.join(30)
        text = got.get("r", (0, {}, ""))[2]
        check("a cancel from %s %s the call" % (sender, "stops" if cancelled else "leaves"),
              ("cancelled" in text) == cancelled and text != "", text)
finally:
    release.set()
    server.terminate()
    server.wait(10)
    druid.shutdown()
print("mcp audit access: %d failure(s)" % len(failures))
sys.exit(1 if failures else 0)
