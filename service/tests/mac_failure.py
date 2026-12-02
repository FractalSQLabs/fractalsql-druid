#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""A forged frame is refused and a genuine one answered.

usage: mac_failure.py SOCKET KEYFILE PAYLOAD_LEN
A frame carrying an all-zero tag is refused at two payload sizes, PAYLOAD_LEN and one byte more, and the same frames
with their real tags are answered.
"""
import sys

import fsq_client as fc

sock, keyfile, plen = sys.argv[1], sys.argv[2], int(sys.argv[3])
key = fc.load_key(keyfile)
failures = []


def check(name, cond, detail=""):
    print(("ok   " if cond else "FAIL ") + name + ("" if cond else "  " + str(detail)))
    if not cond:
        failures.append(name)


def refused(bad_tag, size):
    c = fc.Client(sock, key, timeout=5)
    try:
        c.request(fc.OP_PING, b"x" * size, bad_tag=bad_tag)
        return False
    except (ConnectionError, OSError):
        return True
    finally:
        c.close()


check("a forged (all-zero tag) frame is refused", refused(True, plen))
check("a genuine frame of that size is answered", not refused(False, plen))
check("a forged frame of another size is refused", refused(True, plen + 1))
check("a genuine frame of another size is answered", not refused(False, plen + 1))
sys.exit(1 if failures else 0)
