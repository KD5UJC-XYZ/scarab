# SPDX-License-Identifier: Apache-2.0
"""Writes the FN-DSA-512 verifier as textual UPLC (plutigo's parser): OUT/verifier.uplc, the term
lam pk. lam msg. lam sig. True over Data bytestrings, the example wrapper's interface. Every failed
check is an evaluation error. With variants, it writes the test builds of verify.program_core
instead, as OUT/core-VARIANT.uplc (full, pfx, mu, probe, probe-nozero; each returns unit).

    python3 -B -I gen/emit.py OUT [VARIANT ...]
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify  # noqa: E402

out, variants = sys.argv[1], sys.argv[2:]
os.makedirs(out, exist_ok=True)
for v in variants or ["vault"]:
    name = "verifier" if v == "vault" and not variants else "core-" + v
    with open(os.path.join(out, name + ".uplc"), "w", encoding="ascii") as f:
        f.write(verify.program_core(v) + "\n")
