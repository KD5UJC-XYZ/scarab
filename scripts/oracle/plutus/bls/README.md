# Pinned oracle for single BLS12-381 operations

The other Plutus oracles return a script's verdict and budget. This one returns what a BLS12-381 expression gives:
the compressed point, the boolean, or the reason of the refusal. It calls the unmodified modules
`PlutusCore.Crypto.BLS12_381.{G1,G2,Pairing}` that the builtins call; the Dockerfile checks that `plutus-core`,
`plutus-ledger-api`, `plutus-tx` and the blst checkout are unchanged. It derives from the
[parent oracle's](../README.md) image, `scarab-plutus175-oracle:local`, and compiles only the harness.

Pins: Plutus 1.70.0.0 (`507cab8cf6192e5143f12be5b2d3005a2928dc6d`), `cardano-crypto-class` 2.5.0.0, blst 0.3.15
(`6d960cd05d6fe2b5bc9ba161edf0c1a131b87c4c`) built with `-D__BLST_PORTABLE__`, which picks its ADX code or its plain code by the CPU
it runs on. The build ends with `record.pl`, which takes these from Cabal's plan, the package store and the checkouts, fails if
one is not the pinned one, and writes them with the parent image's digest into the image (`/usr/local/share/scarab-oracle.json`).

## Requests and answers

One JSON object a line, as `BlsCase` (`uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/bls/BlsCase.scala`) writes and reads them:
`{"id":…,"query":…}`, with one of the queries

- `{"compress":[group,point]}`, `{"equal":[group,point,point]}` with the group `"g1"` or `"g2"`;
- `{"finalVerify":[miller,miller]}`, where a `miller` is `{"loop":[g1 point,g2 point]}` or `{"mulMl":[miller,miller]}`.

| Point | Reference function |
| --- | --- |
| `{"uncompress":hex}` | `uncompress` |
| `{"add":[point,point]}`, `{"neg":point}` | `add`, `neg` |
| `{"mul":[scalar,point]}` | `scalarMul` |
| `{"mulBounded":[scalar,point]}` | `scalarMulE` |
| `{"msm":[[scalar,…],[point,…]]}` | `multiScalarMul` |
| `{"hash":[message hex,tag hex]}` | `hashToGroup` |

Scalars are decimal strings and hex is lower case. Arguments are computed from left to right and the first refusal is the
answer. The answer is `{"id":…,"answer":…}` with `{"point":hex}`, `{"verdict":bool}` or `{"refused":reason}`:

| Reason | Reference result |
| --- | --- |
| `BadEncoding`, `PointNotOnCurve`, `PointNotInGroup` | `BLST_BAD_ENCODING`, `BLST_POINT_NOT_ON_CURVE`, `BLST_POINT_NOT_IN_GROUP` |
| `DstTooBig` | `HashToCurveDstTooBig` |
| `ScalarOutOfBounds` | `BuiltinEvaluationFailure` with exactly the operation's "Scalar exceeds 512-byte bound" log line; it has no constructor of its own |

Anything else (a malformed request, another result, an exception) is `{"id":…,"toolError":text}`, with a null id when the
line has none. A request is read to its end before anything is computed. Each point and each Miller loop's result is evaluated
before the next argument, so an exception in one is a tool error even if a later argument is refused. The oracle's
`--self-test`, which the image's build runs, checks that with every operation made to raise an exception.

## Build and run (Docker only, from the repository root)

```sh
docker build -f scripts/oracle/plutus/bls/Dockerfile -t scarab-plutus-bls-oracle:local \
  --build-arg BASE_DIGEST="$(docker image inspect --format '{{.Id}}' scarab-plutus175-oracle:local)" .
python3 -I scripts/oracle/plutus/bls/run.py --evidence <a directory outside the checkout>
```

The digest is the image's `.Id` where Docker keeps images in the containerd store, where that is the manifest's digest. With
the older store it is the configuration's, `FROM` does not find it, and the build fails; the fixture was recorded with the
containerd store.

`run.py` reads `requests.jsonl` in `fixtures/reference/plutus-bls` (or `--fixtures <directory>`) and writes `answers.jsonl`,
`manifest.json` and `provenance.json` there. It resolves the image's tag once, runs that id, and takes the versions and the
parent image from the record inside it. It fails, and writes none of the three, on:

- a tool error, or a missing or reordered line;
- an answer its query cannot have: a point of the group's length for `compress`, a boolean for the other two, or a refusal that
  some node of the query can give (`uncompress` the three of the encoding, `hash` `DstTooBig`, `mulBounded` and `msm`
  `ScalarOutOfBounds`). It does not judge whether that node's own argument earns the refusal;
- an image that holds another `Main.hs`, `record.pl` or `Dockerfile`. That finds an image that was not built again after a
  change; it does not show which recipe Docker ran, so build with the command above.

## What it does and does not show

- Beneath the Haskell modules is blst 0.3.15. Agreement with this oracle shows that a library behaves as the reference
  does; it is not a check of blst by a second implementation. Another library that agrees is.
- `multiScalarMul` is not blst's alone. `blsMSM` of `cardano-crypto-class` first drops every pair whose point is infinity or
  whose scalar is zero modulo the group order; none left gives infinity, one left is an ordinary multiplication, and only
  two or more reach `blst_p*s_mult_pippenger`, which uses precomputed tables below 32 points and Pippenger's buckets from 32.
  Cases on both sides of each limit count the pairs that are left.
- It measures no budget, no script admission and no protocol gate: which of `scalarMul` and `scalarMulE` a script gets is
  decided by the builtin's semantics variant, outside these modules.
- A Miller loop's result is seen only through `finalVerify`, as a script sees it.
