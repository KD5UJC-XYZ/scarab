# SPDX-License-Identifier: Apache-2.0
"""Writes the FN-DSA-512 verifier as textual UPLC (plutigo's parser): OUT/verifier.uplc, the term
lam pk. lam msg. lam sig. True over Data bytestrings, the example wrapper's interface. Every failed
check is an evaluation error.

    python3 -B -I gen/emit.py OUT
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify  # noqa: E402

out = sys.argv[1]
os.makedirs(out, exist_ok=True)
with open(os.path.join(out, "verifier.uplc"), "w", encoding="ascii") as f:
    f.write(verify.program_core("vault") + "\n")
