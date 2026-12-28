# SPDX-License-Identifier: Apache-2.0
"""The two public vault spends' key, message and signature, derived from transactions/: the key is the
inline datum of the lock transaction's vault outputs; the signature is the spend's redeemer; the message is
the example wrapper's, blake2b_256 of the serialised Data list [ownRef, outputs], each output in its Plutus V3
TxOut form. The Python model then verifies each signature and gives its HashToPoint block count.

    python3 -B -I gen/spends.py TRANSACTIONS OUT.tsv        (the columns of cases/public-spends.tsv)
"""
import hashlib
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "ref"))
import fndsa_ref as F  # noqa: E402


def _arg(b, i, ai):
    if ai < 24:
        return ai, i
    n = {24: 1, 25: 2, 26: 4, 27: 8}[ai]
    return int.from_bytes(b[i:i + n], "big"), i + n


def _bytes(b, i, ai):
    if ai != 31:
        n, i = _arg(b, i, ai)
        return b[i:i + n], i + n
    acc = b""
    while b[i] != 0xFF:
        n, j = _arg(b, i + 1, b[i] & 31)
        acc, i = acc + b[j:j + n], j + n
    return acc, i + 1


def cbor(b, i=0):
    """CBOR to Python: ints, bytes, lists; maps as dicts (lists of pairs when a key is a list); tags as
    ("tag", t, value)."""
    mt, ai = b[i] >> 5, b[i] & 31
    i += 1
    if mt in (2, 3):
        return _bytes(b, i, ai)
    if mt in (4, 5):
        out, n = [], None
        if ai != 31:
            n, i = _arg(b, i, ai)
        while (b[i] != 0xFF) if n is None else (len(out) < n):
            k, i = cbor(b, i)
            if mt == 5:
                v, i = cbor(b, i)
                k = (k, v)
            out.append(k)
        i += 1 if n is None else 0
        if mt == 4:
            return out, i
        try:
            return dict(out), i
        except TypeError:
            return out, i
    if mt == 6:
        t, i = _arg(b, i, ai)
        v, i = cbor(b, i)
        return ("tag", t, v), i
    if mt == 0:
        return _arg(b, i, ai)
    if mt == 1:
        n, i = _arg(b, i, ai)
        return -1 - n, i
    raise ValueError(mt)


def _head(mt, n):
    if n < 24:
        return bytes([mt << 5 | n])
    for ai, w in ((24, 1), (25, 2), (26, 4), (27, 8)):
        if n < 1 << (8 * w):
            return bytes([mt << 5 | ai]) + n.to_bytes(w, "big")
    raise ValueError(n)


def data(d):
    """Plutus Data as serialiseData writes it: ("c", alt, fields) | ("m", pairs) | ("l", items) | int | bytes."""
    if isinstance(d, int):
        assert -(1 << 64) <= d < 1 << 64
        return _head(0, d) if d >= 0 else _head(1, -1 - d)
    if isinstance(d, bytes):
        if len(d) <= 64:
            return _head(2, len(d)) + d
        return b"\x5f" + b"".join(_head(2, len(d[k:k + 64])) + d[k:k + 64] for k in range(0, len(d), 64)) + b"\xff"
    kind = d[0]
    items = lambda xs: b"\x80" if not xs else b"\x9f" + b"".join(data(x) for x in xs) + b"\xff"
    if kind == "l":
        return items(d[1])
    if kind == "m":
        return _head(5, len(d[1])) + b"".join(data(k) + data(v) for k, v in d[1])
    assert kind == "c" and d[1] < 7
    return _head(6, 121 + d[1]) + items(d[2])


C = lambda alt, *fields: ("c", alt, list(fields))


def address(a):
    """Shelley addresses of key or script credentials, enterprise or base."""
    t, cred = a[0] >> 4, lambda script, h: C(1 if script else 0, h)
    if t in (6, 7):
        return C(0, cred(t == 7, a[1:29]), C(1))
    if t in (0, 1, 2, 3):
        return C(0, cred(t & 1, a[1:29]), C(0, C(0, cred(t & 2, a[29:57]))))
    raise ValueError(hex(a[0]))


def txout(o):
    """A post-Alonzo output (address, ada only, no datum, no script) as Plutus V3 TxOut Data."""
    assert isinstance(o, dict) and set(o) == {0, 1} and isinstance(o[1], int), o
    return C(0, address(o[0]), ("m", [(b"", ("m", [(b"", o[1])]))]), C(0), C(1))


def chunked(tx, first):
    """Every chunked byte string in tx whose first chunk starts with the byte first."""
    out, i = [], tx.find(bytes([0x5F, 0x58, 0x40, first]))
    while i >= 0:
        out.append(_bytes(tx, i + 1, 31)[0])
        i = tx.find(bytes([0x5F, 0x58, 0x40, first]), i + 1)
    return out


def main():
    d, out = sys.argv[1], sys.argv[2]
    read = lambda n: open(os.path.join(d, n + ".cbor"), "rb").read()
    pks = chunked(read("lock"), 0x09)
    assert len(pks) == 2 and pks[0] == pks[1] and len(pks[0]) == F.KEY_SIZE
    pk = pks[0]
    with open(out, "w", encoding="ascii") as f:
        f.write("id\ttxid\tpython\th2p_blocks\tpk\tmsg\tsig\n")
        for s in ("spend1", "spend2"):
            tx = read(s)
            body = cbor(tx, 1)[0]
            end = cbor(tx, 1)[1]
            txid = hashlib.blake2b(tx[1:end], digest_size=32).hexdigest()
            ins = body[0][2] if isinstance(body[0], tuple) else body[0]
            assert len(ins) == 1
            own = C(0, ins[0][0], ins[0][1])
            msg = hashlib.blake2b(data(("l", [own, ("l", [txout(o) for o in body[1]])])), digest_size=32).digest()
            (sig,) = chunked(tx, 0x39)
            ok = F.verify(pk, msg, sig)
            b = F.h2p_stats(sig[1:1 + F.NONCE] + F.compute_mu(pk, F.PURE, msg))[0]
            print(s, txid, "verify", ok, "blocks", b)
            f.write("\t".join([s, txid, "true" if ok else "false", str(b), pk.hex(), msg.hex(), sig.hex()]) + "\n")


if __name__ == "__main__":
    main()
