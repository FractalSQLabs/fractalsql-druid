#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""service/tests/test_work_limits.py: the host's work limits, and what they do.

usage: test_work_limits.py SOCKET KEYFILE EXPECTATION

EXPECTATION is "refused" or "accepted". A search is refused when the work it
would do is past the limit that is in force; it is accepted otherwise. The
limit in force is the engine's default unless the daemon was started with
FRACTALSQL_SEARCH_WORK_LIMIT (and its siblings) in its environment, because
the limits are process-wide and are read once, at start-up.
"""
import sys

import fsq_client as fc

CORPUS = "0.1,0.2,0.3,0.4"
QUERY = "0.1,0.2,0.3,0.4"
PARAMS = '{"iterations":50,"population_size":30}'


def main():
    if len(sys.argv) != 4:
        print(__doc__)
        return 2
    sock, keyfile, want = sys.argv[1], sys.argv[2], sys.argv[3]
    if want not in ("refused", "accepted"):
        print("the expectation must be refused or accepted")
        return 2
    key = fc.load_key(keyfile)
    c = fc.Client(sock, key, timeout=20)
    try:
        st, v = c.call("fractal_sfs_converge", CORPUS, QUERY, 3, PARAMS)
    finally:
        c.close()
    refused = st != 0
    print("the search was %s: %s" % ("refused" if refused else "accepted", (v or "")[:200]))
    if want == "refused":
        if refused:
            return 0
        print("the search was accepted but a lowered limit should have refused it")
        return 1
    if not refused:
        return 0
    print("the search was refused but the default limit should have allowed it")
    return 1


if __name__ == "__main__":
    sys.exit(main())
