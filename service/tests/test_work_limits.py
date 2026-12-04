#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""service/tests/test_work_limits.py: the host's work limits, and what they do.

usage: test_work_limits.py SOCKET KEYFILE EXPECTATION [CALL]

EXPECTATION is "refused" or "accepted". A call is refused when the work it
would do is past the limit that is in force; it is accepted otherwise.
CALL is "search" (the default) or "fingerprint".

The limit in force is the engine's default unless the daemon was started with
FRACTALSQL_SEARCH_WORK_LIMIT (and its siblings) in its environment, because
the limits are process-wide and are read once, at start-up.
"""
import sys

import fsq_client as fc

CORPUS = "0.1,0.2,0.3,0.4"
QUERY = "0.1,0.2,0.3,0.4"
PARAMS = '{"iterations":50,"population_size":30}'

# A fingerprint of 4096 dimensions at 70000 bits costs 286720000 units, which
# is past the 2^28 the default allows.
FP_VECTOR = ",".join(["0.5"] * 4096)
FP_BITS = 70000


def main():
    if len(sys.argv) not in (4, 5):
        print(__doc__)
        return 2
    sock, keyfile, want = sys.argv[1], sys.argv[2], sys.argv[3]
    call = sys.argv[4] if len(sys.argv) == 5 else "search"
    if want not in ("refused", "accepted"):
        print("the expectation must be refused or accepted")
        return 2
    if call not in ("search", "fingerprint"):
        print("the call must be search or fingerprint")
        return 2
    key = fc.load_key(keyfile)
    c = fc.Client(sock, key, timeout=120)
    try:
        if call == "fingerprint":
            st, v = c.call("fractal_state_fingerprint", FP_VECTOR.encode(), FP_BITS, 0.0)
        else:
            st, v = c.call("fractal_sfs_converge", CORPUS, QUERY, 3, PARAMS)
    finally:
        c.close()
    refused = st != 0
    print("the %s was %s: %s" % (call, "refused" if refused else "accepted", (v or "")[:200]))
    if want == "refused":
        if refused:
            return 0
        print("the %s was accepted but the limit in force should have refused it" % call)
        return 1
    if not refused:
        return 0
    print("the %s was refused but the limit in force should have allowed it" % call)
    return 1


if __name__ == "__main__":
    sys.exit(main())
