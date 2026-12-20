# Block judgments of Shelley to Babbage as the flat block path gave them

Status: Current — the expected values of `ShelleyEraBbodySuite`, `AllegraEraBbodySuite`, `MaryEraBbodySuite`,
`AlonzoBbodySuite` and `BabbageBbodySuite` (node, `PreAlonzoBbodySuite` and `PreConwayBbodySuite`; #85). Licence:
Apache-2.0, this project's (see `NOTICE`).

Before Scarab deleted its flat block path (`EraBlock.body` and the flat `ShelleyBbody`, which the node applied the
blocks of Shelley to Babbage with before stage 5's switch), the suites that held the era runs of those eras to it ran
once more, and each recorded, for every block it judged, what the era side gave after asserting that the flat side
gave the same. The era side that stays must keep giving it. The recorder is the suites at `e58358028` (the
commit that added them, on main `32c6b65f3`, the flat block path still present; run them with
`SCARAB_RECORD_FLAT_BLOCKS` set to a directory), with the state digest of `FlatBlockRecordings` as it is now
(the state's canonical text and each output's address as read added to it): recorded twice, to the same bytes.

One file per suite, `pre-alonzo-bbody-<era>.jsonl` and `pre-conway-bbody-<era>.jsonl`, one line per judgment:

- `case`: the test's tag, `|`, the case (its block and the reference build it was judged under), `#` and the
  place of the judgment among that test's judgments of the same case (a test that judges one case twice, on
  another state, records both).
- `r`: the cells, separated by spaces. `PreAlonzoBbodySuite`'s one cell is the block run's verdict as the
  node applied the block. `PreConwayBbodySuite`'s first is that verdict; then BBODY's own under the validation
  `All`, then `NonStatic` (`-` where the run stopped before a verdict); its `case-files` test records instead
  the `--plutus-cases` files the run's observations wrote, each `name:digest`, in name order.

A cell is:

- `A:<state>:<made>` for an admitted block (and `:<counters>` in `PreConwayBbodySuite`'s first cell): the digest
  of the ledger state after it, the digest of the blocks made, and the phase-2 counters
  `succeeded/failed/scripts/integrityChecked`;
- `R:<failure>` for a refused block: the failure the flat rules gave, which is the era run's last recorded
  failure, in the form the suite compares (`Ledgers` for one of LEDGERS's, else the block failure);
- for a run stopped by a defect of the rules below BBODY before any failure, where the flat rules refused the
  block for that defect: `S:<digest>` in `PreAlonzoBbodySuite`, `R:S<digest>` in `PreConwayBbodySuite`, the
  digest of the defect's text; and `H:<failure>:<digest>` for such a defect after failures.

Three judgments under `11.2` (the `chains` cases of `fixtures/eras` block 55 and `fixtures/chain-dep` block 54 in
`pre-alonzo-bbody-shelley.jsonl`, and Preview block 16 in `pre-conway-bbody-alonzo.jsonl`) were recorded as the defect
that stopped a pool's registration while Scarab did not follow that build's rules. Since it follows them (#1002), their
cells are those the flat block path gave on the same blocks under `11.1`, copied from this recording's own `11.1`
rows: 11.2.4's POOL registers a pool as 11.1.3's does. They are the only edits since the recording.

A digest is the first 16 hex digits of the SHA-256 of the bytes it names. The ledger state's bytes are the
Haskell state's encoding of the ledger state in the 11.1 layout at protocol version 9 (the empty place of a voting key
that a pool has in the 11.2 layout taken as the 11.1 layout's absent one), then the node's UTxO set
as text, every field its equality compares (each change with its block number, each output in the Haskell
state's encoding, as the bytes it was read from, with its reference script and its address as read, the stake,
the counts and stamps), then the state's canonical text (every field its equality compares, each map's entries
and set's elements sorted: what the encoding drops or omits among them, such as a pool's BLS key and the stored
parameters' fields out of the era). The blocks made are each
pool's key hash and count, in order.
