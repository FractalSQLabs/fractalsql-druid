#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""The MCP server serving HTTPS with real certificates.

usage: mcp_https_server.py PATH_TO_SERVER

For each form a certificate's private key commonly comes in (RSA and elliptic-curve keys, in their own PEM forms and in
PKCS#8, Ed25519, and a certificate that comes with its issuing chain) the server is started with --https, and a client
that checks the certificate asks it /healthz and sends an authenticated initialize, over TLS 1.2 and 1.3. TLS 1.1 and
plain HTTP get nothing. Peers that send a byte at a time lose their connections when the time for it is up. A key that does not belong to the certificate, an encrypted key and a file with no key stop the
server from starting. Needs the openssl command to make the certificates.
"""
import json
import os
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import warnings

warnings.filterwarnings("ignore", category=DeprecationWarning)   # TLS 1.1 is asked for on purpose
binary = os.path.abspath(sys.argv[1])
locks = os.path.dirname(binary)
failures = []
passed = 0


def check(name, cond, detail=""):
    global passed
    if cond:
        passed += 1
    else:
        print("FAIL " + name + "  " + str(detail)[:300])
        failures.append(name)


def openssl(*args):
    r = subprocess.run(["openssl"] + list(args), capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("openssl %s: %s" % (" ".join(args), r.stderr[-300:]))
    return r.stdout


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def start(cert, key, work, extra=()):
    port = free_port()
    env = dict(os.environ, DRUID_URL="http://127.0.0.1:1", FSQL_MCP_AUTH_TOKEN="tok",
               FSQL_MCP_SCHEMA_LOCK=os.path.join(locks, ".mcp-schema-lock"),
               FSQL_MCP_SAFETY_LOCK=os.path.join(locks, ".mcp-safety-annotations-lock"))
    env.update(extra)
    log = open(os.path.join(work, "server.log"), "w+")
    p = subprocess.Popen([binary, "--https", str(port), "--tls-cert", cert, "--tls-key", key],
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=log, env=env, cwd=work)
    for _ in range(200):
        if p.poll() is not None:
            break
        try:
            socket.create_connection(("127.0.0.1", port), 0.3).close()
            break
        except OSError:
            time.sleep(0.05)
    return p, port, log


def stop(p, log):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(15)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()
    log.seek(0)
    text = log.read()
    log.close()
    return text


def exchange(port, request, trust, version=None):
    """The whole reply, or the error's text."""
    context = ssl.create_default_context(cafile=trust)
    if version is not None:
        context.minimum_version = context.maximum_version = version
    try:
        with socket.create_connection(("127.0.0.1", port), 10) as raw:
            with context.wrap_socket(raw, server_hostname="localhost") as s:
                s.sendall(request)
                data = b""
                while True:
                    chunk = s.recv(65536)
                    if not chunk:
                        break
                    data += chunk
                return data
    except (OSError, ValueError) as e:
        return "error: %s" % e


HEALTH = b"GET /healthz HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
BODY = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}}).encode()
INITIALIZE = (b"POST /mcp HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer tok\r\nContent-Type: application/json\r\n"
              b"Accept: application/json\r\nConnection: close\r\nContent-Length: %d\r\n\r\n" % len(BODY)) + BODY


def serves(name, cert, key, trust, work):
    p, port, log = start(cert, key, work)
    try:
        check(name + ": the server starts", p.poll() is None, p.poll())
        for label, version in (("TLS 1.3", ssl.TLSVersion.TLSv1_3), ("TLS 1.2", ssl.TLSVersion.TLSv1_2)):
            reply = exchange(port, HEALTH, trust, version)
            check("%s: /healthz over %s" % (name, label), isinstance(reply, bytes) and reply.startswith(b"HTTP/1.1 200"), reply[:120])
        reply = exchange(port, INITIALIZE, trust)
        check(name + ": initialize over HTTPS", isinstance(reply, bytes) and b'"protocolVersion"' in reply, reply[:200])
        try:
            old = exchange(port, HEALTH, trust, ssl.TLSVersion.TLSv1_1)
        except Exception as e:   # the client library may refuse to try
            old = "error: %s" % e
        check(name + ": TLS 1.1 gets nothing", isinstance(old, str) or not old.startswith(b"HTTP/"), old[:120])
        try:
            with socket.create_connection(("127.0.0.1", port), 10) as s:
                s.sendall(HEALTH)
                plain = s.recv(4096)
        except OSError:
            plain = b""
        check(name + ": plain HTTP gets no page", not plain.startswith(b"HTTP/"), plain[:80])
        check(name + ": still serving afterwards", p.poll() is None and str(exchange(port, HEALTH, trust)[:12]) == str(b"HTTP/1.1 200"))
    finally:
        text = stop(p, log)
        if failures:
            print("\n".join(text.splitlines()[-5:]))


class Slow:
    """A TLS client whose records are sent when, and as fast as, the caller says."""

    def __init__(self, port, trust):
        context = ssl.create_default_context(cafile=trust)
        self.arrived, self.leaving = ssl.MemoryBIO(), ssl.MemoryBIO()
        self.tls = context.wrap_bio(self.arrived, self.leaving, server_hostname="localhost")
        self.raw = socket.create_connection(("127.0.0.1", port), 10)

    def handshake(self):
        while True:
            try:
                self.tls.do_handshake()
                self.raw.sendall(self.leaving.read())
                return
            except ssl.SSLWantReadError:
                self.raw.sendall(self.leaving.read())
                self.arrived.write(self.raw.recv(65536))

    def record(self, data):
        self.tls.write(data)
        return self.leaving.read()


def slow_peers(cert, key, work):
    """Peers with no token sending a byte a second: in the handshake, in the headers, and after being refused."""
    p, port, log = start(cert, key, work, {"FSQL_MCP_MAX_CONNECTIONS": "3"})
    try:
        handshake = Slow(port, cert)
        headers = Slow(port, cert)
        headers.handshake()
        refused = Slow(port, cert)
        refused.handshake()
        refused.raw.sendall(refused.record(b"POST /mcp HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100000\r\n\r\n"))
        peers = [[handshake.raw, bytes([0x16, 0x03, 0x01, 0x3f, 0x00]) + bytes(200)],
                 [headers.raw, headers.record(b"GET /healthz HTTP/1.1\r\n" + b"X: y\r\n" * 200)],
                 [refused.raw, refused.record(bytes(1000))]]
        time.sleep(0.5)
        check("slow peers: every connection is taken", not str(exchange(port, HEALTH, cert)[:12]) == str(b"HTTP/1.1 200"))
        for second in range(36):
            for peer in peers:
                try:
                    peer[0].sendall(peer[1][second:second + 1])
                except OSError:
                    pass
            time.sleep(1)
        # all three at once can be asked for only if all three were given up
        free = [socket.create_connection(("127.0.0.1", port), 10) for _ in range(2)]
        reply = exchange(port, HEALTH, cert)
        check("slow peers: their connections are closed in time",
              isinstance(reply, bytes) and reply.startswith(b"HTTP/1.1 200"), reply[:120])
        for c in free:
            c.close()
        for peer in peers:
            peer[0].close()
    finally:
        stop(p, log)


def refuses(name, cert, key, work):
    p, port, log = start(cert, key, work)
    try:
        p.wait(20)
    except subprocess.TimeoutExpired:
        pass
    ended = p.poll()
    text = stop(p, log)
    check(name + ": the server does not start", ended is not None and ended != 0, "exit %s: %s" % (ended, text[-200:]))
    check(name + ": it says which file or pair is at fault", "TLS" in text, text[-200:])


def main():
    if not shutil.which("openssl"):
        print("SKIP no openssl to make certificates")
        return 0
    work = tempfile.mkdtemp(prefix="fsql-https-")
    f = lambda n: os.path.join(work, n)
    try:
        san = "subjectAltName=DNS:localhost,IP:127.0.0.1"

        def self_signed(name, key):
            openssl("req", "-x509", "-key", key, "-out", f(name + ".crt"), "-days", "2", "-subj", "/CN=localhost", "-addext", san)
            return f(name + ".crt")

        openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", f("rsa8.key"))
        openssl("rsa", "-in", f("rsa8.key"), "-traditional", "-out", f("rsa1.key"))
        openssl("ecparam", "-name", "prime256v1", "-genkey", "-out", f("ec-sec1.key"))   # with an EC PARAMETERS block first
        openssl("pkcs8", "-topk8", "-nocrypt", "-in", f("ec-sec1.key"), "-out", f("ec8.key"))
        openssl("ecparam", "-name", "secp384r1", "-genkey", "-noout", "-out", f("ec384.key"))
        openssl("genpkey", "-algorithm", "ED25519", "-out", f("ed.key"))
        keys = [("RSA, PKCS#8", "rsa8"), ("RSA, its own form", "rsa1"), ("EC P-256, its own form", "ec-sec1"),
                ("EC P-256, PKCS#8", "ec8"), ("EC P-384, its own form", "ec384"), ("Ed25519", "ed")]
        for label, name in keys:
            cert = self_signed(name, f(name + ".key"))
            serves(label, cert, f(name + ".key"), cert, work)

        # a leaf certificate followed by the certificate that signed it; the client trusts only the authority
        openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", f("ca.key"))
        openssl("req", "-x509", "-key", f("ca.key"), "-out", f("ca.crt"), "-days", "2", "-subj", "/CN=test authority",
                "-addext", "basicConstraints=critical,CA:TRUE")
        openssl("req", "-new", "-key", f("rsa8.key"), "-out", f("leaf.csr"), "-subj", "/CN=localhost")
        with open(f("leaf.ext"), "w") as ext:
            ext.write(san + "\nbasicConstraints=CA:FALSE\n")
        openssl("x509", "-req", "-in", f("leaf.csr"), "-CA", f("ca.crt"), "-CAkey", f("ca.key"), "-CAcreateserial",
                "-out", f("leaf.crt"), "-days", "2", "-extfile", f("leaf.ext"))
        with open(f("chain.crt"), "w") as out:
            out.write(open(f("leaf.crt")).read() + open(f("ca.crt")).read())
        serves("a certificate with its chain", f("chain.crt"), f("rsa8.key"), f("ca.crt"), work)

        slow_peers(f("rsa8.crt"), f("rsa8.key"), work)

        openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", f("other.key"))
        openssl("pkcs8", "-topk8", "-in", f("rsa8.key"), "-passout", "pass:x", "-out", f("locked.key"))
        open(f("empty"), "w").close()
        with open(f("cut.key"), "w") as out:
            lines = open(f("ec-sec1.key")).read().split("-----BEGIN EC PRIVATE KEY-----")[1].split("\n")
            out.write("-----BEGIN EC PRIVATE KEY-----\n" + lines[1] + "\n-----END EC PRIVATE KEY-----\n")
        refuses("another certificate's key", f("rsa8.crt"), f("other.key"), work)
        refuses("a key of another kind", f("rsa8.crt"), f("ec8.key"), work)
        refuses("an encrypted key", f("rsa8.crt"), f("locked.key"), work)
        refuses("a key file with no key", f("rsa8.crt"), f("rsa8.crt"), work)
        refuses("a truncated key", f("ec-sec1.crt"), f("cut.key"), work)
        refuses("an empty certificate file", f("empty"), f("rsa8.key"), work)
        refuses("a key file that is not there", f("rsa8.crt"), f("none.key"), work)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    print("https server: %d checks passed, %d failed" % (passed, len(failures)))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
