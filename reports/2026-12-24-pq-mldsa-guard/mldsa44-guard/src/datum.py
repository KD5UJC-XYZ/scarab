"""Off-chain helper: the prototype vault's datum for an ML-DSA-44 public key.

    python3 -I datum.py PK_HEX_OR_FILE [--json]

pk is the raw FIPS 204 encoding (1,312 bytes, ρ ‖ t1). tr = SHAKE256(pk, 64) (FIPS 204 Algorithm 8, line 6; the same
value the signer derives in Algorithm 7). The datum is Plutus Data Constr 0 [B pk, B tr], CBOR as Plutus encodes
Data: tag 121, the fields as an indefinite array, byte strings over 64 bytes as indefinite strings of 64-byte chunks. Prints tr, the
datum's CBOR and its size, and blake2b-256 of the CBOR (the datum hash). Standard library only.
"""
import hashlib
import json
import os
import sys


def cbor_head(major, n):
    if n < 24:
        return bytes([major << 5 | n])
    for ai, width in ((24, 1), (25, 2), (26, 4), (27, 8)):
        if n < 1 << (8 * width):
            return bytes([major << 5 | ai]) + n.to_bytes(width, "big")
    raise ValueError(n)


def data_bytes(b):
    if len(b) <= 64:
        return cbor_head(2, len(b)) + b
    out = b"\x5f"
    for i in range(0, len(b), 64):
        out += cbor_head(2, len(b[i:i + 64])) + b[i:i + 64]
    return out + b"\xff"


def datum_for(pk):
    if len(pk) != 1312:
        raise ValueError("an ML-DSA-44 public key is 1,312 bytes, got %d" % len(pk))
    tr = hashlib.shake_256(pk).digest(64)
    cbor = b"\xd8\x79\x9f" + data_bytes(pk) + data_bytes(tr) + b"\xff"
    return tr, cbor


def main():
    arg = sys.argv[1]
    text = open(arg).read() if os.path.exists(arg) else arg
    pk = bytes.fromhex("".join(text.split()))
    tr, cbor = datum_for(pk)
    out = {"tr": tr.hex(), "datum_cbor": cbor.hex(), "datum_bytes": len(cbor),
           "datum_hash": hashlib.blake2b(cbor, digest_size=32).hexdigest()}
    if "--json" in sys.argv:
        print(json.dumps(out))
    else:
        for k, v in out.items():
            print("%s\t%s" % (k, v))


if __name__ == "__main__":
    main()
