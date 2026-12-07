# Era predicates' judgments as the flat transaction checks gave them

Status: Current — the expected values of the suites that held era predicates of UTXOW and UTXO to the flat
transaction checks of `TxChecks` (ledger and node tests, `FlatChecksRecorded` and `FlatChecks`; #85). Licence:
Apache-2.0, this project's (see `NOTICE`).

Before Scarab deleted the flat predicates of `TxChecks` (`auxiliaryChecks`, `scriptsWellFormed`, `verifiedWits`,
`failedNativeScripts`, `neededWitnesses`, `minUTxO` and the others its era rules no longer call), the suites that
compared an era predicate with one of them ran once more, and each recorded, for every case it judged both ways,
what the era predicate gave after asserting that the flat check gave the same (but for the three rows named below). The era predicates that stay must
keep giving it. The recorder is the suites at `c72e414a4` (the flat checks still present; run them with the system
property `scarab.record.flat.checks` or the environment variable `SCARAB_RECORD_FLAT_CHECKS` set to a directory):
recorded twice there, each in a one-shot sbt run, to these bytes, both runs passing whole. (They were first recorded,
twice and to the same bytes, at the same suites before the branch was rebased.) A recording is written only
when every recorded test of it passed its body, its comparisons with the flat checks among them, and a recorded
test that judges nothing fails.

One file per suite, one line per judgment:

- `case`: the test's tag, `|`, the case, `#` and the place of the judgment among that test's judgments of the
  same case;
- `r`: the cell, the digest of the era value's canonical text (`FlatRecording.canonical`, as
  `fixtures/pre-conway-flat-rules` describes it), in the era's own types; no cell holds a `NonEmptyVector`, so
  that encoding's later changes do not reach them.

What each file holds:

- `era-plutus-context.jsonl`: Conway's `validateMetadata` (`metadata …` cases) and `validateScriptsWellFormed`
  (`well-formed … at <major>` cases), each the whole `Either` of the node's defect or the check, on the recorded
  Conway transactions and blocks and on crafted ones; `under another decoder` names a case judged with a decoder
  that gives no verdict for some scripts, `cached` one judged with a runnable in the annotated transaction's cache.
  The flat checks gave the same verdict and failures (in the flat form each era failure projects to) or defect;
- `era-utxow.jsonl`: Conway's `validateVerifiedWits` on each recorded Conway transaction, by its id; the flat
  check reported the same keys;
- `allegra-timelock.jsonl`: Babbage's `validateFailedBabbageScripts` at Conway on the preprod transaction, by the
  scripts needed; the flat check gave the same failure;
- `alonzo-plutus-context.jsonl`, `babbage-plutus-context.jsonl`, `alonzo-plutus-context-refusals.jsonl` and
  `babbage-plutus-context-refusals.jsonl`: the keys `getWitsVKeyNeeded` asks to sign each case (`wits <case>`,
  `delegated` under a genesis delegation of a proposed update), which the flat UTXOW's `neededWitnesses` asked
  too;
- `alonzo-types.jsonl`: Alonzo's `getMinCoinTxOut` of each recorded and crafted output, by its bytes;
  `shelley-pparams.jsonl`: Mary's, by the minimum UTxO value and the output's place in the sweep; the flat
  `minUTxO` gave the same.

What the era predicates gave alone: three rows of `era-plutus-context.jsonl` were recorded without the flat check
giving the same. `metadata-no-hash|metadata no hash under another decoder#0` is Conway's `MissingTxBodyMetadataHash`
for auxiliary data without its hash whose script the decoder gives no verdict for, the reference's order; the flat
check read the scripts first and gave the node's defect there, a difference its test asserted. The two
`cache-hit|...` rows judge a script whose runnable is in the annotated transaction's cache, with a binary of its own,
and the same without it: the flat check, which has no such cache, ran on the transaction's own binary both times and
its result was discarded; the era's cached binary gave the defect and its uncached control passed. The tests assert
each of these values as well.

What a row's key names: the row is held to the case its key names, which pins the request only as far as the key
does. The keys of `alonzo-types.jsonl` are each output's own bytes (the recorded preview outputs come from
`fixtures/preview/alonzo-txs.hex` and `fixtures/preview/alonzo-first-20.hex`), so those rows reproduce the output
input; `getMinCoinTxOut` also takes the suite's protocol parameters. The keys of `era-utxow.jsonl` are each transaction's body id, which leaves its witnesses
out; those of `shelley-pparams.jsonl` are the minimum and the output's place in the suite's sweep, not its bytes; the
others name the suite's case. A request changed under the same key, which only a change of the suite can make, can
leave its row as it was; the cells hold the results whole.

A digest is the first 16 hex digits of the SHA-256 of the bytes it names.
