# 0007. Era-indexed state: phantom eras, a closed witness and match types

- **Status**: Accepted
- **Date**: 2026-10-15
- **Design**: [ledger-state mirror](../design/ledger-mirror.md)

## Context

Haskell's ledger indexes its state by era with type families (`CertState era`, `GovState era`, …), so a
rule for one era cannot touch another era's data. A spike checked whether Scala 3.3 can express the same.

## Decision

Eras are phantom types; `ShelleyBasedEra[E]` is a closed enum witness; era-dependent parts are match
types (`CertState[E]`, `GovState[E]`, …) that reduce under the witness's GADT refinement, with no casts.
Conventions the encoding imposes: the era is given explicitly to `apply`/`copy` of era-generic case
classes; `Eq`/`Show` of era-generic composites are hand-written over the witness; one Monocle `Focus` per
concrete case class, composed with `andThen`; one match-type case per era.

## Consequences

- Reading another era's field, or calling an era's rule with another era's state, does not compile.
- Adding an era (Dijkstra) makes the compiler list every place that must handle it.
- The same pattern extends to consensus and transactions ([#85](https://github.com/KD5UJC-XYZ/scarab/issues/85)).

## Amendment (2026-11-14): era-specific types, no inter-era generics

Decided by the owner on 2026-11-14 for the era-typing work ([#85](https://github.com/KD5UJC-XYZ/scarab/issues/85))
and forging in every Shelley-based era ([#544](https://github.com/KD5UJC-XYZ/scarab/issues/544)). This is the
adopted design. The code reaches it in stages, and until a stage lands the constructs it removes stay in use.

1. **What stays.** Everything that keeps an operation inside one era, as this ADR chose:
   - phantom eras;
   - match types with one case per era (`CertState[E]` selects the certificate state of era `E`);
   - type classes with instances per era;
   - `EraNes.InEra[E]`, which holds the state of the era the chain is in together with that era's witness.
2. **No inter-era generics.** These are not used:
   - evidence that groups eras so that one implementation serves the group (`PreConway[E]`);
   - grouped shape witnesses (`ShelleyShapes`, `ConwayShapes`, `EraShape`), whose removal supersedes part of
     [ADR 0026](0026-scala-3-9.md#amendment-2026-11-14-the-shape-proofs-are-superseded);
   - behaviour chosen by comparing eras at run time (`ShelleyBasedEra.atLeast`);
   - one record for every era's transaction, whose fields are optional by era (`TxBody`, `Witnesses`, `Tx`,
     and `TxOut` outside its role as the storage form, item 4).
3. **Behaviour from the reference's classes.** Era-dependent behaviour comes from type classes named after
   the reference's (cardano-ledger f649f975: `ShelleyEraTxBody`, `AllegraEraTxBody`, `AlonzoEraTxBody`,
   `AlonzoEraTxWits`, `BabbageEraTxBody`, `BabbageEraTxOut`, `ConwayEraTxBody` and the rest). Each has an
   instance at exactly the eras where the reference has one. A rule asks for the capability it uses, so an
   era without it does not compile.
4. **Transactions per era.** Transaction bodies, witness sets, auxiliary data, outputs and whole
   transactions are types of their era, as the reference's are, so a transaction of one era cannot be given
   where another era's is expected. Outputs are included. The persisted format does not change: stored
   outputs keep today's storage form, the flat `TxOut`, and its fingerprints. Any change to it is put to the
   owner first, and then follows [ADR 0006](0006-versioned-formats-migrate-on-open.md).
5. **The witness is for unpacking and routing.** `ShelleyBasedEra[E]` stays as the runtime proof of an era.
   It unpacks an era known only at run time (an era tag read from bytes, a snapshot, a hard fork), and an
   exhaustive match on it routes to that era's own code. It is never used to compare eras.
6. **Consensus parameters per era.** Consensus parameters are given per era, as the reference gives a
   `PartialConsensusConfig` per era. One example is the window after which the candidate nonce is frozen:
   the stability window (⌈3k/f⌉) up to Babbage, and the randomness stabilisation window (⌈4k/f⌉) in Conway
   and Dijkstra (ouroboros-consensus 82ecba329 `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:787-799`
   for Babbage, `:816-818` for Conway, `:835-837` for Dijkstra). The intended constraint has two parts:
   - a header and the consensus configuration that checks it share one era parameter, and the
     configuration's window is built only from the reference's choice for that era;
   - the two windows are distinct types. This prevents mixing the two kinds of window, but on its own it
     does not prove the era is right.
7. **What era typing does not establish stays a runtime check:**
   - predicates over transaction contents, ledger state, time and the parameters in force (validity
     intervals, inputs present, fees, value conservation, size and unit limits);
   - a protocol-version gate inside an era (the reference's `hardfork*` predicates);
   - a check that depends on the network or on the configured reference build;
   - matching an era tag read from bytes against the era the chain is in.

   Some of these could be carried by other refined types; an era index alone does not carry them.
8. **Every era has its own types, and the sharing is mirrored underneath.** Where the reference shares one
   type across eras with the era as a parameter (`ShelleyTxOut era` for Shelley, Allegra and Mary), each era
   still has its own nominal type, an opaque type defined in that era's types file (`ShelleyTxOut`,
   `AllegraTxOut`, `MaryTxOut`). The shared representation is parameterised by what differs between the eras, not by the era.
   For example, `ShelleyTxOutRep[AdaValue]` sits behind the Shelley and Allegra outputs and
   `ShelleyTxOutRep[MultiAssetValue]` behind Mary's, as the reference's `Value era` is `Coin` or `MaryValue`.
   Fields therefore have concrete types. A value moves between eras only through an explicit translation, as
   the reference's `TranslateEra` does, or when a stored output is read into the era that reads it, as the
   reference's table decoding does (`indexedUnpackM`, ouroboros-consensus 82ecba329
   `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Ledger.hs:170-187`).
   The bytes are the reference's.
9. **Each era names its complete rule set.** A rule the reference shares across eras (Mary's UTXO is
   Allegra's) is written once and asks for the reference's capability class. Each era names every one of its
   rules in a rule set of its own (`EraRules[E]`), and the compiler checks the set is complete, so no era
   falls through to a shared default. Predicate failure types get per-era names in the same way.
10. **Certificates are per era**, as the reference's `TxCert era` is (`ShelleyTxCert` up to Babbage,
    `ConwayTxCert` in Conway, `DijkstraTxCert` in Dijkstra at cardano-ledger 9df9f98c). Each era's
    transaction body carries its own certificate type.

The work lands on one feature branch and reaches `main` stage by stage. The accumulation of predicate
failures in the reference's order ([#412](https://github.com/KD5UJC-XYZ/scarab/issues/412)) is done after
the rule rewrite, in a change of its own.

## Amendment (2026-12-06): `PreConway[E]` removed

`PreConway[E]`, the evidence that grouped Shelley to Babbage behind one implementation (item 2 of the
amendment of 2026-11-14), is removed with the flat transaction rules that used it (`rules.ShelleyLedger`,
`ShelleyUtxo`, `ShelleyCerts`, `Utxo` and `UtxoTests`; [#85](https://github.com/KD5UJC-XYZ/scarab/issues/85),
stage 5 slice 13b). Each era from Shelley to Babbage is judged by its own rules on its own types
(`ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/`: `ShelleyUtxo`, `AllegraUtxo`, `AlonzoUtxo`, `BabbageUtxo` and the rest, each generic in
its era over the reference's classes). A test that needs the state of one of those eras as Shelley's asks
for the state family's equality at a concrete era (`CertState[E] =:= ShelleyCertState`,
`GovState[E] =:= ShelleyGovState`, `InstantStake[E] =:= ShelleyInstantStake`), which reduces there. The
instant-stake updaters and the Shelley certificate-state changes the genesis registers its staking keys with
stay, unchanged (`rules/InstantStake.scala`, `rules/ShelleyCertOps.scala`).

## Amendment (2026-12-07): `ShelleyBasedEra.atLeast` removed

`ShelleyBasedEra.atLeast`, the run-time era-order comparison prohibited by item 2 of the amendment of
2026-11-14, is removed ([#85](https://github.com/KD5UJC-XYZ/scarab/issues/85), stage 5 slice 13c).
Its last caller, `ProtocolParams.update` (key 17: `coinsPerUTxOWord` in Alonzo and legacy stored
updates in Shelley to Mary — wire decoders reject key 17 before Alonzo — and `coinsPerUTxOByte` from
Babbage onward), now matches exhaustively on `ShelleyBasedEra[E]`, so adding an era forces the compiler
to check that site as well. Decoder-version checks (`DecoderVersion.atLeast`, mirroring
`ifDecoderVersionAtLeast`) are unchanged.

## Amendment (2026-12-07): grouped shape witnesses removed

The grouped shape witnesses (`ShelleyShapes`, `ConwayShapes`, `EraShape`, `GovShape`, `FlatGov`, and
`ShelleyBasedEra.{shapes, cert, accounts, instantStake, gov, stashedAvvm}`), superseded by item 2 of the
amendment of 2026-11-14 and [ADR 0026](0026-scala-3-9.md#amendment-2026-11-14-the-shape-proofs-are-superseded),
are removed ([#85](https://github.com/KD5UJC-XYZ/scarab/issues/85), stage 5 slice 13d, following the separate
byte-identical storage-format pull request [#1714](https://github.com/KD5UJC-XYZ/scarab/pull/1714)). Every
era-generic caller now matches exhaustively on `ShelleyBasedEra[E]` (one branch per era where match-type
reduction is required), takes concrete family equalities (`CertState[E] =:= ConwayCertState`), or uses the
per-era `EmptyGov[E]` type class (defined for Shelley through Conway).
