# Leios testnet UTxO answers

Status: Current. Evidence for [#1596](https://github.com/KD5UJC-XYZ/scarab/issues/1596).

`answers.jsonl` holds the answer of a node of the public Leios testnet's own build (rc-2026w47, cardano-ledger
`9df9f98c`; [provenance.json](provenance.json)) to a local-state query, as `cardano-cli` printed it with
`--output-cbor-hex`. Each line names the query, the era, the input asked for and the answer's bytes (`answer`),
with the output alone (`output`), its reference script's kind and hash.

`plutusv4-reference-script` is the `GetUTxOByTxIn` answer for an output of the testnet's chain whose reference
script is PlutusV4: kind 4, written `24(h'820446450101002499')`, the script `[4, h'450101002499']`, the
always-succeeds program. A stress transaction
created the output on 2026-12-01. Scarab refused to write that answer, and closed the client's query, until
#1596. `UtxoCodecsSuite` reads the output as Dijkstra reads its outputs, keeps it as the node's store keeps it,
and requires the Dijkstra answer to be these bytes, and Babbage's and Conway's writers to refuse it.

Licence: the bytes are public chain data of the testnet, which carries no licence of its own; none is claimed
here. How they were read is in [provenance.json](provenance.json), and `NOTICE` lists them with the other captured
chain data.
