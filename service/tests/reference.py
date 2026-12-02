#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""The daemon's answers to deterministic calls, compared with the recorded ones.

usage: reference.py SOCKET KEYFILE ANSWERS [--record]

Every call here is pure and seeded, so its answer is the same bytes on every run and
every platform. A difference is a change of behaviour: if it is intended, record the
answers again and review the diff of ANSWERS.
"""
import json
import math
import random
import sys

import fsq_client as fc

sock, keyfile, answers = sys.argv[1:4]
record = "--record" in sys.argv[4:]
key = fc.load_key(keyfile)

rnd = random.Random(11)
walk = [0.0]
for _ in range(255):
    walk.append(walk[-1] + rnd.gauss(0, 1))
SERIES = ",".join("%.4f" % x for x in walk)
SIN = ",".join("%.4f" % math.sin(i * 0.4) for i in range(128))
STEP = ",".join("%.1f" % (0.0 if i < 60 else 5.0) for i in range(120))
PTS = ",".join("%.3f" % rnd.random() for _ in range(2 * 60))
PTS3 = ",".join("%.3f" % rnd.random() for _ in range(3 * 40))
BYTES = ",".join(str((i * 37 + (i // 8) % 3) % 256) for i in range(96))
V4, W4 = "[1,2,3,4]", "[4,3,2,1]"
R7 = "[%s]" % ",".join("%.6f" % rnd.uniform(-3, 3) for _ in range(97))
S7 = "[%s]" % ",".join("%.6f" % rnd.uniform(-3, 3) for _ in range(97))
MU = "0.10,0.12,0.08,0.15,0.11,0.09"
COV = ",".join("%.4f" % (0.04 if i == j else 0.005) for i in range(6) for j in range(6))
CORPUS = "[[1,2,3,4],[4,3,2,1],[1,1,1,1],[2,2,2,2],[9,8,7,6],[0.5,-0.25,0.125,3]]"

CALLS = [("fractal_edition",), ("fractal_config_keys",)]
for a, b in ((V4, W4), (R7, S7), ("[0,0,0]", "[1,0,0]"), ("[1e308,1e308]", "[1e308,-1e308]"), ("[1e-320,1]", "[1,1e-320]"),
             ("[0.1,0.2,0.3]", "[0.3,0.2,0.1]"), ("[1,2]", "[1,2,3]")):
    for fn in ("add", "sub", "l2_distance", "l2_squared", "cosine_distance", "cosine_similarity", "negative_inner_product"):
        CALLS.append(("fractal_vector_" + fn, a, b))
    for p in (0.5, 1.0, 2.0, 3.0):
        CALLS.append(("fractal_vector_lp_distance", a, b, p))
for v in (V4, R7, "[3,4]", "[0,0,0]", "[1e308,1e308]", "[nan]", "[1,2", "", "1,2,3", "[-0.0,0.0]"):
    for fn in ("dims", "norm", "normalize", "to_json", "to_float8_array", "quantize_int8", "quantize_binary"):
        CALLS.append(("fractal_vector_" + fn, v))
    CALLS.append(("fractal_vector_scale", v, 1.0 / 3.0))
    CALLS.append(("fractal_vector_from_text", v))
CALLS += [("fractal_vector_from_float8_array", "1.5,2.5,3.5"), ("fractal_vector_from_float8_array", "{1.5,2.5}")]
for s in (SERIES, SIN, STEP, "1,2", ""):
    CALLS += [("fractal_dimension_dfa", s), ("fractal_dimension_drift", s, 32), ("fractal_periodogram", s, 4),
              ("fractal_spectrogram_entropy", s), ("fractal_spectrogram_entropy", s, 32, 16),
              ("fractal_change_point_detect", s, 10, 1.0, 5)]
CALLS += [("fractal_dimension_boxcount", PTS, 2), ("fractal_dimension_boxcount", PTS3, 3),
          ("fractal_state_fingerprint", V4, 64, 0), ("fractal_state_fingerprint", R7, 256, 42),
          ("fractal_cycle_detect", BYTES, 8, 4), ("fractal_cycle_detect", BYTES, 8, 0),
          ("fractal_tda_persistence_diagram", PTS, 2, 1, 1.0, 10), ("fractal_tda_persistence_diagram", PTS3, 3, 1, 2.0, 10),
          ("fractal_vascular_network", "0,0;1,0;1,1;0,1", "0,1;1,2;2,3;3,0", "1,1,1,1"),
          ("fractal_vascular_network", "0,0,0;1,0,0;1,1,0;0,1,1", "0,1;1,2;2,3", "1,1.2,0.9"),
          ("fractal_cortical_folding", "0,0,0;1,0,0;0,1,0;0,0,1", "0,1,2;0,1,3;0,2,3;1,2,3"),
          ("fractal_nerve_plexus_metric", "0,0;1,0;1,1;0,1;2,2", 2, "0,1;1,2;2,3;3,0;2,4"),
          ("fractal_morphological_complexity", PTS, 2), ("fractal_morphological_complexity", PTS3, 3)]
for prm in ('{"seed":5,"use_obl":true,"diffusion_mode":"levy"}', '{"seed":5,"use_obl":false,"diffusion_mode":"gaussian"}',
            '{"seed":18446744073709551615}', '{"diffusion_mode":"x"}'):
    CALLS += [("fractal_optimize_portfolio", MU, COV, 3, prm),
              ("fractal_optimize_subset", "5,4,3,2,1,6", "1,1,1,1,1,1", 3, prm)]
CALLS += [("fractal_optimize_subset", "5,4,3,2,1,6", "1,1,1,1,1,1", 3,
           '{"seed":3,"prev_weights":[0.2,0.2,0.2,0.1,0.1,0.2],"turnover_penalty":0.5}')]
for prm in ('{"seed":4}', '{"iterations":20,"population_size":16,"diffusion_factor":2,"walk":0.5,"seed":4}',
            '{"debug":true,"seed":9}'):
    CALLS += [("fractal_sfs_converge", CORPUS, V4, 3, prm), ("fractal_search_explore", CORPUS, V4, prm)]
CALLS += [("fractal_search", CORPUS, V4, 2, "{}")]
for sql in ("SELECT 1", "WITH x AS (SELECT 1) SELECT * FROM x", "DROP TABLE x", "INSERT INTO t VALUES (1)",
            "SELECT 1; SELECT 2", "SELECT /*! SLEEP(1) */ 1", "SELECT 1 INTO OUTFILE '/tmp/x'", "SELECT SLEEP(1)", ""):
    CALLS.append(("fractal_t2s_check_allowlist", sql))


def answer(call):
    c = fc.Client(sock, key, timeout=60)
    try:
        status, value = c.call(*call)
    finally:
        c.close()
    # repr keeps every bit of a REAL, and NaN comparable
    return [status, repr(value)]


got = [[call[0], answer(call)] for call in CALLS]
if record:
    with open(answers, "w", encoding="ascii") as f:
        f.write("[\n" + ",\n".join(json.dumps(g) for g in got) + "\n]\n")
    print("recorded %d answers" % len(got))
    sys.exit(0)
with open(answers, encoding="ascii") as f:
    want = json.load(f)
failures = 0
if [w[0] for w in want] != [g[0] for g in got]:
    print("FAIL the calls differ from the ones recorded (%d recorded, %d made)" % (len(want), len(got)))
    failures += 1
for i, (w, g) in enumerate(zip(want, got)):
    if w != g:
        failures += 1
        print("FAIL call %d %s: recorded %s, got %s" % (i, g[0], str(w[1])[:200], str(g[1])[:200]))
print("%d calls, %d difference(s)" % (len(got), failures))
sys.exit(1 if failures else 0)
