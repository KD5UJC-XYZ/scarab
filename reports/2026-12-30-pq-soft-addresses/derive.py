#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Recomputes the test vectors of this report. Python 3.10+, standard library only.

  python3 derive.py            check every vectors/*.json (exit 1 on a difference)
  python3 derive.py KH CC N    print the first N child scripts and addresses for a key hash and a chain code (hex)

From the key object in the vector: the key hash kh (Blake2b-224).
From kh and the chain code: every salt, script, script hash and address (Blake2b-224 and Bech32 only).
The published vectors hold public values only. Given a file that also carries a seed and key seed, the script checks the
key seed and the chain code against it (HMAC-SHA512, HKDF-SHA256); it does not implement any scheme's key generation.
"""
import hashlib
import hmac
import json
import sys
from pathlib import Path

D = Path(__file__).resolve().parent
DOMAIN = b"pq-soft/v1/salt"
ROLE_EXTERNAL, ROLE_STAKE = 0, 2


def b224(b):
    return hashlib.blake2b(b, digest_size=28).digest()


def hkdf(ikm, info, n):
    prk = hmac.new(bytes(32), ikm, hashlib.sha256).digest()
    out, t, i = b"", b"", 1
    while len(out) < n:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest()
        out, i = out + t, i + 1
    return out[:n]


def account(seed, scheme, seed_size, path=(1852, 1815, 0)):
    """(key seed, chain code): hardened steps only, then HKDF from the account's secret half"""
    i = hmac.new(b"pq-soft/v1/seed", seed, hashlib.sha512).digest()
    for n in path:
        i = hmac.new(i[32:], b"\x00" + i[:32] + (n | 0x80000000).to_bytes(4, "big"), hashlib.sha512).digest()
    k = i[:32]
    return hkdf(k, b"pq-soft/v1/key/" + scheme.encode(), seed_size), hkdf(k, b"pq-soft/v1/chain", 32)


def salt(cc, kh, role, i):
    return b224(DOMAIN + cc + kh + bytes([role]) + i.to_bytes(8, "big"))


def uint(major, n):
    if n < 24:
        return bytes([major << 5 | n])
    for limit, ai, w in ((1 << 8, 24, 1), (1 << 16, 25, 2), (1 << 32, 26, 4), (1 << 64, 27, 8)):
        if n < limit:
            return bytes([major << 5 | ai]) + n.to_bytes(w, "big")
    raise ValueError(n)


def sig(h):
    return b"\x82\x00\x58\x1c" + h


def salted_script(kh, s):
    """all [ sig kh, atLeast 0 of [ sig salt ] ] = [1, [[0, kh], [3, 0, [[0, salt]]]]]"""
    return b"\x82\x01\x82" + sig(kh) + b"\x83\x03\x00\x81" + sig(s)


def index_script(kh, i):
    """all [ sig kh, after i ] = [1, [[0, kh], [4, i]]]"""
    return b"\x82\x01\x82" + sig(kh) + b"\x82\x04" + uint(0, i)


def script_hash(script):
    return b224(b"\x00" + script)


CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"


def bech32(hrp, data):
    def polymod(values):
        chk = 1
        for v in values:
            b = chk >> 25
            chk = (chk & 0x1FFFFFF) << 5 ^ v
            for j, g in enumerate((0x3B6A57B2, 0x26508E6D, 0x1EA119FA, 0x3D4233DD, 0x2A1462B3)):
                chk ^= g if (b >> j) & 1 else 0
        return chk
    acc, bits, five = 0, 0, []
    for byte in data:
        acc, bits = acc << 8 | byte, bits + 8
        while bits >= 5:
            bits -= 5
            five.append(acc >> bits & 31)
    if bits:
        five.append(acc << (5 - bits) & 31)
    exp = [ord(c) >> 5 for c in hrp] + [0] + [ord(c) & 31 for c in hrp]
    pm = polymod(exp + five + [0] * 6) ^ 1
    return hrp + "1" + "".join(CHARSET[v] for v in five + [pm >> 5 * (5 - j) & 31 for j in range(6)])


def enterprise(h):
    return bech32("addr_test", b"\x70" + h)  # script payment credential, no stake part, test network


def base(h, stake):
    return bech32("addr_test", b"\x30" + h + stake)  # script payment and script stake credentials, test network


def children(kh, cc, n):
    stake_script = salted_script(kh, salt(cc, kh, ROLE_STAKE, 0))
    out = []
    for i in range(n):
        s = salt(cc, kh, ROLE_EXTERNAL, i)
        sc, ix = salted_script(kh, s), index_script(kh, i)
        out.append({"index": i, "salt": s.hex(), "script": sc.hex(), "scriptHash": script_hash(sc).hex(),
                    "address": enterprise(script_hash(sc)), "baseAddressSharedStake": base(script_hash(sc), script_hash(stake_script)),
                    "indexVariantScript": ix.hex(), "indexVariantAddress": enterprise(script_hash(ix))})
    return stake_script, out


def check(path):
    """The public half (key object, chain code) is enough; the seed and key seed are checked when the file carries them."""
    v = json.loads(path.read_text())
    cc, kh = bytes.fromhex(v["chainCode"]), b224(bytes.fromhex(v["keyObject"]))
    stake_script, kids = children(kh, cc, len(v["children"]))
    got = {"keyHash": kh.hex(), "sharedStakeSalt": salt(cc, kh, ROLE_STAKE, 0).hex(), "sharedStakeScript": stake_script.hex(),
           "sharedStakeHash": script_hash(stake_script).hex(), "children": kids}
    with_seed = "seed" in v and "keySeed" in v
    if with_seed:
        got["keySeed"], derived = account(bytes.fromhex(v["seed"]), v["scheme"], len(v["keySeed"]) // 2)
        got["keySeed"], got["chainCode"] = got["keySeed"].hex(), derived.hex()
    bad = [k for k in got if got[k] != v[k]]
    part = "seed and public half" if with_seed else "public half"
    print(f"{path.name}: {v['scheme']}, {len(kids)} children, {part}: {'ok' if not bad else 'DIFFERS in ' + ', '.join(bad)}")
    return not bad


if __name__ == "__main__":
    if len(sys.argv) == 4:
        _, kids = children(bytes.fromhex(sys.argv[1]), bytes.fromhex(sys.argv[2]), int(sys.argv[3]))
        for c in kids:
            print(c["index"], c["script"], c["address"])
        sys.exit(0)
    sys.exit(0 if all([check(p) for p in sorted((D / "vectors").glob("*.json"))]) else 1)
