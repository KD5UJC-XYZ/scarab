// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.{NonEmptyChain, NonEmptyList, NonEmptyMap, NonEmptySet}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.ledger.{Address, TxIn}
import xyz.kd5ujc.scarab.ledger.era.{
  GovAction,
  Mismatch,
  PParamsUpdate,
  ProposalProcedure,
  Relation,
  StoredTxOut,
  ValidityInterval
}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.AccountBalanceInterval
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  Coin,
  Conway,
  Credential,
  DeltaCoin,
  Dijkstra,
  EpochNo,
  Guard,
  KeyRole,
  Network,
  ProtVer,
  ShelleyBasedEra
}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellStateCodecs, NodeOrders, Versions}

/** Dijkstra's `ApplyTxError` written from the era's failures (`newtype ApplyTxError DijkstraEra =
  * DijkstraApplyTxError (NonEmpty (DijkstraMempoolPredFailure DijkstraEra))`, its `EncCBOR` the
  * list's, `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:112-115`, cardano-ledger 8261c3ff,
  * the ledger of the Leios build), each failure by the `EncCBOR` instance of its type, constructor
  * by constructor (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/`), at Dijkstra's version
  * (`Versions.eraLow`, 12), in the hard-fork combinator's wrapper (Dijkstra's index, 7): the reason
  * item of `MsgRejectTx` for a Dijkstra transaction the node refuses (`encodeNodeToClient` of
  * `SL.ApplyTxError era`, `toEraCBOR @era`, `Shelley/Node/Serialisation.hs:419-420`, inside
  * `encodeEitherMismatch` 's list of one, `HardFork/Combinator/Serialisation/Common.hs:540-549`,
  * ouroboros-consensus ee9649b0).
  *
  * Dijkstra writes every `Mismatch` as its record (`To mm`, `[supplied, expected]`,
  * `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:861-866`, cardano-ledger 8261c3ff),
  * where Conway writes several in line. A constructor of a SUB rule has the payload of the
  * top-level rule's constructor of the same name, under the SUB rule's own tag; SUBLEDGERS,
  * SUBCERTS and the SUB rules over DELEG, POOL, GOVCERT and GOV add no tag of their own (`encCBOR
  * (SubLedgerFailure e) = encCBOR e`, `SubLedgers.hs:71-77`; `deriving newtype EncCBOR`,
  * `SubCerts.hs:71-75`, `SubDeleg.hs:50-51`, `SubPool.hs:49-50`, `SubGovCert.hs:53-55`,
  * `SubGov.hs:43-44`). A failure whose fields do not depend on the era and that Conway writes the
  * same way is written by [[ConwayFailureCbor]]: GOV's, DELEG's and UTXOS's tag mismatch
  * (`Conway/Rules/` `Gov.hs`, `Deleg.hs`, `Utxos.hs`, whose `EncCBOR` instances are those of
  * f649f975, the pin [[ConwayFailureCbor]] cites, at 8261c3ff but for DELEG's tag 2, renamed and
  * written the same).
  *
  * A failure has no bytes ([[Unencodable]]) where the node has no writer of a value it holds
  * ([[NotEncoded]]: a Dijkstra purpose with its item, a Dijkstra script context's error), or where
  * a script's failure cannot be described ([[RefusalPresentationError]]).
  */
object DijkstraFailureCbor:
  import FailureCbor.{
    govActionId,
    hashSet,
    list,
    map,
    maybe,
    maybeHash,
    rewardAccount,
    set,
    txIn,
    txOut
  }
  import NodeOrders.given

  private type W = CborOut

  /** Sets and maps are written at Dijkstra's version. */
  private given ProtVer = Versions.eraLow(ShelleyBasedEra.SDijkstra)

  /** What the node has no writer of yet: values of Dijkstra's that Conway's writers do not take. */
  enum NotEncoded extends DomainError:
    /** UTXOW's `MissingRedeemers`: each purpose with its item (`EncCBORGroup (DijkstraPlutusPurpose
      * AsItem era)`, `Dijkstra/Scripts.hs:190-200`, cardano-ledger 8261c3ff), a certificate among
      * them.
      */
    case Purposes(failure: DijkstraUtxowPredFailure[Dijkstra])

    /** SUBUTXOW's `SubMissingRedeemers`, as UTXOW's. */
    case SubPurposes(failure: DijkstraSubUtxowPredFailure[Dijkstra])

    /** UTXOS's `CollectErrors`, whose contexts' errors are Dijkstra's (`DijkstraContextError`). */
    case Collection(failure: ConwayUtxosPredFailure[Dijkstra])

    def message: String = this match
      case Purposes(f)    => s"no Dijkstra encoding of the purposes of $f"
      case SubPurposes(f) => s"no Dijkstra encoding of the purposes of $f"
      case Collection(f)  => s"no Dijkstra encoding of the collection errors of $f"

  /** Why a failure has no bytes. */
  type Unencodable = NotEncoded | ConwayFailureCbor.Unencodable

  type Result[A] = Either[Unencodable, A]

  /** The reason item of `MsgRejectTx` for a refused Dijkstra transaction: `[[7, [failures]]]`, the
    * hard-fork combinator's `ApplyTxErr` of Dijkstra's index and the list of MEMPOOL's failures in
    * the order the rules gave them.
    */
  def applyTxError(failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]]): Result[Bytes] =
    failures.traverse(mempool).map { encoded =>
      build { w =>
        w.array(1).array(2).uint(Era.Dijkstra.index)
        list(w, encoded.toChain.toVector)(raw)
      }
    }

  // ---- helpers

  /** A constructor's fields after its tag (`Sum c tag !> To a !> To b`): how many, and their
    * writer.
    */
  private final case class Fields(count: Int, write: W => Unit)

  private object Fields:
    val none: Fields = Fields(0, _ => ())
    def one(a: W => Unit): Fields = Fields(1, a)
    def two(a: W => Unit, b: W => Unit): Fields = Fields(2, w => { a(w); b(w) })
    def three(a: W => Unit, b: W => Unit, c: W => Unit): Fields =
      Fields(3, w => { a(w); b(w); c(w) })
    def bytes(b: Bytes): Fields = one(raw(_, b))

  /** `[tag, fields...]`. */
  private def sum(tag: Int, fields: Fields): Bytes = build { w =>
    w.array(fields.count + 1).uint(tag); fields.write(w)
  }

  /** `Sum c tag !> To x`: `[tag, x]`, `x` already written. */
  private def wrap(tag: Int)(payload: Bytes): Bytes = sum(tag, Fields.bytes(payload))

  private def build(body: W => Unit): Bytes = CborOut.build(body)

  private def raw(w: W, b: Bytes): Unit = { w.raw(b); () }

  /** `To mm`: `[supplied, expected]`. */
  private def mismatch[R <: Relation, A](m: Mismatch[R, A])(each: (W, A) => Unit): W => Unit =
    w => { w.array(2); each(w, m.supplied); each(w, m.expected) }

  private def coin(w: W, c: Coin): Unit = { w.integer(c.value); () }

  private def delta(w: W, d: DeltaCoin): Unit = { w.int(d.value); () }

  private def natural(w: W, n: BigInt): Unit = { w.uint(n); () }

  private def size(w: W, n: Long): Unit = { w.int(n); () }

  private def network(w: W, n: Network): Unit = { w.uint(n.wire); () }

  private def credential[R <: KeyRole](w: W, c: Credential[R]): Unit =
    FailureCbor.put(w, c)(using HaskellStateCodecs.credential[R]); ()

  private def accounts(w: W, as: Iterable[AccountAddress]): Unit =
    set(w, as.map(Convert.rewardAccountBack).toSet)(rewardAccount); ()

  private def accountMap[V](w: W, m: Map[AccountAddress, V])(each: (W, V) => Unit): Unit =
    map(w, m.map((a, v) => Convert.rewardAccountBack(a) -> v))(rewardAccount, each); ()

  private def epoch(w: W, e: EpochNo): Unit =
    FailureCbor.put(w, e)(using HaskellStateCodecs.epochNo); ()

  private val stored = StoredTxOut.dijkstra

  private def output(w: W, o: xyz.kd5ujc.scarab.ledger.era.TxOut[Dijkstra]): Unit =
    txOut(w, stored.toStored(o)); ()

  /** `EncCBOR MaryValue` (`Mary/Value.hs:369-377`, cardano-ledger 8261c3ff): the coin is `Coin` 's
    * `encodeInteger` (`Coin.hs:93-106`), a bignum past 2^64 - 1, as a computed total (the produced
    * side of `ValueNotConservedUTxO`, a collateral balance) may be; not the stored output's word.
    */
  private def value(w: W, v: xyz.kd5ujc.scarab.ledger.era.Value[Dijkstra]): Unit =
    raw(w, xyz.kd5ujc.scarab.ledger.era.EncCBOR.multiAssetValue.encCBOR(v).bytes)

  private def units(w: W, u: xyz.kd5ujc.scarab.plutus.ExUnits): Unit =
    w.array(2).integer(u.mem).integer(u.steps); ()

  // ---- MEMPOOL

  /** `EncCBOR (DijkstraMempoolPredFailure era)` (`Dijkstra/Rules/Mempool.hs:112-122`,
    * cardano-ledger 8261c3ff): LEDGER's failure, 1; the mempool's text, 2; all inputs spent, 3.
    */
  def mempool(f: DijkstraMempoolPredFailure[Dijkstra]): Result[Bytes] = f match
    case DijkstraMempoolPredFailure.LedgerFailure(l) => ledger(l).map(wrap(1))
    case DijkstraMempoolPredFailure.MempoolFailure(problem) =>
      Right(sum(2, Fields.one(w => { w.text(problem.message); () })))
    case DijkstraMempoolPredFailure.AllInputsAreSpent() => Right(sum(3, Fields.none))

  // ---- LEDGER

  /** `EncCBOR (DijkstraLedgerPredFailure era)` (`Dijkstra/Rules/Ledger.hs:249-261`, cardano-ledger
    * 8261c3ff): tags 1 to 6, the treasury's and the reference scripts' mismatches `To mm`.
    */
  def ledger(f: DijkstraLedgerPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraLedgerPredFailure.*
    f match
      case DijkstraUtxowFailure(u)           => utxow(u).map(wrap(1))
      case DijkstraEntitiesFailure(e)        => entities(e).map(wrap(2))
      case DijkstraGovFailure(g)             => gov(g).map(wrap(3))
      case DijkstraTreasuryValueMismatch(m)  => Right(sum(4, Fields.one(mismatch(m)(coin))))
      case DijkstraTxRefScriptsSizeTooBig(m) => Right(sum(5, Fields.one(mismatch(m)(size))))
      case DijkstraSubLedgersFailure(s)      => subLedgers(s).map(wrap(6))

  // ---- UTXOW and SUBUTXOW

  private def hashes(hs: NonEmptySet[Bytes]): Fields =
    Fields.one(w => { hashSet(w, hs.toSortedSet); () })

  private def witnesses(keys: NonEmptyList[Bytes]): Fields =
    Fields.one(w => { list(w, keys.toList)(FailureCbor.hash); () })

  private def bytes(h: Bytes): Fields = Fields.one(w => { w.bytes(h); () })

  private def metadataHashes(m: Mismatch[Relation.RelEQ, Bytes]): Fields =
    Fields.one(mismatch(m)((k, h) => { k.bytes(h); () }))

  private def datums(missing: NonEmptySet[Bytes], received: Set[Bytes]): Fields =
    Fields.two(w => { hashSet(w, missing.toSortedSet); () }, w => { hashSet(w, received); () })

  private def viewHashes(m: Mismatch[Relation.RelEQ, Option[Bytes]]): Fields =
    Fields.one(mismatch(m)((k, h) => { maybeHash(k, h); () }))

  private def inputs(ins: NonEmptySet[TxIn]): Fields =
    Fields.one(w => { set(w, ins.toSortedSet)(txIn); () })

  private def redeemers(
      ps: NonEmptyList[xyz.kd5ujc.scarab.ledger.era.PlutusPurpose[
        xyz.kd5ujc.scarab.ledger.era.AsIx,
        Dijkstra
      ]]
  ): Fields =
    Fields.one(w => {
      list(w, ps.toList)((k, p) => { k.array(2).uint(p.tag).uint(p.ix.value); () }); ()
    })

  private def integrity(
      m: Mismatch[Relation.RelEQ, Option[Bytes]],
      expected: Option[Bytes]
  ): Fields =
    Fields.two(
      mismatch(m)((k, h) => { maybeHash(k, h); () }),
      w => { maybeHash(w, expected); () }
    )

  private def guards(cs: NonEmptySet[Credential[Guard]]): Fields =
    Fields.one(w => { set(w, cs.toSortedSet)(credential); () })

  /** `EncCBOR (DijkstraUtxowPredFailure era)` (`Dijkstra/Rules/Utxow.hs:387-414`, cardano-ledger
    * 8261c3ff): tags 0 to 20; each hash set a set, the metadata hashes' and the view hashes'
    * mismatches `To mm`, the integrity hash's `To mm` before the bytes it is over.
    */
  def utxow(f: DijkstraUtxowPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraUtxowPredFailure.*
    f match
      case UtxoFailure(u)                           => utxo(u).map(wrap(0))
      case InvalidWitnessesUTXOW(ks)                => Right(sum(1, witnesses(ks)))
      case MissingVKeyWitnessesUTXOW(hs)            => Right(sum(2, hashes(hs)))
      case MissingScriptWitnessesUTXOW(hs)          => Right(sum(3, hashes(hs)))
      case ScriptWitnessNotValidatingUTXOW(hs)      => Right(sum(4, hashes(hs)))
      case MissingTxBodyMetadataHash(h)             => Right(sum(5, bytes(h)))
      case MissingTxMetadata(h)                     => Right(sum(6, bytes(h)))
      case ConflictingMetadataHash(m)               => Right(sum(7, metadataHashes(m)))
      case InvalidMetadata()                        => Right(sum(8, Fields.none))
      case ExtraneousScriptWitnessesUTXOW(hs)       => Right(sum(9, hashes(hs)))
      case MissingRedeemers(_)                      => Left(NotEncoded.Purposes(f))
      case MissingRequiredDatums(missing, received) => Right(sum(11, datums(missing, received)))
      case NotAllowedSupplementalDatums(unallowed, acceptable) =>
        Right(sum(12, datums(unallowed, acceptable)))
      case PPViewHashesDontMatch(m)          => Right(sum(13, viewHashes(m)))
      case UnspendableUTxONoDatumHash(ins)   => Right(sum(14, inputs(ins)))
      case ExtraRedeemers(ps)                => Right(sum(15, redeemers(ps)))
      case MalformedScriptWitnesses(hs)      => Right(sum(16, hashes(hs)))
      case MalformedReferenceScripts(hs)     => Right(sum(17, hashes(hs)))
      case ScriptIntegrityHashMismatch(m, e) => Right(sum(18, integrity(m, e)))
      case MissingRequiredGuards(cs)         => Right(sum(19, guards(cs)))
      case MalformedGuardDatums(cs)          => Right(sum(20, guards(cs)))

  /** `EncCBOR (DijkstraSubUtxowPredFailure era)` (`Dijkstra/Rules/SubUtxow.hs:288-313`,
    * cardano-ledger 8261c3ff): tags 0 to 17, each payload UTXOW's.
    */
  def subUtxow(f: DijkstraSubUtxowPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraSubUtxowPredFailure.*
    f match
      case SubUtxoFailure(u)                      => subUtxo(u).map(wrap(0))
      case SubInvalidWitnessesUTXOW(ks)           => Right(sum(1, witnesses(ks)))
      case SubMissingVKeyWitnessesUTXOW(hs)       => Right(sum(2, hashes(hs)))
      case SubScriptWitnessNotValidatingUTXOW(hs) => Right(sum(3, hashes(hs)))
      case SubMissingTxBodyMetadataHash(h)        => Right(sum(4, bytes(h)))
      case SubMissingTxMetadata(h)                => Right(sum(5, bytes(h)))
      case SubConflictingMetadataHash(m)          => Right(sum(6, metadataHashes(m)))
      case SubInvalidMetadata()                   => Right(sum(7, Fields.none))
      case SubMissingRedeemers(_)                 => Left(NotEncoded.SubPurposes(f))
      case SubMissingRequiredDatums(missing, received) =>
        Right(sum(9, datums(missing, received)))
      case SubNotAllowedSupplementalDatums(unallowed, acceptable) =>
        Right(sum(10, datums(unallowed, acceptable)))
      case SubPPViewHashesDontMatch(m)          => Right(sum(11, viewHashes(m)))
      case SubUnspendableUTxONoDatumHash(ins)   => Right(sum(12, inputs(ins)))
      case SubExtraRedeemers(ps)                => Right(sum(13, redeemers(ps)))
      case SubMalformedScriptWitnesses(hs)      => Right(sum(14, hashes(hs)))
      case SubMalformedReferenceScripts(hs)     => Right(sum(15, hashes(hs)))
      case SubScriptIntegrityHashMismatch(m, e) => Right(sum(16, integrity(m, e)))
      case SubMalformedGuardDatums(cs)          => Right(sum(17, guards(cs)))

  // ---- UTXO, SUBUTXO and UTXOS

  private def validity(vi: ValidityInterval, slot: BigInt): Fields =
    Fields.two(
      w => {
        w.array(2)
        maybe(w, vi.invalidBefore)((k, s) => { k.uint(s); () })
        maybe(w, vi.invalidHereafter)((k, s) => { k.uint(s); () }); ()
      },
      w => { w.uint(slot); () }
    )

  private def txSize(m: Mismatch[Relation.RelLTEQ, BigInt]): Fields =
    Fields.one(mismatch(m)(natural))

  /** The expected network, then the set of addresses in the reference's order of addresses
    * ([[ConwayFailureCbor.addrOrder]]).
    */
  private def wrongNetwork(n: Network, addresses: NonEmptySet[Address]): Fields =
    Fields.two(
      network(_, n),
      w => {
        FailureCbor.addressSet(w, addresses.toSortedSet.toList)(ConwayFailureCbor.addrOrder); ()
      }
    )

  private def outputs(os: NonEmptyList[xyz.kd5ujc.scarab.ledger.era.TxOut[Dijkstra]]): Fields =
    Fields.one(w => { list(w, os.toList)(output); () })

  private def tooBig(
      os: NonEmptyList[(Int, Int, xyz.kd5ujc.scarab.ledger.era.TxOut[Dijkstra])]
  ): Fields =
    Fields.one(w => {
      list(w, os.toList) { case (k, (actual, max, o)) =>
        k.array(3).int(actual).int(max); output(k, o)
      }; ()
    })

  private def bodyNetwork(m: Mismatch[Relation.RelEQ, Network]): Fields =
    Fields.one(mismatch(m)(network))

  private def slot(s: BigInt): Fields = Fields.one(w => { w.uint(s); () })

  private def tooSmall(
      os: NonEmptyList[(xyz.kd5ujc.scarab.ledger.era.TxOut[Dijkstra], Coin)]
  ): Fields =
    Fields.one(w => {
      list(w, os.toList) { case (k, (o, least)) => k.array(2); output(k, o); coin(k, least) }; ()
    })

  /** `EncCBOR (DijkstraUtxoPredFailure era)` (`Dijkstra/Rules/Utxo.hs:510-542`, cardano-ledger
    * 8261c3ff): tags 0 to 23, 8 unused, each mismatch `To mm`; a validity interval `[strict maybe,
    * strict maybe]` (`EncCBOR ValidityInterval`); a balance a `DeltaCoin` 's integer.
    */
  def utxo(f: DijkstraUtxoPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraUtxoPredFailure.*
    f match
      case UtxosFailure(u)                    => utxos(u).map(wrap(0))
      case BadInputsUTxO(ins)                 => Right(sum(1, inputs(ins)))
      case OutsideValidityIntervalUTxO(vi, s) => Right(sum(2, validity(vi, s)))
      case MaxTxSizeUTxO(m)                   => Right(sum(3, txSize(m)))
      case InputSetEmptyUTxO()                => Right(sum(4, Fields.none))
      case FeeTooSmallUTxO(m)                 => Right(sum(5, Fields.one(mismatch(m)(coin))))
      case ValueNotConservedUTxO(m)           => Right(sum(6, Fields.one(mismatch(m)(value))))
      case WrongNetwork(n, addresses)         => Right(sum(7, wrongNetwork(n, addresses)))
      case OutputBootAddrAttrsTooBig(os)      => Right(sum(9, outputs(os)))
      case OutputTooBigUTxO(os)               => Right(sum(10, tooBig(os)))
      case InsufficientCollateral(balance, need) =>
        Right(sum(11, Fields.two(delta(_, balance), coin(_, need))))
      case ScriptsNotPaidUTxO(os) =>
        Right(sum(12, Fields.one(w => { map(w, os.toSortedMap.toMap)(txIn(_, _), output); () })))
      case ExUnitsTooBigUTxO(m)        => Right(sum(13, Fields.one(mismatch(m)(units))))
      case CollateralContainsNonADA(v) => Right(sum(14, Fields.one(value(_, v))))
      case WrongNetworkInTxBody(m)     => Right(sum(15, bodyNetwork(m)))
      case OutsideForecast(s)          => Right(sum(16, slot(s)))
      case TooManyCollateralInputs(m) =>
        Right(sum(17, Fields.one(mismatch(m)((k, n) => { k.uint(n.value); () }))))
      case NoCollateralInputs() => Right(sum(18, Fields.none))
      case IncorrectTotalCollateralField(provided, declared) =>
        Right(sum(19, Fields.two(delta(_, provided), coin(_, declared))))
      case BabbageOutputTooSmallUTxO(os) => Right(sum(20, tooSmall(os)))
      case BabbageNonDisjointRefInputs(ins) =>
        Right(sum(21, Fields.one(w => { list(w, ins.toList)(txIn); () })))
      case PtrPresentInCollateralReturn(o)  => Right(sum(22, Fields.one(output(_, o))))
      case ValueNotConservedInLegacyMode(m) => Right(sum(23, Fields.one(mismatch(m)(value))))

  /** `EncCBOR (DijkstraSubUtxoPredFailure era)` (`Dijkstra/Rules/SubUtxo.hs:267-284`,
    * cardano-ledger 8261c3ff): tags 0 to 10, 5 unused, each payload UTXO's.
    */
  def subUtxo(f: DijkstraSubUtxoPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraSubUtxoPredFailure.*
    Right(f match
      case SubBadInputsUTxO(ins)                 => sum(0, inputs(ins))
      case SubOutsideValidityIntervalUTxO(vi, s) => sum(1, validity(vi, s))
      case SubMaxTxSizeUTxO(m)                   => sum(2, txSize(m))
      case SubInputSetEmptyUTxO()                => sum(3, Fields.none)
      case SubWrongNetwork(n, addresses)         => sum(4, wrongNetwork(n, addresses))
      case SubOutputBootAddrAttrsTooBig(os)      => sum(6, outputs(os))
      case SubOutputTooBigUTxO(os)               => sum(7, tooBig(os))
      case SubWrongNetworkInTxBody(m)            => sum(8, bodyNetwork(m))
      case SubOutsideForecast(s)                 => sum(9, slot(s))
      case SubBabbageOutputTooSmallUTxO(os)      => sum(10, tooSmall(os)))

  /** Dijkstra's UTXOS failure is Conway's (`Dijkstra/Rules/Utxos.hs:18`, `EncCBOR
    * (ConwayUtxosPredFailure era)`, `Conway/Rules/Utxos.hs:110-120`, cardano-ledger 8261c3ff), its
    * tag mismatch written by Conway's encoder; its collection errors are not encoded.
    */
  def utxos(f: ConwayUtxosPredFailure[Dijkstra]): Result[Bytes] = f match
    case ConwayUtxosPredFailure.ValidationTagMismatch(valid, description) =>
      ConwayFailureCbor.utxos(ConwayUtxosPredFailure.ValidationTagMismatch(valid, description))
    case ConwayUtxosPredFailure.CollectErrors(_) => Left(NotEncoded.Collection(f))

  // ---- ENTITIES and SUBENTITIES

  /** `EncCBOR AccountBalanceInterval` (`Dijkstra/Scripts.hs:684-689`, cardano-ledger 8261c3ff): a
    * bound's pair with a null for the missing bound, or the exact balance alone.
    */
  private def interval(w: W, i: AccountBalanceInterval): Unit = i match
    case AccountBalanceInterval.AccountBalanceLowerBound(l) =>
      w.array(2); coin(w, l.unInclusive); w.nul; ()
    case AccountBalanceInterval.AccountBalanceUpperBound(u) =>
      w.array(2).nul; coin(w, u.unExclusive)
    case AccountBalanceInterval.AccountBalanceBothBounds(l, u) =>
      w.array(2); coin(w, l.unInclusive); coin(w, u.unExclusive)
    case AccountBalanceInterval.AccountBalanceExact(c) => coin(w, c)

  private def wrongAccounts(n: Network, as: NonEmptySet[AccountAddress]): Fields =
    Fields.two(network(_, n), accounts(_, as.toSortedSet))

  private def coins(m: Map[AccountAddress, Coin]): Fields = Fields.one(accountMap(_, m)(coin))

  private def intervals(is: NonEmptyMap[AccountAddress, AccountBalanceInterval]): Fields =
    Fields.one(accountMap(_, is.toSortedMap.toMap)(interval))

  private def outside(os: NonEmptyMap[AccountAddress, (Coin, AccountBalanceInterval)]): Fields =
    Fields.one(accountMap(_, os.toSortedMap.toMap) { case (k, (c, i)) =>
      k.array(2); coin(k, c); interval(k, i)
    })

  /** `EncCBOR (EntitiesPredFailure era)` (`Dijkstra/Rules/Entities.hs:148-169`, cardano-ledger
    * 8261c3ff): tags 0 to 13; each network the node's, each account set a set, each map by its
    * account, a mismatch `To mm` and a balance with its interval a pair.
    */
  def entities(f: EntitiesPredFailure[Dijkstra]): Result[Bytes] =
    import EntitiesPredFailure.*
    f match
      case CertsFailure(c)                            => certs(c).map(wrap(0))
      case WithdrawalAddressesWithWrongNetwork(n, as) => Right(sum(1, wrongAccounts(n, as)))
      case WithdrawalAccountsMissing(ws)              => Right(sum(2, coins(ws)))
      case WithdrawalAccountsMissingFromOriginal(ws)  => Right(sum(3, coins(ws)))
      case WithdrawalAmountsInexactInLegacyMode(ms) =>
        Right(
          sum(4, Fields.one(accountMap(_, ms.toSortedMap.toMap)((k, m) => mismatch(m)(coin)(k))))
        )
      case WithdrawalAmountsExceedingOriginalBalance(ms) =>
        Right(
          sum(5, Fields.one(accountMap(_, ms.toSortedMap.toMap)((k, m) => mismatch(m)(coin)(k))))
        )
      case DirectDepositAddressesWithWrongNetwork(n, as) => Right(sum(6, wrongAccounts(n, as)))
      case DirectDepositAccountsMissing(ds)              => Right(sum(7, coins(ds)))
      case WrongNetworkInAccountBalanceIntervals(n, as)  => Right(sum(8, wrongAccounts(n, as)))
      case MissingAccountsInAccountBalanceIntervals(is)  => Right(sum(9, intervals(is)))
      case BalancesOutsideAccountBalanceIntervals(os)    => Right(sum(10, outside(os)))
      case WrongNetworkInStartingAccountBalanceIntervals(n, as) =>
        Right(sum(11, wrongAccounts(n, as)))
      case MissingAccountsInStartingAccountBalanceIntervals(is) => Right(sum(12, intervals(is)))
      case BalancesOutsideStartingAccountBalanceIntervals(os)   => Right(sum(13, outside(os)))

  /** `EncCBOR (SubEntitiesPredFailure era)` (`Dijkstra/Rules/SubEntities.hs:143-159`,
    * cardano-ledger 8261c3ff): tags 0 to 8, each payload ENTITIES'.
    */
  def subEntities(f: SubEntitiesPredFailure[Dijkstra]): Result[Bytes] =
    import SubEntitiesPredFailure.*
    f match
      case SubCertsFailure(c)                               => subCerts(c).map(wrap(0))
      case SubWithdrawalAddressesWithWrongNetwork(n, as)    => Right(sum(1, wrongAccounts(n, as)))
      case SubWithdrawalAccountsMissing(ws)                 => Right(sum(2, coins(ws)))
      case SubWithdrawalAccountsMissingFromOriginal(ws)     => Right(sum(3, coins(ws)))
      case SubDirectDepositAddressesWithWrongNetwork(n, as) => Right(sum(4, wrongAccounts(n, as)))
      case SubDirectDepositAccountsMissing(ds)              => Right(sum(5, coins(ds)))
      case SubBalancesOutsideAccountBalanceIntervals(os)    => Right(sum(6, outside(os)))
      case SubMissingAccountsInAccountBalanceIntervals(is)  => Right(sum(7, intervals(is)))
      case SubWrongNetworkInAccountBalanceIntervals(n, as)  => Right(sum(8, wrongAccounts(n, as)))

  // ---- CERTS, CERT, DELEG, POOL, GOVCERT and their SUB rules

  /** Dijkstra's CERTS and CERT failures are Conway's (`EncCBOR (ConwayCertsPredFailure era)`,
    * `Conway/Rules/Certs.hs:157-165`, and `EncCBOR (ConwayCertPredFailure era)`,
    * `Conway/Rules/Cert.hs:270-281`, cardano-ledger 8261c3ff): `[1, cert]`, and DELEG's `[1, _]`,
    * POOL's `[2, _]`, GOVCERT's `[3, _]`. Dijkstra's CERTS has no withdrawals' failure.
    */
  def certs(f: ConwayCertsPredFailure[Dijkstra]): Result[Bytes] = f match
    case ConwayCertsPredFailure.WithdrawalsNotInRewardsCERTS(ws) => ws
    case ConwayCertsPredFailure.CertFailure(c) =>
      Right(wrap(1)(c match
        case ConwayCertPredFailure.DelegFailure(d)   => wrap(1)(deleg(d))
        case ConwayCertPredFailure.PoolFailure(p)    => wrap(2)(pool(p))
        case ConwayCertPredFailure.GovCertFailure(g) => wrap(3)(govCert(g))))

  /** SUBCERTS's failure is SUBCERT's, which writes `[1, _]`, `[2, _]` or `[3, _]` around DELEG's,
    * POOL's or GOVCERT's (`Dijkstra/Rules/SubCert.hs:95-107`, cardano-ledger 8261c3ff).
    */
  def subCerts(f: DijkstraSubCertsPredFailure[Dijkstra]): Result[Bytes] =
    Right(f.failure match
      case DijkstraSubCertPredFailure.SubDelegFailure(d)   => wrap(1)(deleg(d.failure))
      case DijkstraSubCertPredFailure.SubPoolFailure(p)    => wrap(2)(pool(p.failure))
      case DijkstraSubCertPredFailure.SubGovCertFailure(g) => wrap(3)(govCert(g.failure)))

  /** Dijkstra's DELEG failure is Conway's (`Conway/Rules/Deleg.hs:128-146`, cardano-ledger
    * 8261c3ff), written by Conway's encoder.
    */
  private def deleg(f: ConwayDelegPredFailure[Dijkstra]): Bytes =
    import ConwayDelegPredFailure as D
    ConwayFailureCbor.deleg(f match
      case D.IncorrectDepositDELEG(c)      => D.IncorrectDepositDELEG[Conway](c)
      case D.StakeKeyRegisteredDELEG(c)    => D.StakeKeyRegisteredDELEG[Conway](c)
      case D.StakeKeyNotRegisteredDELEG(c) => D.StakeKeyNotRegisteredDELEG[Conway](c)
      case D.StakeKeyHasNonZeroAccountBalanceDELEG(c) =>
        D.StakeKeyHasNonZeroAccountBalanceDELEG[Conway](c)
      case D.DelegateeDRepNotRegisteredDELEG(c) => D.DelegateeDRepNotRegisteredDELEG[Conway](c)
      case D.DelegateeStakePoolNotRegisteredDELEG(p) =>
        D.DelegateeStakePoolNotRegisteredDELEG[Conway](p)
      case D.DepositIncorrectDELEG(m) => D.DepositIncorrectDELEG[Conway](m)
      case D.RefundIncorrectDELEG(m)  => D.RefundIncorrectDELEG[Conway](m))

  /** `EncCBOR (DijkstraPoolPredFailure era)` (`Dijkstra/Rules/Pool.hs:90-108`, cardano-ledger
    * 8261c3ff): tags 0 to 8, 2 and 3 unused; each mismatch `To mm`, the BLS key `[key, proof]`
    * (`EncCBOR BlsKey`).
    */
  private def pool(f: DijkstraPoolPredFailure[Dijkstra]): Bytes = build { w =>
    import DijkstraPoolPredFailure.*
    f match
      case StakePoolNotRegisteredOnKeyPOOL(p) => w.array(2).uint(0).bytes(p.bytes)
      case StakePoolRetirementWrongEpochPOOL(current, latest) =>
        w.array(3).uint(1); mismatch(current)(epoch)(w); mismatch(latest)(epoch)(w)
      case WrongNetworkPOOL(m, p) =>
        w.array(3).uint(4); mismatch(m)(network)(w); w.bytes(p.bytes)
      case PoolMedataHashTooBig(p, size)     => w.array(3).uint(5).bytes(p.bytes).int(size)
      case VRFKeyHashAlreadyRegistered(p, v) => w.array(3).uint(6).bytes(p.bytes).bytes(v.bytes)
      case BlsKeyInvalidProofOfPossession(p, key) =>
        w.array(3).uint(7).bytes(p.bytes).array(2).bytes(key.key).bytes(key.proofOfPossession)
      case BlsKeyAlreadyRegistered(p, key) =>
        w.array(3).uint(8).bytes(p.bytes).array(2).bytes(key.key).bytes(key.proofOfPossession)
    ()
  }

  /** `EncCBOR (DijkstraGovCertPredFailure era)` (`Dijkstra/Rules/GovCert.hs:76-84`, cardano-ledger
    * 8261c3ff): tags 0 to 5, the deposit's and the refund's mismatches `To mm`.
    */
  private def govCert(f: DijkstraGovCertPredFailure[Dijkstra]): Bytes =
    import DijkstraGovCertPredFailure.*
    f match
      case DijkstraDRepAlreadyRegistered(c)          => sum(0, Fields.one(credential(_, c)))
      case DijkstraDRepNotRegistered(c)              => sum(1, Fields.one(credential(_, c)))
      case DijkstraDRepIncorrectDeposit(m)           => sum(2, Fields.one(mismatch(m)(coin)))
      case DijkstraCommitteeHasPreviouslyResigned(c) => sum(3, Fields.one(credential(_, c)))
      case DijkstraDRepIncorrectRefund(m)            => sum(4, Fields.one(mismatch(m)(coin)))
      case DijkstraCommitteeIsUnknown(c)             => sum(5, Fields.one(credential(_, c)))

  // ---- GOV, SUBGOV

  /** `EncCBOR (GovAction era)` (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/`
    * `Procedures.hs:990-1009`, cardano-ledger 8261c3ff), as Conway's encoder writes it, with
    * Dijkstra's parameter update (`EncCBOR (PParamsUpdate DijkstraEra)`).
    */
  private def govAction(w: W, a: GovAction[Dijkstra]): Unit =
    def parent(id: Option[xyz.kd5ujc.scarab.ledger.GovActionId]): Unit =
      id.fold({ w.nul; () })(i => { govActionId(w, i); () })
    a match
      case GovAction.ParameterChange(prev, update, guardrails) =>
        w.array(4).uint(0); parent(prev.map(_.unGovPurposeId))
        raw(w, PParamsUpdate.encCBOR[Dijkstra].encCBOR(update).bytes)
        guardrails.fold({ w.nul; () })(h => { w.bytes(h.bytes); () })
      case GovAction.HardForkInitiation(prev, version) =>
        w.array(3).uint(1); parent(prev.map(_.unGovPurposeId))
        raw(w, xyz.kd5ujc.scarab.ledger.era.EncCBOR.protVer.encCBOR(version).bytes)
      case GovAction.TreasuryWithdrawals(withdrawals, guardrails) =>
        w.array(3).uint(2); map(w, withdrawals)(rewardAccount(_, _), coin)
        guardrails.fold({ w.nul; () })(h => { w.bytes(h.bytes); () })
      case GovAction.NoConfidence(prev) => w.array(2).uint(3); parent(prev.map(_.unGovPurposeId))
      case GovAction.UpdateCommittee(prev, removed, added, threshold) =>
        w.array(5).uint(4); parent(prev.map(_.unGovPurposeId))
        set(w, removed)(credential)
        map(w, added)(credential, epoch)
        raw(w, xyz.kd5ujc.scarab.ledger.era.EncCBOR.unitInterval.encCBOR(threshold).bytes)
      case GovAction.NewConstitution(prev, constitution) =>
        w.array(3).uint(5); parent(prev.map(_.unGovPurposeId))
        FailureCbor.put(w, constitution)(using HaskellStateCodecs.constitution); ()
      case GovAction.InfoAction() => w.array(1).uint(6); ()

  /** `EncCBOR (ProposalProcedure era)` (`Procedures.hs:585-592`, cardano-ledger 8261c3ff):
    * `[deposit, return account, action, anchor]`.
    */
  private def proposal(w: W, p: ProposalProcedure[Dijkstra]): Unit =
    w.array(4); coin(w, p.pProcDeposit); rewardAccount(w, p.pProcReturnAddr)
    govAction(w, p.pProcGovAction)
    FailureCbor.put(w, p.pProcAnchor)(using HaskellStateCodecs.anchor); ()

  /** `EncCBOR (DijkstraGovPredFailure era)` (`Dijkstra/Rules/Gov.hs:157-197`, cardano-ledger
    * 8261c3ff): Conway's tags 0 to 18 and payloads, but for the deposit's and the hard fork's
    * mismatches, `To mm`. A constructor whose fields do not depend on the era is Conway's encoding.
    */
  def gov(f: DijkstraGovPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraGovPredFailure.*
    def conway(c: ConwayGovPredFailure[Conway]): Result[Bytes] = ConwayFailureCbor.gov(c)
    f match
      case GovActionsDoNotExist(ids) => conway(ConwayGovPredFailure.GovActionsDoNotExist(ids))
      case MalformedProposal(a)      => Right(sum(1, Fields.one(govAction(_, a))))
      case ProposalProcedureNetworkIdMismatch(a, n) =>
        conway(ConwayGovPredFailure.ProposalProcedureNetworkIdMismatch(a, n))
      case TreasuryWithdrawalsNetworkIdMismatch(as, n) =>
        conway(ConwayGovPredFailure.TreasuryWithdrawalsNetworkIdMismatch(as, n))
      case ProposalDepositIncorrect(m) => Right(sum(4, Fields.one(mismatch(m)(coin))))
      case DisallowedVoters(vs)        => conway(ConwayGovPredFailure.DisallowedVoters(vs))
      case ConflictingCommitteeUpdate(ms) =>
        conway(ConwayGovPredFailure.ConflictingCommitteeUpdate(ms))
      case ExpirationEpochTooSmall(ms) => conway(ConwayGovPredFailure.ExpirationEpochTooSmall(ms))
      case InvalidPrevGovActionId(p)   => Right(sum(8, Fields.one(proposal(_, p))))
      case VotingOnExpiredGovAction(vs) =>
        conway(ConwayGovPredFailure.VotingOnExpiredGovAction(vs))
      case ProposalCantFollow(parent, m) =>
        Right(
          sum(
            10,
            Fields.two(
              w => { maybe(w, parent.map(_.unGovPurposeId))(govActionId(_, _)); () },
              mismatch(m)((k, v) =>
                raw(k, xyz.kd5ujc.scarab.ledger.era.EncCBOR.protVer.encCBOR(v).bytes)
              )
            )
          )
        )
      case InvalidGuardrailsScriptHash(proposed, constitution) =>
        conway(ConwayGovPredFailure.InvalidGuardrailsScriptHash(proposed, constitution))
      case DisallowedProposalDuringBootstrap(p) => Right(sum(12, Fields.one(proposal(_, p))))
      case DisallowedVotesDuringBootstrap(vs) =>
        conway(ConwayGovPredFailure.DisallowedVotesDuringBootstrap(vs))
      case VotersDoNotExist(vs)       => conway(ConwayGovPredFailure.VotersDoNotExist(vs))
      case ZeroTreasuryWithdrawals(a) => Right(sum(15, Fields.one(govAction(_, a))))
      case ProposalReturnAccountDoesNotExist(a) =>
        conway(ConwayGovPredFailure.ProposalReturnAccountDoesNotExist(a))
      case TreasuryWithdrawalReturnAccountsDoNotExist(as) =>
        conway(ConwayGovPredFailure.TreasuryWithdrawalReturnAccountsDoNotExist(as))
      case UnelectedCommitteeVoters(cs) =>
        conway(ConwayGovPredFailure.UnelectedCommitteeVoters(cs))

  // ---- SUBLEDGERS and SUBLEDGER

  /** SUBLEDGERS's failure is SUBLEDGER's, with no tag of its own
    * (`Dijkstra/Rules/SubLedgers.hs:71-77`, cardano-ledger 8261c3ff).
    */
  def subLedgers(f: DijkstraSubLedgersPredFailure[Dijkstra]): Result[Bytes] = f match
    case DijkstraSubLedgersPredFailure.SubLedgerFailure(l) => subLedger(l)

  /** `EncCBOR (DijkstraSubLedgerPredFailure era)` (`Dijkstra/Rules/SubLedger.hs:346-359`,
    * cardano-ledger 8261c3ff): SUBUTXOW's, 1, SUBENTITIES's, 2, SUBGOV's, 3, which is GOV's, and
    * the treasury's mismatch `To mm`, 5.
    */
  def subLedger(f: DijkstraSubLedgerPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraSubLedgerPredFailure.*
    f match
      case SubUtxowFailure(u)          => subUtxow(u).map(wrap(1))
      case SubEntitiesFailure(e)       => subEntities(e).map(wrap(2))
      case SubGovFailure(g)            => gov(g.failure).map(wrap(3))
      case SubTreasuryValueMismatch(m) => Right(sum(5, Fields.one(mismatch(m)(coin))))
