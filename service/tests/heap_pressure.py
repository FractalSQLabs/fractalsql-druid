#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""Requests far beyond a small heap, and several large ones at once: refusals are fine, a dropped connection or a dead or
wedged daemon is not.

usage: heap_pressure.py SOCKET KEYFILE [SECONDS]
Run the daemon with a small heap. Eight threads send requests that need far more memory
than it has, large ones it can only serve in turn, and ordinary ones. Every request must
be answered, and afterwards the daemon must answer, correctly, again.
"""
import sys
import threading
import time

import fsq_client as fc

sock, keyfile = sys.argv[1:3]
seconds = float(sys.argv[3]) if len(sys.argv) > 3 else 25
key = fc.load_key(keyfile)
big = "[" + "1," * (6 * 1024 * 1024) + "1]"
huge = "x" * (48 * 1024 * 1024)
# large, and servable on its own by a heap of 48 MiB
turn = "[" + "1," * (1536 * 1024) + "1]"
outcomes = {"answered": 0, "refused": 0, "dropped": 0}
lock = threading.Lock()
end = time.time() + seconds


def one(*call):
    try:
        c = fc.Client(sock, key, timeout=60)
        try:
            status, _ = c.call(*call)
        finally:
            c.close()
        what = "answered" if status == 0 else "refused"
    except Exception:
        what = "dropped"
    with lock:
        outcomes[what] += 1


def worker(n):
    calls = [("fractal_vector_normalize", big), ("fractal_vector_dims", huge), ("fractal_vector_norm", "[3,4]"),
             ("fractal_vector_add", big, big), ("fractal_dimension_dfa", big[1:-1]), ("fractal_vector_dims", turn),
             ("fractal_vector_norm", "[6,8]")]
    i = n
    while time.time() < end:
        one(*calls[i % len(calls)])
        i += 1


threads = [threading.Thread(target=worker, args=(n,)) for n in range(8)]
for t in threads:
    t.start()
for t in threads:
    t.join()
print("under pressure: %(answered)d answered, %(refused)d refused, %(dropped)d dropped" % outcomes)

failures = 0
for attempt in range(20):
    try:
        c = fc.Client(sock, key, timeout=10)
        status, value = c.call("fractal_vector_norm", "[3,4]")
        c.close()
        if status == 0 and value == 5.0:
            break
    except Exception as e:
        status, value = -1, str(e)
    time.sleep(0.5)
else:
    print("FAIL the daemon does not answer afterwards: %s %s" % (status, value))
    failures += 1
if outcomes["dropped"]:
    print("FAIL %d connection(s) were dropped instead of answered" % outcomes["dropped"])
    failures += 1
if outcomes["answered"] == 0:
    print("FAIL nothing was answered, so the ordinary calls were not served")
    failures += 1
sys.exit(1 if failures else 0)
