# Transaction judgments of Shelley to Babbage as the flat transaction rules gave them

Status: Current — the expected values of the suites that held the era rules of Shelley to Babbage to the flat
transaction rules (node and ledger tests, `FlatRulesRecorded`; #85). Licence: Apache-2.0, this project's (see
`NOTICE`).

Before Scarab deleted its flat transaction rules (the flat LEDGER, LEDGERS, UTXOW, UTXO, UTXOS, PPUP and DELEGS of
Shelley to Babbage, `rules.ShelleyLedger` and below), the suites that held the era rules to them ran once more, and
each recorded, for every case it judged both ways, what the era rules gave after asserting that the flat rules gave
the same. The era rules that stay must keep giving it. The recorder is the suites at `622a03565` (the second
recorder, after #1704's review, on the first's state `cd852885d` with the flat legs restored by `39af22233`, the
flat rules still present; run them with the system property `scarab.record.flat.rules` or the environment variable
`SCARAB_RECORD_FLAT_RULES` set to a directory): recorded twice, each in a JVM of its own, to the same bytes. A
suite's rows are written only when every recorded test of the suite passed, its comparisons with the flat rules
among them, and a recorded test that judges nothing fails.

One file per suite (an era's suite of an abstract one has a file of its own), one line per judgment:

- `case`: the test's tag, `|`, the case (its name, and where the suite judges it under several reference builds and
  validation policies, the build and the policy), `#` and the place of the judgment among that test's judgments of
  the same case.
- `r`: the cells, separated by spaces.

A cell is:

- `R:<failures>` for a refusal: the cell of the era rules' failures, whole and in order, in the era's own types
  (not the flat form the suites compared them in); in the LEDGER suites, `:B:<bytes>` after it, the digest of the
  era encoder's (`LedgerFailureCbor`) refusal, or `:V:<cell>` where it gives none; in the UTXOW suites of Alonzo and
  Babbage, a second cell after it: each missing redeemer's purpose in its stored form (its index, and a spending
  purpose's input with the output it resolves to) with the script hash, the projection the flat comparison held;
- `A:<state>:<more>...` for an admission: the state after it, then the events the era rules told and, where the
  suite counts them, the phase-2 counters. A ledger state's digest is the flat block recordings'
  (`fixtures/pre-conway-flat-blocks`: its Haskell encoding, the node's UTxO set whole, its canonical text);
  another state's (UTXO's, UTXOW's, DELEGS's certificate state) is its cell; PPUP's is the stored governance
  state its era state writes back to (`ShelleyGovStateRecord.toStored`), each proposal's stored bytes among it, as
  the flat comparison held it;
- `V:<cell>` for any other value the era side gave (a mempool's ledger state; the Alonzo balances' value consumed,
  value produced and minimum fee, the era's in their stored forms, once equal to the flat UTXO's), `B:<digest>` for the bytes of a refusal the node sends, `-` for none;
- `G<n>:<digest>` for a sweep recorded as one row (`recordedGroup`): the digest of its `n` judgments' keys and cells
  in order, one per line.

What the flat rules gave too, and what the era rules gave alone. The flat rules gave the same verdict, failures
(in the flat form each era failure projects to) and state as each `R:` and `A:` cell's first part; the parts
they had no counterpart of were recorded as the era rules gave them, once the rest agreed:

- the events in `A:` cells (the flat rules told none), and the counters where the flat rules kept them alike;
- a `:B:` cell where the flat encoder had no encoding of the failures (where it had one, the two were equal);
- `alonzo-utxo.jsonl`'s `missing input` row: the flat rules gave those failures and, before them, a
  translation failure of the scripts' context, a Gap of the flat UTXOS that Alonzo's UTXOS does not record;
- `mempool-intervention.jsonl`'s row: the era pool's reply, which nests the failure as the reference does,
  the flat pool's ending in the same bytes after another nesting;
- `delegs-corpus-*.jsonl`'s `certificates` rows: counts of the certificates judged;
- `earlier-mempool.jsonl`'s `case` rows: the era pool's reply, which the suite holds to the reference's bytes.

A failure of a script holds its cause's term (`Cause`), whose text is `Cause` alone: the cells do not tell two
terms apart, as the flat comparison, which compared a cause without its term, did not.

A cell of a value is the digest of its canonical text (`FlatRecording.canonical`): every piece delimits itself, a
leaf by its text's length, a collection by its kind and size (a map's entries and a set's elements sorted, a
sequence in its order), a case class by its name, arity and fields; a script with its context is the request the
evaluator is given (`PlutusWithContext.evalRequest`: the script, its arguments as data whole, the cost model, the
budget); a value with no text of its own fails the recording. A ledger state's digest takes that canonical text
too (the flat block recordings keep the comma-joined one they were made with). A digest is the first 16 hex digits
of the SHA-256 of the bytes it names.

Against the first recording (`cd852885d`, the fixtures of `2289de020`): the same 34 files and 9,107 rows, with
the same keys, the same verdicts (`R`, `A`, `V`, `B`, `G` and their counts) and the same refusal bytes. Every
digest of a value changed, as the canonical text did; the UTXOW files' refusal rows gained the missing
redeemers' column.
