"""The vault: the challenge's example wrapper applied to a verifier, as one flat program [wrapper verifier].

    python3 -B vault.py WRAPPER.flat.hex VERIFIER.flat.hex OUT.flat.hex

Writes OUT.flat.hex and OUT.cbor.hex (the flat bytes as a CBOR byte string, the form a witness set or a reference script
holds) and prints the sizes and the script hash, blake2b-224 of 0x03 followed by the CBOR form. Uses
maxalexweber1-try15-20261215's unflat/reflat (../tools/try15, unchanged).
"""
import hashlib
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "tools", "try15"))
import reflat  # noqa: E402
import unflat  # noqa: E402


def cbor_bytes(b):
    n = len(b)
    if n < 24:
        return bytes([0x40 | n]) + b
    for ai, width in ((24, 1), (25, 2), (26, 4)):
        if n < 1 << (8 * width):
            return bytes([0x40 | ai]) + n.to_bytes(width, "big") + b
    raise ValueError(n)


def main():
    wrapper, verifier, out = sys.argv[1:4]
    wv, wt = unflat.decode(open(wrapper).read())
    _, vt = unflat.decode(open(verifier).read())
    flat = bytes.fromhex(reflat.encode(wv, ("app", wt, vt)))
    cb = cbor_bytes(flat)
    open(out, "w").write(flat.hex() + "\n")
    open(out[: -len(".flat.hex")] + ".cbor.hex" if out.endswith(".flat.hex") else out + ".cbor.hex", "w").write(cb.hex() + "\n")
    h = hashlib.blake2b(b"\x03" + cb, digest_size=28).hexdigest()
    print("vault %d B flat, %d B as CBOR, script hash %s" % (len(flat), len(cb), h))


if __name__ == "__main__":
    unflat.run_deep(main)
