# BLS12-381 operations, as the reference answers them

4,446 expressions over the 19 BLS12-381 builtins (`requests.jsonl`) and what the unmodified
`PlutusCore.Crypto.BLS12_381` modules of plutus 1.70.0.0 (`507cab8cf6192e5143f12be5b2d3005a2928dc6d`, over blst 0.3.15)
answer (`answers.jsonl`, the same ids in the same order): the compressed point, the boolean, or the refusal. Issue
[#2056](https://github.com/KD5UJC-XYZ/scarab/issues/2056).

- `requests.jsonl` and `corpus.json` (seed and counts) are written by `BlsCorpus` in the test tree of `uplc`: 3,446 named
  cases (`BlsEdgeCases`) and 1,000 random ones. The ids say what a case is for. Encodings, and the known answers of 3,296 named cases, come from `BlsCurve`, plain
  integer arithmetic, not from a BLS library.
- `answers.jsonl`, `manifest.json` and `provenance.json` are written by the
  [oracle's driver](../../../scripts/oracle/plutus/bls/README.md), which has the format, the pins and how to run it.

To write the requests again, in the JDK image, and then record the answers on the host:

```sh
bash scripts/sbtw 'tools/runMain xyz.kd5ujc.scarab.uplc.BlsOracleCorpusMain fixtures/reference/plutus-bls'
python3 -I scripts/oracle/plutus/bls/run.py --evidence <a directory outside the checkout>
```

`BlsOracleSuite` holds the Scarab VM's operations to every answer, `ScalusBlsThreeWaySuite` Scalus's. Each case is replayed
twice: with every node of its expression computed afresh, and with equal expressions computed once and their value used
again, and then compares each value with a fresh one, which finds a library that writes to its operands (the `reuse` cases
are for that).

What it does not show: a script's verdict or budget (the scripts of `ScalusBlsThreeWaySuite` compare those between the two
machines); a Miller loop's bytes, which two correct libraries may represent differently, so only `finalVerify` tells two
results apart; or that blst is right where all of its users agree, except for the named cases that carry an answer computed
without it. Synthetic cases, no chain data; Apache-2.0, as the repository.
