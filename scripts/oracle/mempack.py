# SPDX-License-Identifier: Apache-2.0
"""Decoder of the UTxO-HD `tables` file of a db-analyser snapshot (the in-memory backend).

The file is a CBOR array holding one map: the key is the `BigEndianTxIn` (32-byte transaction id and a
big-endian 16-bit index) and the value the era's `TxOut` in the `MemPack` binary format of cardano-ledger
(`mempack` library: tags are one byte, fixed-width integers little endian, `VarLen` integers base-128
most significant group first, byte strings prefixed by a `VarLen` length). Both are wrapped as CBOR byte
strings. The result is the projection the Scala node writes (`Projection.txOut`).

Sources: Cardano.Ledger.{Shelley,Alonzo,Babbage}.TxOut, Cardano.Ledger.Mary.Value (CompactValue and its
multi-asset representation, flattened before cardano-node 12.0 and packed since, `packed_assets`),
Cardano.Ledger.Plutus.Data (Datum), the per-era Scripts modules.
"""
import hashlib
import struct


def blake2b224(data):
    return hashlib.blake2b(data, digest_size=28).hexdigest()


class Reader:
    __slots__ = ("b", "i")

    def __init__(self, b, i=0):
        self.b, self.i = b, i

    def u8(self):
        v = self.b[self.i]
        self.i += 1
        return v

    def take(self, n):
        v = self.b[self.i:self.i + n]
        if len(v) != n:
            raise ValueError("MemPack buffer ended early")
        self.i += n
        return v

    def varlen(self):
        acc = 0
        while True:
            b = self.b[self.i]
            self.i += 1
            acc = (acc << 7) | (b & 0x7f)
            if not b & 0x80:
                return acc

    def sbs(self):
        return self.take(self.varlen())

    def done(self):
        return self.i == len(self.b)


def compact_coin(r):
    if r.u8() != 0:
        raise ValueError("CompactCoin tag")
    return r.varlen()


def packed_assets(rep):
    """The assets of cardano-node 12.0's multi-asset (cardano-ledger 48bf9494, `Cardano/Ledger/Mary/Value.hs:800-925`,
    `packMultiAssetM`): the number of policies, then for each its 28 bytes, the number of its assets, and for each asset
    a byte with the name's length above two bits for the quantity's width (1, 2, 4 or 8 bytes), the quantity and the
    name. Policies and names descend. A quantity of zero or a policy without assets, which no output decoded in
    Conway or later holds (`:410-421`), is refused here and not dropped, and so is any other order."""
    r = Reader(rep)

    def descending(entry):
        """The entries `entry` reads, as many as the count before them says; at least one."""
        entries = [entry() for _ in range(r.varlen())]
        keys = [key for key, _ in entries]
        if not keys or any(later >= earlier for earlier, later in zip(keys, keys[1:])):
            raise ValueError("a packed multi-asset with no entries, or not in descending order")
        return {key.hex(): value for key, value in entries}

    def asset():
        header = r.u8()
        quantity = int.from_bytes(r.take(1 << (header & 3)), "little")
        if quantity == 0:
            raise ValueError("a packed multi-asset with a quantity of zero")
        return r.take(header >> 2), quantity

    assets = descending(lambda: (r.take(28), descending(asset)))
    if not r.done():
        raise ValueError("a packed multi-asset with bytes after it")
    return assets


def compact_value(r, multi_asset, packed=False):
    """(lovelace, {policy hex: {asset name hex: quantity}}) of a `CompactForm (Value era)`; `packed`: the multi-asset is
    `packed_assets`'s, and has no asset count before it."""
    if not multi_asset:
        return compact_coin(r), {}
    tag = r.u8()
    coin = r.varlen()
    if tag == 0:
        return coin, {}
    if tag != 1:
        raise ValueError("CompactValue tag")
    if packed:
        return coin, packed_assets(r.sbs())
    n = r.varlen()
    rep = r.sbs()
    quantities = struct.unpack_from(f"<{n}Q", rep, 0)
    pid_offsets = struct.unpack_from(f"<{n}H", rep, 8 * n)
    name_offsets = struct.unpack_from(f"<{n}H", rep, 10 * n)
    ends = sorted(set(name_offsets))
    assets = {}
    for q, po, no in zip(quantities, pid_offsets, name_offsets):
        later = [e for e in ends if e > no]
        end = later[0] if later else len(rep)
        name = rep[no:end] if no < len(rep) else b""
        if q:
            assets.setdefault(rep[po:po + 28].hex(), {})[name.hex()] = q
    return coin, assets


def addr28(stake_is_key, stake_hash, extra):
    """Rebuild the base address from `TxOut_AddrHash28_*`: the payment hash and flags are in the extra words."""
    a, b, c, d = struct.unpack("<4Q", extra)
    pay_is_key = d & 1
    mainnet = (d >> 1) & 1
    pay_hash = a.to_bytes(8, "big") + b.to_bytes(8, "big") + c.to_bytes(8, "big") + (d >> 32).to_bytes(4, "big")
    header = ((0 if pay_is_key else 1) << 4 | (0 if stake_is_key else 1) << 5) | (1 if mainnet else 0)
    return bytes([header]) + pay_hash + stake_hash


def script_hash_of(kind, body):
    return blake2b224(bytes([kind]) + body)


def plutus_script(r, versions):
    """A `PlutusScript era`: tag = language index (0 is PlutusV1), then the script bytes. Hash prefix 1..4."""
    t = r.u8()
    if t >= versions:
        raise ValueError("PlutusScript tag")
    return t + 1, r.sbs()


def script(r, plutus_versions):
    """An `AlonzoScript`: 0 = native (the original CBOR bytes), 1 = Plutus. Returns the script hash."""
    t = r.u8()
    if t == 0:
        return script_hash_of(0, r.sbs())
    if t == 1:
        lang, body = plutus_script(r, plutus_versions)
        return script_hash_of(lang, body)
    raise ValueError("Script tag")


def datum(r, out):
    t = r.u8()
    if t == 0:
        return
    if t == 1:
        out["datumHash"] = r.take(32).hex()
    elif t == 2:
        out["inlineDatum"] = r.sbs().hex()
    else:
        raise ValueError("Datum tag")


PLUTUS_VERSIONS = {5: 2, 6: 3, 7: 4}  # the languages a reference script of the era can be in


def tx_out(era, value, packed=False):
    """Projection of one MemPack `TxOut`; `era` is the ledger-state era (1 Shelley .. 7 Dijkstra), `packed` as for
    `compact_value`."""
    r = Reader(value)
    multi_asset = era >= 3
    out = {}
    tag = r.u8()
    if era == 1 or era == 2 or era == 3:
        if tag != 0:
            raise ValueError("TxOut tag")
        out["address"] = r.sbs().hex()
        coin, assets = compact_value(r, multi_asset, packed)
    else:
        if tag in (0, 1, 4, 5):
            out["address"] = r.sbs().hex()
            coin, assets = compact_value(r, True, packed)
            if tag == 1:
                out["datumHash"] = r.take(32).hex()
            elif tag >= 4:
                if era < 5:
                    raise ValueError("Babbage TxOut tag in Alonzo")
                if tag == 4:  # TxOutCompactDatum: the inline datum's bytes, no tag
                    out["inlineDatum"] = r.sbs().hex()
                else:  # TxOutCompactRefScript: a tagged Datum, then the script
                    datum(r, out)
                    out["scriptRef"] = script(r, PLUTUS_VERSIONS[era])
        elif tag in (2, 3):
            cred_tag = r.u8()
            stake = r.take(28)
            extra = r.take(32)
            out["address"] = addr28(cred_tag == 1, stake, extra).hex()
            coin = compact_coin(r)
            assets = {}
            if tag == 3:  # DataHash32: four little-endian words of the hash's big-endian words
                out["datumHash"] = b"".join(w.to_bytes(8, "big") for w in struct.unpack("<4Q", r.take(32))).hex()
        else:
            raise ValueError("TxOut tag")
    if not r.done():
        raise ValueError("MemPack TxOut not fully consumed")
    out["lovelace"] = coin
    if assets:
        out["assets"] = assets
    return out


def read_tables(buf):
    """Yield (txin text, raw value bytes) of a `tables` file (array of one map of byte strings; the map has
    a definite or an indefinite length)."""
    offsets, end = table_entries(buf)
    yield from read_entries(buf, offsets[0] if offsets else end, end)


def table_entries(buf):
    """Start offsets of the entries of a `tables` file, and the offset where they end; ValueError unless the file is one
    array of one map to its last byte."""
    from array import array
    if len(buf) < 2 or buf[0] != 0x81 or buf[1] >> 5 != 5:
        raise ValueError("tables: array of one map expected")
    offsets = array("Q")
    if buf[1] == 0xbf:
        pos, n = 2, None
    else:
        pos, n = _head(buf, 1, 5)
    while True:
        if pos >= len(buf) and len(offsets) != n:
            raise ValueError("tables: the file ends inside the map")
        if len(offsets) == n or n is None and buf[pos] == 0xff:
            end = pos if n is not None else pos + 1
            if end != len(buf):
                raise ValueError(f"tables: {len(buf) - end} bytes after the map")
            return offsets, pos
        offsets.append(pos)
        pos, klen = _head(buf, pos, 2)
        if klen != 34:
            raise ValueError(f"tables: a key of {klen} bytes, not of a transaction id and a Word16")
        pos += klen
        pos, vlen = _head(buf, pos, 2)
        pos += vlen


def read_entries(buf, start, end):
    """Yield (txin text, raw value) of the entries in the byte range [start, end) of a `tables` file."""
    pos = start
    while pos < end:
        pos, klen = _head(buf, pos, 2)
        key = buf[pos:pos + klen]
        pos += klen
        pos, vlen = _head(buf, pos, 2)
        yield f"{key[:32].hex()}#{int.from_bytes(key[32:], 'big')}", buf[pos:pos + vlen]
        pos += vlen


def _head(buf, pos, major):
    """(position after it, its number) of the CBOR head at `pos`; ValueError unless it is of the type `major` with a
    definite length."""
    if pos >= len(buf):
        raise ValueError("tables: the file ends inside the map")
    b = buf[pos]
    info = b & 31
    pos += 1
    if b >> 5 != major or info > 27:
        raise ValueError(f"tables: a CBOR item of major type {major} expected at byte {pos - 1}, found {b:#04x}")
    if info < 24:
        return pos, info
    size = 1 << (info - 24)
    return pos + size, int.from_bytes(buf[pos:pos + size], "big")
