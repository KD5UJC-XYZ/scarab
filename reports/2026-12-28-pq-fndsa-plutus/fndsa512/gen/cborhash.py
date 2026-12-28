# SPDX-License-Identifier: Apache-2.0
"""For each NAME given, reads OUT/NAME.flat.hex and writes OUT/NAME.cbor.hex (the flat bytes as a CBOR
byte string, the form a witness set or a reference script holds) and OUT/NAME.hash (the Plutus V3 script
hash, blake2b-224 of 0x03 followed by the CBOR form); prints the sizes and the hash.

    python3 -B -I gen/cborhash.py OUT NAME...
"""
import hashlib
import os
import sys

out = sys.argv[1]
for name in sys.argv[2:]:
    with open(os.path.join(out, name + ".flat.hex"), encoding="ascii") as f:
        flat = bytes.fromhex("".join(f.read().split()))
    n = len(flat)
    head = bytes([0x59]) + n.to_bytes(2, "big") if n < 65536 else bytes([0x5A]) + n.to_bytes(4, "big")
    cb = head + flat
    h = hashlib.blake2b(b"\x03" + cb, digest_size=28).hexdigest()
    with open(os.path.join(out, name + ".cbor.hex"), "w", encoding="ascii") as f:
        f.write(cb.hex() + "\n")
    with open(os.path.join(out, name + ".hash"), "w", encoding="ascii") as f:
        f.write(h + "\n")
    print("%s: %d B flat, %d B as CBOR, script hash %s" % (name, n, len(cb), h))
