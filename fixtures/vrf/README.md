# VRF (ECVRF draft-03) fixtures

Public evidence for the strict draft-03 verifier of the Cardano VRF (`xyz.kd5ujc.scarab.crypto.vrf.StrictDraft03`, with the Java
arithmetic in `crypto/src/main/java/xyz/kd5ujc/scarab/crypto/vrf`). The verifier must give the
verdict of the Cardano fork of libsodium on every input, including the inputs that other implementations accept.

| File | Contents |
|---|---|
| `vectors.tsv`, `expected.tsv` | 2,048 rows. `vectors.tsv`: `id  public key  proof  alpha`; `expected.tsv`: `id  verdict` (`VALID:<64-byte output>`, `INVALID` or `MALFORMED`). Three valid rows (the published IETF draft-03 examples; the first has the key of RFC 8032 test 1 and an empty alpha), 2,018 invalid, 27 malformed envelopes. The invalid rows are bit-flips of the published examples and of 14 negative cases of the upstream tests, 45 non-canonical response scalars and 36 point-boundary encodings. |
| `additional.tsv`, `additional-results.tsv` | 2,338 further direct calls: fresh re-runs of every fixed-size original (repeated on purpose: rows, not distinct proofs), 34 mixed-order, torsion and negative-zero mutations, 256 deterministic unstructured inputs and 21 scalar boundaries. |
| `helpers.tsv`, `helper-results.tsv` | 3,426 comparisons of the intermediate steps: point decoding with the small-order test (612), the Elligator map (519), the double-scalar equation on mixed-order and prime-order points (240) and 2,055 full traces of the verification pipeline. |
| `affine-inputs.tsv`, `affine-results.tsv` | 104 rows of the double-scalar equation in affine coordinates (checked by `evidence/affine_check.py`). |
| `torsion.tsv`, `torsion-results.tsv` | 294 rows, as `vectors.tsv` and `expected.tsv`: proofs whose public key, Gamma or both have a component of small order, 137 verified and 157 refused ([below](#proofs-with-a-component-of-small-order)). |
| `shipped-verifier.json` | The verdicts of the verifier inside the reference nodes' released executables on every fixed-size row of the three tables ([below](#the-shipped-verifier)). |
| `oracle/` | `torsion_cases.c` and `build-and-run.sh`, which made the torsion rows; `shipped_verify.c` and `run-shipped.sh`, which ran the shipped executables. |
| `sha256.json` | SHA-256 of the maintained data and evidence files listed in the manifest. |
| `evidence/` | Machine-readable inputs and results (`vectors.json`, `additional.json`, `helpers.json`, `summary.json`), the helper C file used with the native library (`helper.c`) and the scripts (`prepare_helpers.py`, `affine_check.py`), the pinned inputs (`pinned-inputs.json`), the comparison of the published Bloxbean sources (`published-source-comparison.json`), and three write-ups: `pinned-crypto-oracle.md`, `strict-vrf-prototype.md` and `next-vrf-slice.md` (decision and limits). |
| `licenses/` | `CCL-LICENSE` (MIT, Bloxbean cardano-client-lib), `sodium-LICENSE` (ISC) and `BC-LICENSE` (Bouncy Castle). |

## How produced

The expected verdicts come from the VRF verification function of the Cardano fork of libsodium
(`IntersectMBO/libsodium` at `dbb48cce5429cb6585c9034f002568964f1ce567`), built from the pinned source on the research
machine (build flags and archive hash in `pinned-crypto-oracle.md`), through `crypto_vrf_ietfdraft03_verify` only. The
helper cases call the library's public group arithmetic through `helper.c`. No prover, signer, key generation or
private key was run to make the rows of these tables (the torsion rows are made,
[below](#proofs-with-a-component-of-small-order)), and none of the files holds a secret: every key, proof and message
is public. `summary.json` covers the 2,048 original classifications, 2,021 of them with native verdicts (the other 27
were never passed to the library), 2,338 additional calls and 3,426 helper observations, and records zero mismatches
between the native library and the strict prototype that became `StrictDraft03` where both ran; it does not cover the
torsion rows, whose evidence is `torsion-results.tsv`, `StrictDraft03Suite`, which replays every table, and
`shipped-verifier.json`. That library is a source build; the shipped executables give the same verdicts and outputs
([below](#the-shipped-verifier)). Agreement on a finite corpus is evidence, not proof of equivalence
(`docs/compatibility.md`).

## Proofs with a component of small order

The holder of a key can add a point T of small order to it, or to a proof's Gamma. draft-03 as the reference runs it
refuses a key only when all of it is of small order, and tests nothing of the kind on Gamma, so such proofs reach the
equation, and there verifiers can differ. The reference computes U = [-c mod L]Y + [s]B and V = [-c mod L]Gamma + [s]H
(`crypto_vrf/ietfdraft03/verify.c:86-90` at `dbb48cce`), which leaves [-c mod L]T; a verifier that subtracts [c]Y and
[c]Gamma leaves [-c]T. For c = 0 both are the identity. For any other c, -c mod L is L - c, and as L is odd the two
differ for every T but the identity. The challenge of each of the 266 rows below that name a form is nonzero, those
labelled `c0-mod…` included, so there -c mod L is L - c.

`oracle/torsion_cases.c` makes a proof for a chosen residue of c modulo the order of T, hashing the points one of the
two forms gives. An id is `<part>/key-T<a>/gamma-T<b>/c<residue>-mod<order>/<form>`, T<i> being i times the point of
order 8 `26e8958f…` (T4 has order 2, T2 and T6 order 4, the odd ones order 8, T0 is the identity):

| Part | Rows | Verdict |
|---|---|---|
| `control` | 4, no torsion | verified |
| `key`, `gamma` | each of the seven points with every residue, in both forms: 84 each | the `negated` 42 verified, the `subtracted` 42 refused |
| `both` | every pair of points, the residues in turn, in both forms: 98 | the `negated` 49 verified, the `subtracted` 49 refused |
| `small-gamma` | 16: Gamma of small order alone, under a prime-order key and a mixed-order one | refused |
| `small-key` | 8: the key of small order alone, with the proof that its zero secret makes | refused |

A subtracting verifier gives the opposite verdict on each of the 266 rows with a form. No accepted proof with a Gamma of
small order alone is here: V would be [k + cx]H whatever T is, so one needs a chosen value of the 128-bit challenge.

The scalars are SHA-512 of labels in the driver, throwaway values that anyone can recompute and no key of a pool. The
driver uses only the library's public functions and stops if a verdict is not the one the construction gives. The run
of 2026-12-28 (Debian bookworm, gcc 12.2.0) built the library with SHA-256
`42ebd2c63d2857573162d455193b564984d5351e9f99e3c36627e18f57d1f6fb`, that of `../vrf-proof-to-hash`, and a second run
gave the same bytes. To repeat it, with the source archive that `oracle/build-and-run.sh` names in `$ARCHIVE_DIR`:

```sh
docker run --rm --network none -v "$ARCHIVE_DIR":/in:ro -v "$PWD/fixtures/vrf/oracle":/oracle:ro -v "$OUT":/out \
  rust:1.99.1-bookworm sh /oracle/build-and-run.sh    # any Debian bookworm image with gcc and make
```

## The shipped verifier

The reference nodes' executables are static and keep their symbols, so the verifier they ship can be run although
there is no library to load: `oracle/shipped_verify.c` starts the executable under ptrace, stops it at `main` and has
it call its own `crypto_vrf_ietfdraft03_verify` on each row. It first requires the right answers on a known proof
(draft-03 example 10, the same with L added to s, and with another alpha). On 2026-12-28 the executables of
cardano-node 11.1.3 (`--reference-build 11.1`), 11.2.4 (`11.2`) and 11.3.0.164 of rc-2026w51 (`leios`), and that of
12.0.0, gave the recorded verdict and output on all 4,653 fixed-size rows (`shipped-verifier.json`, with their
digests). The 27 malformed envelopes of `vectors.tsv` are not run and have no shipped verdict. Eighteen have a key or
proof of another length, which the reference's deserialisers refuse before the C function; nine have `NULL` for the
key, the proof or alpha, a null argument of the Scala function that the reference has no counterpart of.

What is run is the C function, not the Haskell `verify` that calls it. That the node calls this function is checked on
the machine code of each executable, before the rows, by a byte match: one matching direct call and no other match of
the scanned address forms in executable sections, the nearest symbol before it being the worker of
`Cardano.Crypto.VRF.Praos.verify`. A call through a stored pointer would not be seen. The call lies in local code past
that symbol's size, so the symbol alone does not show that the worker makes it; for each digest
`shipped-verifier.json` therefore records, with the call site and the target, a disassembly, made apart from the
script, that goes from the worker's entry to the call. A re-pinned reference build repeats the byte match and the rows
with the command below, which fails if either does not hold, and the disassembly as `callInspection` there says; the
results go into a new entry there. To run it for one executable, copied out of its image:

```sh
docker create --name node-copy cardano-reference-11.2.4:local true
docker cp node-copy:/opt/reference/bin/cardano-node "$OUT/cardano-node" && docker rm node-copy
docker run --rm --network none -v "$OUT/cardano-node":/node:ro -v "$PWD/fixtures/vrf":/vrf:ro \
  rust:1.99.1-bookworm sh /vrf/oracle/run-shipped.sh
```

## Provenance and licence

`crypto/src/main/java/xyz/kd5ujc/scarab/crypto/vrf/Ed25519Point.java` and `Draft03Math.java` adapt Bloxbean cardano-client-lib
(commit `45906b783973b4c44ac6883253af26bdd07bc1b4`, MIT; the full notice is `licenses/CCL-LICENSE`). The helper C
file includes internals of the Cardano libsodium fork (ISC, `licenses/sodium-LICENSE`); the library itself and its
binaries are not redistributed. The IETF draft-03 examples are public specification data. The tables and the
JSON results are our own derived data; the repository's Apache-2.0 applies to them. See `../../NOTICE` and
`../../docs/licenses.md`.

## Comparison, integrity and regeneration limits

`StrictDraft03Suite` requires exact row counts, unique IDs and exhaustive batch indices before
comparing all 2,048 original, 2,338 additional and 294 torsion outcomes and all 3,426 helper observations.
Malformed envelopes remain distinct from invalid proofs; valid outcomes include the exact 64-byte
output. The affine table is a separate arithmetic control, not 104 more accepted VRF proofs.
`sha256.json` binds the maintained data and provenance files; `evidence/sha256.json` is historical
research provenance and includes paths from the original research layout.

To verify maintained files from the repository root:

```sh
python3 - <<'PYVERIFY'
import hashlib, json, pathlib
root = pathlib.Path("fixtures/vrf")
for name, expected in json.loads((root / "sha256.json").read_text()).items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, name
PYVERIFY
```

Regeneration of the tables other than the torsion ones requires the pinned sodium source build and helper interface
documented in [`evidence/pinned-crypto-oracle.md`](evidence/pinned-crypto-oracle.md), with public inputs from the
retained JSON/TSV tables. Historical research scripts reference a private directory layout, so no complete supported
one-command regeneration is claimed. Keep original inputs/expectations intact, record a new
source/compiler/configuration/library identity and compare all IDs, lengths, verdicts and valid outputs before
adopting new evidence. No live-node contact is required for these fixtures.

The two research write-up digests in `sha256.json` include their committed public-export disclaimer
paragraphs. The original digests preceded those editorial paragraphs; both older values match the
same files with only that paragraph removed. Updating these documentation digests changes no
input, observation, algorithm source or expected result.
