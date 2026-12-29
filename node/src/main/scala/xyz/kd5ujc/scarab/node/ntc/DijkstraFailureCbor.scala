// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import scala.annotation.tailrec
import cats.data.{NonEmptyChain, NonEmptyList, NonEmptyMap, NonEmptySet}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, DomainError, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  PoolRelayError,
  PoolRelays,
  RewardAccount,
  TranslationError,
  TxIn,
  TxOutSource
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AsItem,
  BabbageContextError,
  CollectError,
  ConwayGovCert,
  Delegatee,
  EncCBOR,
  GovAction,
  ImpossibleContext,
  Mismatch,
  PParamsUpdate,
  PoolCert,
  ProposalProcedure,
  Relation,
  StoredTxOut,
  ValidityInterval,
  VotingProcedures
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{
  AccountBalanceInterval,
  DijkstraContextError,
  DijkstraDelegCert,
  DijkstraPlutusPurpose,
  DijkstraTxCert
}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  Coin,
  Conway,
  Credential,
  DRep,
  DeltaCoin,
  Dijkstra,
  EpochNo,
  Guard,
  KeyRole,
  Network,
  PoolMetadata,
  ProtVer,
  ShelleyBasedEra,
  StakePoolParams
}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellStateCodecs, NodeOrders, Versions}

/** The tags of Dijkstra's context errors that differ between the builds (`EncCBOR
  * (DijkstraContextError era)`): 12.0 has a refusal of the starting account balance intervals at
  * 22, and each constructor after it one tag later (`Dijkstra/TxInfo.hs:266-289`, cardano-ledger
  * 89d02d31) than in the Leios build (`Dijkstra/TxInfo.hs:266-286`, cardano-ledger 8261c3ff).
  */
enum ContextErrorTags(
    val startingIntervals: Option[Int],
    val guardScripts: Int,
    val requiredGuards: Int,
    val scriptHashNotFound: Int
) derives CanEqual:
  case Leios extends ContextErrorTags(None, 22, 23, 24)
  case Node12 extends ContextErrorTags(Some(22), 23, 24, 25)

object ContextErrorTags:
  /** The tags of the build `build`; Dijkstra is refused under 11.1 and 11.2. */
  def of(build: ReferenceBuild): ContextErrorTags = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => Leios
    case ReferenceBuild.Release12_0                                                     => Node12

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
  * A failure has no bytes ([[Unencodable]]) where the reference has no constructor for what the
  * node holds ([[NoReferenceEncoding]]: an internal context error of the node's own, or a pool
  * registration whose relays or metadata do not read as the reference's types), or where a script's
  * failure cannot be described ([[RefusalPresentationError]]).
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
    txOut,
    voter
  }
  import NodeOrders.given

  private type W = CborOut

  /** Sets and maps are written at Dijkstra's version. */
  private given ProtVer = Versions.eraLow(ShelleyBasedEra.SDijkstra)

  /** Why a held pool registration's relays or metadata cannot be written in the reference's format.
    */
  enum PoolParametersCause extends DomainError:
    case Relays(cause: PoolRelayError)
    case MetadataDecode(cause: Cbor.Error)
    case MetadataShape(metadata: PoolMetadata)

    def message: String = this match
      case Relays(cause)         => s"unreadable pool relays: $cause"
      case MetadataDecode(cause) => s"unreadable pool metadata CBOR: ${cause.message}"
      case MetadataShape(m)      => s"unexpected pool metadata shape: ${m.bytes.hex}"

  /** What the reference has no constructor for: a context error of the node's own, and a pool
    * registration's relays or metadata that do not read as the reference's types.
    */
  enum NoReferenceEncoding extends DomainError:
    /** `Undecodable` (the node's own), or a time past the horizon whose cause is not the clock's
      * `PastHorizon` (a missing era history or clock sample, the node's own).
      */
    case ContextError(error: AlonzoContextError[Dijkstra])

    /** 12.0's refusal of starting account balance intervals, under a build without it, whose rules
      * never give it.
      */
    case StartingIntervals(intervals: Map[RewardAccount, AccountBalanceInterval])

    /** A pool registration whose relays or metadata do not read as the reference's
      * `StrictSeq StakePoolRelay` and `PoolMetadata`, which its `EncCBOR` writes from their values.
      */
    case PoolParameters(params: StakePoolParams, cause: PoolParametersCause)

    def message: String = this match
      case ContextError(error) => s"no reference encoding of the context error $error"
      case StartingIntervals(intervals) =>
        s"no reference encoding of the refusal of starting account balance intervals $intervals"
      case PoolParameters(params, cause) =>
        s"no reference encoding of the pool registration of ${params.id.bytes.hex}: ${cause.message}"

  /** Why a failure has no bytes. */
  type Unencodable = NoReferenceEncoding | ConwayFailureCbor.Unencodable

  type Result[A] = Either[Unencodable, A]

  /** The reason item of `MsgRejectTx` for a refused Dijkstra transaction: `[[7, [failures]]]`, the
    * hard-fork combinator's `ApplyTxErr` of Dijkstra's index and the list of MEMPOOL's failures in
    * the order the rules gave them.
    */
  def applyTxError(failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]])(using
      ContextErrorTags
  ): Result[Bytes] =
    failures.traverse(f => mempool(f)).map { encoded =>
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

  private def drep(w: W, d: DRep): Unit =
    FailureCbor.put(w, d)(using HaskellStateCodecs.drep); ()

  private def anchor(w: W, a: xyz.kd5ujc.scarab.ledger.Anchor): Unit =
    FailureCbor.put(w, a)(using HaskellStateCodecs.anchor); ()

  private def nullAnchor(w: W, a: Option[xyz.kd5ujc.scarab.ledger.Anchor]): Unit =
    a.fold({ w.nul; () })(anchor(w, _))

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
  def mempool(
      f: DijkstraMempoolPredFailure[Dijkstra]
  )(using ContextErrorTags): Result[Bytes] = f match
    case DijkstraMempoolPredFailure.LedgerFailure(l) => ledger(l).map(wrap(1))
    case DijkstraMempoolPredFailure.MempoolFailure(problem) =>
      Right(sum(2, Fields.one(w => { w.text(problem.message); () })))
    case DijkstraMempoolPredFailure.AllInputsAreSpent() => Right(sum(3, Fields.none))

  // ---- LEDGER

  /** `EncCBOR (DijkstraLedgerPredFailure era)` (`Dijkstra/Rules/Ledger.hs:249-261`, cardano-ledger
    * 8261c3ff): tags 1 to 6, the treasury's and the reference scripts' mismatches `To mm`.
    */
  def ledger(f: DijkstraLedgerPredFailure[Dijkstra])(using ContextErrorTags): Result[Bytes] =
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

  private def missingRedeemers(
      ps: NonEmptyList[(DijkstraPlutusPurpose[AsItem], Bytes)]
  ): Result[Fields] =
    ps.traverse((p, h) => purpose(p).map(_ -> h)).map { entries =>
      Fields.one(w => {
        list(w, entries.toList) { case (k, (p, h)) => k.array(2).raw(p).bytes(h); () }; ()
      })
    }

  /** `EncCBOR (DijkstraUtxowPredFailure era)` (`Dijkstra/Rules/Utxow.hs:387-414`, cardano-ledger
    * 8261c3ff): tags 0 to 20; each hash set a set, the metadata hashes' and the view hashes'
    * mismatches `To mm`, the integrity hash's `To mm` before the bytes it is over.
    */
  def utxow(f: DijkstraUtxowPredFailure[Dijkstra])(using ContextErrorTags): Result[Bytes] =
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
      case MissingRedeemers(ps)                     => missingRedeemers(ps).map(sum(10, _))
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
      case SubMissingRedeemers(ps)                => missingRedeemers(ps).map(sum(8, _))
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
  def utxo(f: DijkstraUtxoPredFailure[Dijkstra])(using ContextErrorTags): Result[Bytes] =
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
    * (ConwayUtxosPredFailure era)`, `Conway/Rules/Utxos.hs:110-120`, cardano-ledger 8261c3ff): its
    * tag mismatch written by Conway's encoder, and its collection errors written at Dijkstra's
    * version 12 (`CollectError DijkstraEra`, `DijkstraContextError DijkstraEra`).
    */
  def utxos(
      f: ConwayUtxosPredFailure[Dijkstra]
  )(using ContextErrorTags): Result[Bytes] = f match
    case ConwayUtxosPredFailure.ValidationTagMismatch(valid, description) =>
      ConwayFailureCbor.utxos(ConwayUtxosPredFailure.ValidationTagMismatch(valid, description))
    case ConwayUtxosPredFailure.CollectErrors(errors) =>
      errors.traverse(e => collect(e)).map { encoded =>
        sum(1, Fields.one(w => { list(w, encoded.toList)(raw); () }))
      }

  /** `EncCBOR (CollectError era)` (`Alonzo/Plutus/Context.hs:396-400`, cardano-ledger 8261c3ff):
    * tags 0 to 3.
    */
  private def collect(
      e: CollectError[Dijkstra]
  )(using ContextErrorTags): Result[Bytes] = e match
    case CollectError.NoRedeemer(p)     => purpose(p).map(wrap(0))
    case CollectError.NoWitness(h)      => Right(sum(1, bytes(h)))
    case CollectError.NoCostModel(lang) => Right(sum(2, Fields.one(w => { w.uint(lang.id); () })))
    case CollectError.BadTranslation(c) => context(c).map(wrap(3))

  /** `EncCBOR (DijkstraContextError era)` (`Dijkstra/TxInfo.hs:266-286`, cardano-ledger 8261c3ff):
    * tags 16 to 24, and those of 12.0 (`Dijkstra/TxInfo.hs:266-289`, cardano-ledger 89d02d31), 16
    * to 25 ([[ContextErrorTags]]). Unwinds nested `SubTxContextError` frames iteratively and writes
    * all enclosing headers into one buffer in O(n) bytes so arbitrary nesting stays stack-safe.
    */
  private def context(
      e: DijkstraContextError[Dijkstra]
  )(using tags: ContextErrorTags): Result[Bytes] =
    def wrapSub(revTxIds: List[Bytes], base: Result[Bytes]): Result[Bytes] =
      if revTxIds.isEmpty then base
      else
        base.map { inner =>
          build { w =>
            revTxIds.reverse.foreach(txId => { w.array(3).uint(17).bytes(txId); () })
            w.raw(inner)
          }
        }
    @tailrec
    def go(cur: DijkstraContextError[Dijkstra], txIds: List[Bytes]): Result[Bytes] = cur match
      case DijkstraContextError.SubTxContextError(txId, inner) => go(inner, txId :: txIds)
      case DijkstraContextError.ConwayContextError(c) =>
        wrapSub(txIds, conwayContext(c).map(wrap(16)))
      case DijkstraContextError.PointerPresentInOutput(s) =>
        wrapSub(txIds, Right(wrap(18)(source(s))))
      case DijkstraContextError.UnsupportedScriptInSubTx(lang, txId) =>
        wrapSub(
          txIds,
          Right(sum(19, Fields.two(w => { w.uint(lang.id); () }, w => { w.bytes(txId); () })))
        )
      case DijkstraContextError.DirectDepositsNotSupported(dd) =>
        wrapSub(txIds, Right(sum(20, Fields.one(w => { map(w, dd)(rewardAccount, coin); () }))))
      case DijkstraContextError.AccountBalanceIntervalsNotSupported(abi) =>
        wrapSub(
          txIds,
          Right(sum(21, Fields.one(w => { map(w, abi)(rewardAccount, interval); () })))
        )
      case DijkstraContextError.StartingAccountBalanceIntervalsNotSupported(sabi) =>
        wrapSub(
          txIds,
          tags.startingIntervals
            .toRight(NoReferenceEncoding.StartingIntervals(sabi))
            .map(tag => sum(tag, Fields.one(w => { map(w, sabi)(rewardAccount, interval); () })))
        )
      case DijkstraContextError.GuardScriptHashesNotSupported(hs) =>
        wrapSub(
          txIds,
          Right(
            sum(
              tags.guardScripts,
              Fields.one(w => { list(w, hs.toList)((k, h) => { k.bytes(h.bytes); () }); () })
            )
          )
        )
      case DijkstraContextError.RequiredTopLevelGuardsNotSupported(cs) =>
        wrapSub(txIds, Right(sum(tags.requiredGuards, guards(cs))))
      case DijkstraContextError.ScriptHashNotFoundForPurpose(p) =>
        wrapSub(
          txIds,
          Right(
            sum(
              tags.scriptHashNotFound,
              Fields.one(w => { w.array(2).uint(p.tag).uint(p.ix.value); () })
            )
          )
        )
    go(e, Nil)

  /** `EncCBOR (ConwayContextError era)` (`Conway/TxInfo.hs:246-267`, cardano-ledger 8261c3ff):
    * Babbage's error at 8, Conway's own from 9 to 15; proposals as `OSet` (tag 258 around the
    * list).
    */
  private def conwayContext(e: ConwayContextError[Dijkstra]): Result[Bytes] = e match
    case ConwayContextError.BabbageContextError(b)       => babbageContext(b).map(wrap(8))
    case ConwayContextError.CertificateNotSupported(c)   => certificate(c).map(wrap(9))
    case ConwayContextError.PlutusPurposeNotSupported(p) => purpose(p).map(wrap(10))
    case ConwayContextError.CurrentTreasuryFieldNotSupported(c) =>
      Right(sum(11, Fields.one(coin(_, c))))
    case ConwayContextError.VotingProceduresFieldNotSupported(vs) =>
      Right(wrap(12)(votingProcedures(vs)))
    case ConwayContextError.ProposalProceduresFieldNotSupported(ps) =>
      Right(sum(13, Fields.one(w => { w.tag(258); list(w, ps.toVector)(proposal); () })))
    case ConwayContextError.TreasuryDonationFieldNotSupported(c) =>
      Right(sum(14, Fields.one(coin(_, c))))
    case ConwayContextError.ReferenceInputsNotDisjointFromInputs(common) =>
      Right(sum(15, Fields.one(w => { list(w, common.toVector)(txIn(_, _)); () })))

  /** `EncCBOR (BabbageContextError era)` (`Babbage/TxInfo.hs:292-316`, cardano-ledger 8261c3ff): at
    * Dijkstra's version 12 (`isPreDijkstraEra = currentVersion < 12` is false), every
    * `AlonzoContextError` is wrapped under tag 8 (`[8, alonzoError]`), not written inline at tags 1
    * or 7 as below version 12.
    */
  private def babbageContext(e: BabbageContextError[Dijkstra]): Result[Bytes] = e match
    case BabbageContextError.ByronTxOutInContext(s) => Right(wrap(0)(source(s)))
    case BabbageContextError.RedeemerPointerPointsToNothing(p) =>
      Right(sum(2, Fields.one(w => { w.array(2).uint(p.tag).uint(p.ix.value); () })))
    case BabbageContextError.InlineDatumsNotSupported(s)     => Right(wrap(4)(source(s)))
    case BabbageContextError.ReferenceScriptsNotSupported(s) => Right(wrap(5)(source(s)))
    case BabbageContextError.ReferenceInputsNotSupported(ins) =>
      Right(sum(6, Fields.one(w => { set(w, ins)(txIn); () })))
    case BabbageContextError.AlonzoContextError(a) => alonzoContext(a).map(wrap(8))

  /** `EncCBOR (AlonzoContextError era)` (`Alonzo/Plutus/TxInfo.hs:256-269`, cardano-ledger
    * 8261c3ff): tags 1, 7, 9, 10 and 11; internal Scarab-only errors have no reference encoding
    * ([[NoReferenceEncoding.ContextError]]).
    */
  private def alonzoContext(e: AlonzoContextError[Dijkstra]): Result[Bytes] = e match
    case AlonzoContextError.TranslationLogicMissingInput(in) =>
      Right(sum(1, Fields.one(w => { txIn(w, in); () })))
    case AlonzoContextError.TimeTranslationPastHorizon(TranslationError.PastHorizon(slot, h)) =>
      Right(sum(7, Fields.one(w => { w.text(h.pastHorizonText(slot)); () })))
    case AlonzoContextError.CertificateNotSupported(c)   => certificate(c).map(wrap(9))
    case AlonzoContextError.PlutusPurposeNotSupported(p) => purpose(p).map(wrap(10))
    case AlonzoContextError.ImpossibleContextError(ImpossibleContext.MissingTxInfoResult(txId)) =>
      Right(sum(11, Fields.one(w => { w.text(s"Missing TxInfoResult for ${txId.hex}"); () })))
    case other @ (AlonzoContextError.TimeTranslationPastHorizon(_) |
        AlonzoContextError.Undecodable(_, _)) =>
      Left(NoReferenceEncoding.ContextError(other))

  /** `EncCBOR TxOutSource` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:99-102`,
    * cardano-ledger 8261c3ff): `[0, input]` or `[1, index]`.
    */
  private def source(s: TxOutSource): Bytes = s match
    case TxOutSource.TxOutFromInput(in)     => sum(0, Fields.one(w => { txIn(w, in); () }))
    case TxOutSource.TxOutFromOutput(index) => sum(1, Fields.one(w => { w.uint(index); () }))

  /** `EncCBOR (VotingProcedures era)` (`Procedures.hs:400-404`, cardano-ledger 8261c3ff). */
  private def votingProcedures(vs: VotingProcedures[Dijkstra]): Bytes =
    FailureCbor.votingProcedures(
      vs.unVotingProcedures.toVector.map((v, votes) => v -> votes.toVector)
    )

  // ---- purposes and certificates

  /** `EncCBORGroup (DijkstraPlutusPurpose AsItem era)` in its list of two (`CBORGroup`,
    * `Dijkstra/Scripts.hs:190-200`, cardano-ledger 8261c3ff): tags 0 to 6, including guarding (6).
    */
  private def purpose(p: DijkstraPlutusPurpose[AsItem]): Result[Bytes] = p match
    case DijkstraPlutusPurpose.DijkstraSpending(AsItem(in)) =>
      Right(sum(0, Fields.one(w => { txIn(w, in); () })))
    case DijkstraPlutusPurpose.DijkstraMinting(AsItem(policy)) => Right(sum(1, bytes(policy)))
    case DijkstraPlutusPurpose.DijkstraCertifying(AsItem(c))   => certificate(c).map(wrap(2))
    case DijkstraPlutusPurpose.DijkstraWithdrawing(AsItem(a)) =>
      Right(sum(3, Fields.one(w => { rewardAccount(w, Convert.rewardAccountBack(a)); () })))
    case DijkstraPlutusPurpose.DijkstraVoting(AsItem(v)) =>
      Right(sum(4, Fields.one(w => { voter(w, v); () })))
    case DijkstraPlutusPurpose.DijkstraProposing(AsItem(pp)) =>
      Right(sum(5, Fields.one(proposal(_, pp))))
    case DijkstraPlutusPurpose.DijkstraGuarding(AsItem(h)) => Right(sum(6, bytes(h.bytes)))

  /** `EncCBOR (DijkstraTxCert era)` (`Dijkstra/TxCert.hs:255-260`, cardano-ledger 8261c3ff): a
    * Dijkstra delegation certificate (`:98-137`), a pool certificate (`encodePoolCert`,
    * `Shelley/TxCert.hs:446-457`) or a Conway governance certificate (`Conway/TxCert.hs:639-665`).
    */
  private def certificate(c: DijkstraTxCert): Result[Bytes] = c match
    case DijkstraTxCert.DijkstraTxCertDeleg(d) => Right(delegation(d))
    case DijkstraTxCert.DijkstraTxCertPool(PoolCert.RegPool(params)) =>
      registration(params).leftMap(NoReferenceEncoding.PoolParameters(params, _))
    case DijkstraTxCert.DijkstraTxCertPool(PoolCert.RetirePool(pool, epochNo)) =>
      Right(build { w =>
        w.array(3).uint(4).bytes(pool.bytes); epoch(w, epochNo)
      })
    case DijkstraTxCert.DijkstraTxCertGov(g) => Right(governance(g))

  /** `EncCBOR DijkstraDelegCert` (`Dijkstra/TxCert.hs:98-137`, cardano-ledger 8261c3ff): tags 2
    * (`encodeShelleyDelegCert`) and 7 to 13.
    */
  private def delegation(d: DijkstraDelegCert): Bytes = build { w =>
    import DijkstraDelegCert as D
    d match
      case D.DijkstraRegCert(c, dep)   => w.array(3).uint(7); credential(w, c); coin(w, dep)
      case D.DijkstraUnRegCert(c, ref) => w.array(3).uint(8); credential(w, c); coin(w, ref)
      case D.DijkstraDelegCert(c, Delegatee.DelegStake(p)) =>
        w.array(3).uint(2); credential(w, c); w.bytes(p.bytes)
      case D.DijkstraDelegCert(c, Delegatee.DelegVote(r)) =>
        w.array(3).uint(9); credential(w, c); drep(w, r)
      case D.DijkstraDelegCert(c, Delegatee.DelegStakeVote(p, r)) =>
        w.array(4).uint(10); credential(w, c); w.bytes(p.bytes); drep(w, r)
      case D.DijkstraRegDelegCert(c, Delegatee.DelegStake(p), dep) =>
        w.array(4).uint(11); credential(w, c); w.bytes(p.bytes); coin(w, dep)
      case D.DijkstraRegDelegCert(c, Delegatee.DelegVote(r), dep) =>
        w.array(4).uint(12); credential(w, c); drep(w, r); coin(w, dep)
      case D.DijkstraRegDelegCert(c, Delegatee.DelegStakeVote(p, r), dep) =>
        w.array(5).uint(13); credential(w, c); w.bytes(p.bytes); drep(w, r); coin(w, dep)
    ()
  }

  /** `EncCBOR ConwayGovCert` (`Conway/TxCert.hs:639-665`, cardano-ledger 8261c3ff): tags 14 to 18.
    */
  private def governance(g: ConwayGovCert): Bytes = build { w =>
    import ConwayGovCert.*
    g match
      case ConwayAuthCommitteeHotKey(cold, hot) =>
        w.array(3).uint(14); credential(w, cold); credential(w, hot)
      case ConwayResignCommitteeColdKey(cold, a) =>
        w.array(3).uint(15); credential(w, cold); nullAnchor(w, a)
      case ConwayRegDRep(c, deposit, a) =>
        w.array(4).uint(16); credential(w, c); coin(w, deposit); nullAnchor(w, a)
      case ConwayUnRegDRep(c, refund) => w.array(3).uint(17); credential(w, c); coin(w, refund)
      case ConwayUpdateDRep(c, a)     => w.array(3).uint(18); credential(w, c); nullAnchor(w, a)
    ()
  }

  /** A Dijkstra pool registration (`encodePoolCert`, `Shelley/TxCert.hs:446-452`, and
    * `withStakePoolParamsFlatEncoding`, `State/StakePool.hs:785-805`, cardano-ledger 8261c3ff): at
    * version 12 an array of 10 fields when `sppBlsKey` is absent, or 11 fields with `[key, proof]`
    * inserted after `sppVrf` when present. In transactions `DnsName` reads definite text
    * (`BaseTypes.hs:692-698`, `Decoder.hs:1551-1556`, cardano-ledger 8261c3ff);
    * [[PoolRelays.decodeState]] also accepts held registrations with chunked DNS text and
    * [[PoolRelays.encode]] writes canonical `StrictSeq StakePoolRelay` CBOR.
    */
  private def registration(p: StakePoolParams): Either[PoolParametersCause, Bytes] =
    val bls = p.blsKey.named
    for
      relays <- PoolRelays
        .decodeState(p.relays)
        .leftMap(PoolParametersCause.Relays(_))
        .map(PoolRelays.encode)
      metadata <- p.metadata.traverse(poolMetadata)
    yield build { w =>
      w.array(if bls.isDefined then 11 else 10).uint(3).bytes(p.id.bytes).bytes(p.vrf.bytes)
      bls.foreach(k => { w.array(2).bytes(k.key).bytes(k.proofOfPossession); () })
      coin(w, p.pledge); coin(w, p.cost)
      raw(w, EncCBOR.unitInterval.encCBOR(p.margin).bytes)
      rewardAccount(w, Convert.rewardAccountBack(p.accountAddress))
      hashSet(w, p.owners.iterator.map(_.bytes).toSet)
      w.raw(relays)
      metadata.fold({ w.nul; () })(raw(w, _))
    }

  /** `EncCBOR PoolMetadata` (`State/StakePool.hs:728-732`, cardano-ledger 8261c3ff): `[url, hash]`.
    */
  private def poolMetadata(m: PoolMetadata): Either[PoolParametersCause, Bytes] =
    Cbor
      .decode(m.bytes, Cbor.Limits.Unbounded)
      .leftMap(PoolParametersCause.MetadataDecode(_))
      .flatMap { node =>
        node.value match
          case CborValue.Arr(Vector(url, _)) =>
            url.value match
              case CborValue.Text(u) => Right(build(_.array(2).text(u).bytes(m.hash)))
              case _                 => Left(PoolParametersCause.MetadataShape(m))
          case _ => Left(PoolParametersCause.MetadataShape(m))
      }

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

  private def mismatches[R <: Relation](
      ms: NonEmptyMap[AccountAddress, Mismatch[R, Coin]]
  ): Fields =
    Fields.one(accountMap(_, ms.toSortedMap.toMap)((k, m) => mismatch(m)(coin)(k)))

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
      case WithdrawalAmountsInexactInLegacyMode(ms)   => Right(sum(4, mismatches(ms)))
      case WithdrawalPositiveNonDrainingAmountsInLegacyMode(ms) => Right(sum(4, mismatches(ms)))
      case WithdrawalAmountsExceedingOriginalBalance(ms)        => Right(sum(5, mismatches(ms)))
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
