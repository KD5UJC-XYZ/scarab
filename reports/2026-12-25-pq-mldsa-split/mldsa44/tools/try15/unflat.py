"""Decode a flat-encoded UPLC program (hex text) into a term tree. Terms are tuples whose first item names the node."""
import sys
import threading

BUILTINS = """addInteger subtractInteger multiplyInteger divideInteger quotientInteger remainderInteger modInteger
equalsInteger lessThanInteger lessThanEqualsInteger appendByteString consByteString sliceByteString
lengthOfByteString indexByteString equalsByteString lessThanByteString lessThanEqualsByteString sha2_256 sha3_256
blake2b_256 verifyEd25519Signature appendString equalsString encodeUtf8 decodeUtf8 ifThenElse chooseUnit trace
fstPair sndPair chooseList mkCons headList tailList nullList chooseData constrData mapData listData iData bData
unConstrData unMapData unListData unIData unBData equalsData mkPairData mkNilData mkNilPairData serialiseData
verifyEcdsaSecp256k1Signature verifySchnorrSecp256k1Signature bls12_381_G1_add bls12_381_G1_neg
bls12_381_G1_scalarMul bls12_381_G1_equal bls12_381_G1_hashToGroup bls12_381_G1_compress bls12_381_G1_uncompress
bls12_381_G2_add bls12_381_G2_neg bls12_381_G2_scalarMul bls12_381_G2_equal bls12_381_G2_hashToGroup
bls12_381_G2_compress bls12_381_G2_uncompress bls12_381_millerLoop bls12_381_mulMlResult bls12_381_finalVerify
keccak_256 blake2b_224 integerToByteString byteStringToInteger andByteString orByteString xorByteString
complementByteString readBit writeBits replicateByte shiftByteString rotateByteString countSetBits findFirstSetBit
ripemd_160 expModInteger dropList lengthOfArray listToArray indexArray""".split()


class Bits:
    def __init__(self, data):
        self.d, self.p = data, 0

    def bit(self):
        b = (self.d[self.p >> 3] >> (7 - (self.p & 7))) & 1
        self.p += 1
        return b

    def bits(self, n):
        v = 0
        for _ in range(n):
            v = (v << 1) | self.bit()
        return v

    def word(self):
        v, shift = 0, 0
        while True:
            x = self.bits(8)
            v |= (x & 127) << shift
            shift += 7
            if not x & 128:
                return v

    def pad(self):
        while self.bit() == 0:
            pass
        assert self.p % 8 == 0, "filler does not end on a byte boundary"

    def bytestring(self):
        self.pad()
        out = b""
        while True:
            n = self.d[self.p >> 3]
            self.p += 8
            if n == 0:
                return out
            out += self.d[self.p >> 3:(self.p >> 3) + n]
            self.p += 8 * n


def read_type(tags, i=0):
    t = tags[i]
    if t == 7:
        if tags[i + 1] == 5:
            elem, j = read_type(tags, i + 2)
            return ("list", elem), j
        assert tags[i + 1] == 7 and tags[i + 2] == 6, tags
        a, j = read_type(tags, i + 3)
        b, j = read_type(tags, j)
        return ("pair", a, b), j
    return {0: "integer", 1: "bytestring", 2: "string", 3: "unit", 4: "bool", 8: "data"}[t], i + 1


def read_value(r, ty):
    if ty == "integer":
        w = r.word()
        return (w >> 1) ^ -(w & 1)
    if ty in ("bytestring", "data"):
        return r.bytestring()
    if ty == "string":
        return r.bytestring().decode()
    if ty == "unit":
        return None
    if ty == "bool":
        return bool(r.bit())
    if ty[0] == "list":
        out = []
        while r.bit():
            out.append(read_value(r, ty[1]))
        return out
    return (read_value(r, ty[1]), read_value(r, ty[2]))


def read_term(r):
    tag = r.bits(4)
    if tag == 0:
        return ("var", r.word())
    if tag == 1:
        return ("delay", read_term(r))
    if tag == 2:
        return ("lam", read_term(r))
    if tag == 3:
        f = read_term(r)
        return ("app", f, read_term(r))
    if tag == 4:
        tags = []
        while r.bit():
            tags.append(r.bits(4))
        ty, _ = read_type(tags)
        return ("con", ty, read_value(r, ty))
    if tag == 5:
        return ("force", read_term(r))
    if tag == 6:
        return ("error",)
    if tag == 7:
        n = r.bits(7)
        return ("builtin", BUILTINS[n] if n < len(BUILTINS) else "builtin%d" % n)
    if tag == 8:
        k = r.word()
        items = []
        while r.bit():
            items.append(read_term(r))
        return ("constr", k, tuple(items))
    assert tag == 9, tag
    scrut = read_term(r)
    alts = []
    while r.bit():
        alts.append(read_term(r))
    return ("case", scrut, tuple(alts))


def decode(hextext):
    data = bytes.fromhex("".join(hextext.split()))
    r = Bits(data)
    version = (r.word(), r.word(), r.word())
    term = read_term(r)
    r.pad()
    assert r.p == 8 * len(data), (r.p, 8 * len(data))
    return version, term


def load(path):
    box = {}

    def go():
        box["v"] = decode(open(path).read())

    run_deep(go)
    return box["v"]


def run_deep(fn):
    sys.setrecursionlimit(2000000)
    threading.stack_size(1 << 29)
    t = threading.Thread(target=fn)
    t.start()
    t.join()
