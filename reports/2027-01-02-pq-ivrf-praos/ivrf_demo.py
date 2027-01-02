#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Demonstration of the hash-based indexed VRF (iVRF) in a Praos-style leader election.

Scheme: Esgin et al., "A New Look at Blockchain Leader Election: Simple, Efficient, Sustainable
and Post-Quantum", ASIA CCS 2023 (ePrint 2022/993), section 3.1, with t = 1 (one value per index).
The Praos adaptation (one index per slot, the input, the two derived values) is ours, not the
paper's. Python standard library only. Not constant time, not for production use.

    python3 ivrf_demo.py            # all experiments, about a minute
    python3 ivrf_demo.py --quick    # smaller parameters
"""
import argparse
import hashlib
import time
from decimal import Decimal, getcontext

HASH = 32


def h(*parts: bytes) -> bytes:
    return hashlib.blake2b(b"".join(parts), digest_size=HASH).digest()


# ---------------------------------------------------------------- the scheme (paper, section 3.1)

def secret_value(seed: bytes, index: int) -> bytes:
    """x_i. The paper derives these by iterating a PRG (G.Next) on the seed; here it is the plain
    hash of tag, seed and index, so any index is computed directly and the seed is never updated."""
    return h(b"ivrf-x", seed, index.to_bytes(8, "big"))


def leaf(x: bytes) -> bytes:
    """x_{i,1} = H(x_{i,0}) with t = 1."""
    return h(b"ivrf-leaf", x)


def node(left: bytes, right: bytes) -> bytes:
    return h(b"ivrf-node", left, right)


class Key:
    """Keygen: the Merkle tree over the N leaves. The root is the public key."""

    def __init__(self, seed: bytes, height: int):
        self.seed, self.height, self.n = seed, height, 1 << height
        levels = [[leaf(secret_value(seed, i)) for i in range(self.n)]]
        while len(levels[-1]) > 1:
            below = levels[-1]
            levels.append([node(below[i], below[i + 1]) for i in range(0, len(below), 2)])
        self.levels = levels
        self.root = levels[-1][0]

    def path(self, index: int):
        out = []
        for level in self.levels[:-1]:
            out.append(level[index ^ 1])
            index >>= 1
        return out

    def eval(self, index: int, message: bytes):
        """Eval: the value v and the proof (y, authentication path)."""
        y = secret_value(self.seed, index)
        return output(y, message), (y, self.path(index))


def output(y: bytes, message: bytes) -> bytes:
    return h(b"ivrf-out", y, message)


def verify(root: bytes, height: int, index: int, message: bytes, value: bytes, proof) -> bool:
    y, path = proof
    if not 0 <= index < (1 << height) or len(path) != height or value != output(y, message):
        return False
    acc = leaf(y)
    for sibling in path:
        acc = node(sibling, acc) if index & 1 else node(acc, sibling)
        index >>= 1
    return acc == root


def proof_bytes(height: int) -> int:
    return HASH * (1 + height)


# ---------------------------------------------------------------- the Praos adaptation (ours)

def vrf_input(nonce: bytes, slot: int, pool: bytes = b"") -> bytes:
    """Praos's VRF input is the hash of the slot (8 bytes, big endian) and the epoch nonce. `pool`
    is the optional binding that experiment 6 looks at."""
    return h(pool, slot.to_bytes(8, "big"), nonce)


def leader_value(v: bytes) -> int:
    """Praos takes two values from one VRF output by hashing it under two tags ("L", "N")."""
    return int.from_bytes(h(b"L", v), "big")


def nonce_value(v: bytes) -> bytes:
    return h(h(b"N", v))


def threshold(f: Decimal, stake: Decimal) -> int:
    """A pool of relative stake `stake` leads a slot when leader_value < 2^256 * (1 - (1-f)^stake).
    Computed with 100-digit decimals, not with the reference's fixed-point comparison."""
    getcontext().prec = 100
    return int((Decimal(1) - (Decimal(1) - f) ** stake) * (Decimal(2) ** 256))


def wins(seed: bytes, nonce: bytes, slots: int, limit: int, pool: bytes = b"") -> int:
    """Slots led over [0, slots), straight from the secret values (no tree needed to count)."""
    return sum(
        leader_value(output(secret_value(seed, s), vrf_input(nonce, s, pool))) < limit
        for s in range(slots)
    )


# ---------------------------------------------------------------- experiments

def experiment_sizes():
    print("1. Proof size = 32 * (1 + tree height) bytes; lifetime at one index per 1 s slot")
    for height in (16, 17, 18, 19, 20, 23, 25):
        days = (1 << height) / 86400
        print(f"   2^{height:<2}  proof {proof_bytes(height):4d} B   lifetime {days:9.2f} days")
    print("   public key (root) 32 B; no value needs sending: it is recomputed from the proof")


def experiment_correctness(height: int):
    print(f"2. Accept and refuse, tree 2^{height}")
    key = Key(b"seed-A".ljust(32, b"\0"), height)
    nonce = h(b"epoch-nonce")
    slot = 12345 % key.n
    v, proof = key.eval(slot, vrf_input(nonce, slot))
    y, path = proof
    other = Key(b"seed-B".ljust(32, b"\0"), height)
    cases = [
        ("honest evaluation", verify(key.root, height, slot, vrf_input(nonce, slot), v, proof), True),
        ("same proof, next slot", verify(key.root, height, slot + 1, vrf_input(nonce, slot + 1),
                                         output(y, vrf_input(nonce, slot + 1)), proof), False),
        ("value of another slot, this slot's path",
         verify(key.root, height, slot, vrf_input(nonce, slot),
                output(secret_value(key.seed, slot + 1), vrf_input(nonce, slot)),
                (secret_value(key.seed, slot + 1), path)), False),
        ("altered value v", verify(key.root, height, slot, vrf_input(nonce, slot),
                                   bytes([v[0] ^ 1]) + v[1:], proof), False),
        ("altered path", verify(key.root, height, slot, vrf_input(nonce, slot), v,
                                (y, [path[0][::-1]] + path[1:])), False),
        ("another key's root", verify(other.root, height, slot, vrf_input(nonce, slot), v, proof),
         False),
        ("index past the tree", verify(key.root, height, key.n, vrf_input(nonce, key.n), v, proof),
         False),
    ]
    for name, got, want in cases:
        print(f"   {'ok ' if got == want else 'BAD'} {name}: {'accepted' if got else 'refused'}")
    assert all(got == want for _, got, want in cases)


def experiment_cost(heights):
    print("3. Cost (CPython hashlib, one core; verify repeats one proof, warm)")
    rate = None
    for height in heights:
        start = time.perf_counter()
        key = Key(b"seed-cost".ljust(32, b"\0"), height)
        took = time.perf_counter() - start
        hashes = 3 * key.n - 1
        rate = hashes / took
        print(f"   keygen 2^{height}: {hashes:>9,} hashes, {took:6.2f} s")
    nonce = h(b"n")
    start = time.perf_counter()
    rounds = 2000
    for s in range(rounds):
        v, proof = key.eval(s, vrf_input(nonce, s))
    per_eval = (time.perf_counter() - start) / rounds
    start = time.perf_counter()
    for s in range(rounds):
        verify(key.root, key.height, rounds - 1, vrf_input(nonce, rounds - 1), v, proof)
    per_verify = (time.perf_counter() - start) / rounds
    print(f"   eval {per_eval * 1e6:.1f} us, verify {per_verify * 1e6:.1f} us at 2^{key.height}")
    for height in (23, 25):
        hashes = 3 * (1 << height) - 1
        print(f"   keygen 2^{height}: {hashes:,} hashes, about {hashes / rate:.0f} s at this rate "
              f"(extrapolated, not run); tree digests {64 * (1 << height) / 2**20:.0f} MiB raw")


def experiment_leader_rate(slots: int):
    print(f"4. Leader check and nonce value from one output, {slots:,} slots, f = 0.05")
    f = Decimal("0.05")
    nonce = h(b"epoch-nonce-4")
    for stake in (Decimal("0.01"), Decimal("0.05"), Decimal("0.20")):
        limit = threshold(f, stake)
        led = wins(b"seed-rate".ljust(32, b"\0"), nonce, slots, limit)
        expect = slots * limit / 2**256
        print(f"   stake {stake}: led {led:5d}, expected {expect:8.1f}")
    # the two derived values should be unrelated: compare their top bits over many outputs
    agree = 0
    for s in range(slots):
        v = output(secret_value(b"seed-rate".ljust(32, b"\0"), s), vrf_input(nonce, s))
        agree += (leader_value(v) >> 255) == (nonce_value(v)[0] >> 7)
    print(f"   top bit of leader value equals top bit of nonce value in {agree / slots:.4f} of slots "
          f"(0.5 if unrelated)")


def experiment_late_binding(slots: int, tries):
    print(f"5. Why the root must be fixed before the epoch nonce is known ({slots:,} slots, "
          f"stake 0.01, f = 0.05)")
    limit = threshold(Decimal("0.05"), Decimal("0.01"))
    expect = slots * limit / 2**256
    nonce = h(b"epoch-nonce-5")
    results = [wins(h(b"grind", k.to_bytes(4, "big")), nonce, slots, limit) for k in range(max(tries))]
    print(f"   expected slots led: {expect:.1f}; mean over the {len(results)} seeds: "
          f"{sum(results) / len(results):.1f}")
    for k in tries:
        print(f"   root chosen after the nonce, best of {k:4d} seeds: {max(results[:k]):3d} slots")
    # the selected seed, judged under nonces that played no part in selecting it
    best_seed = h(b"grind", max(range(max(tries)), key=lambda k: results[k]).to_bytes(4, "big"))
    later = [wins(best_seed, h(b"drawn-after", bytes([i])), slots, limit) for i in range(8)]
    print(f"   that best seed under 8 other test nonces, not used to select it: {later}, "
          f"mean {sum(later) / len(later):.1f}")


def experiment_copied_root(slots: int, height: int):
    print(f"6. Two pool ids, one root: what the first pool's published proof is worth to the second "
          f"({slots:,} slots, both stake 0.02). No registration rule or chain is modelled.")
    limit = threshold(Decimal("0.05"), Decimal("0.02"))
    nonce = h(b"epoch-nonce-6")
    key = Key(b"seed-victim".ljust(32, b"\0"), height)
    pool_a, pool_b = b"A" * 28, b"B" * 28
    for bound in (False, True):
        a_led = verifies = under = 0
        for s in range(slots):
            tag_a, tag_b = (pool_a, pool_b) if bound else (b"", b"")
            v_a, proof = key.eval(s, vrf_input(nonce, s, tag_a))
            if leader_value(v_a) >= limit:
                continue
            a_led += 1
            # A's block is public: B takes y and the path from it, under the same root
            y, _ = proof
            v_b = output(y, vrf_input(nonce, s, tag_b))
            verifies += verify(key.root, height, s, vrf_input(nonce, s, tag_b), v_b, proof)
            under += leader_value(v_b) < limit
        label = "pool id in the input " if bound else "input = H(slot, nonce)"
        print(f"   {label}: A led {a_led:4d} slots; B's reuse verifies in {verifies:4d}, "
              f"and is under B's threshold in {under:4d}")
    print("   only slots in which A published a proof are considered")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--quick", action="store_true")
    quick = parser.parse_args().quick
    epoch = 8640 if quick else 86400
    experiment_sizes()
    experiment_correctness(12 if quick else 16)
    experiment_cost((12, 14) if quick else (16, 18, 20))
    experiment_leader_rate(epoch)
    experiment_late_binding(epoch, (1, 4, 16) if quick else (1, 4, 16, 64, 256))
    experiment_copied_root(epoch, 14 if quick else 17)


if __name__ == "__main__":
    main()
