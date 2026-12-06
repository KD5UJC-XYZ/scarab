// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import monocle.Lens
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{
  CborRead,
  DecodeField,
  DecoderVersion,
  LedgerDecodeError,
  ParamUpdate,
  ProtocolParams,
  UpdateChecks
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyPParams
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  EraTag,
  FuturePParams as StoredFuturePParams,
  Genesis,
  KeyHash,
  Mary,
  Shelley,
  ShelleyBasedEra,
  ShelleyGovState as StoredShelleyGovState,
  Sorted,
  Word64
}

// The governance state of the eras before Conway (cardano-ledger f649f975
// `eras/shelley/impl/src/Cardano/Ledger/Shelley/Governance.hs:63-192`): the genesis delegates'
// proposed updates of the parameters, for this epoch and the next, and the current, previous and
// future parameters, by era. The node's ledger state holds its flat record
// (`xyz.kd5ujc.scarab.ledger.state.ShelleyGovState`), which an era reads in and writes back
// ([[ShelleyGovStateRecord]]).

/** One genesis delegate's proposed update of era `E` 's parameters (`PParamsUpdate era`, the value
  * of `ProposedPPUpdates era`, `Shelley/PParams.hs:270-272`, cardano-ledger f649f975), with the
  * form the node keeps it in: each field's value as the bytes it was read from (ADR 0006,
  * [[KeptUpdate]]). The reference keeps the values only; the node's stored form keeps the bytes, so
  * that a field submitted in a form other than the canonical one is stored as it came, and the
  * update read from them is kept beside them. Two are equal when their updates are, as the
  * reference's `Eq` compares the values. Made only by reading bytes, from the stored form
  * ([[fromStored]]) or a body's update proposal ([[decode]], through [[KeptUpdate.decode]]), so the
  * bytes are always those the update was read from. The kept bytes reproduce the stored record; the
  * reference re-encodes the values, which a client sees in the Haskell-layout state answers
  * (`DebugEpochState`, `DebugNewEpochState`) for a proposal in a non-canonical form, a known
  * difference of the stored form (#85,
  * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7211463135).
  *
  * A proposal of the node's record may hold a field the era's parameters do not hold, which the
  * flat rule reads and applies as it does every field (`ParamUpdate.typed`,
  * `ProtocolParams.update`, `UpdateChecks.voted`): a value an earlier build kept unread (ADR 0006;
  * key 17 before the Babbage translation), which it compares by its bytes and never adopts
  * (`ParamUpdate.Typed.Unread`); a key that is not one of the era's update keys, whose value it
  * applies to a field of its record that the era does not read (the minimum UTxO value of a Mary
  * proposal pending at the Alonzo boundary, key 15, which the flat translation kept before it
  * dropped it as the reference does, so that only a state stored by such a build holds one); or a
  * value outside the type of the era's parameter, which an earlier build's decoder admitted (a
  * maximum header size past a `Word16`). Such fields are kept apart, by key, as the flat rule reads
  * them (`outside`), and take part in the equality as its vote compares them. A timely vote whose
  * winner holds one is kept as such ([[KeptFuturePParams.VotedOutside]],
  * `ShelleyPpup.votedKeptFuturePParams`) and cast as the flat rule casts it, by the record's glue
  * as it writes the record back ([[ShelleyGovStateRecord.toStored]]); the era's parameters have no
  * place for its prediction. The reference has no such proposal: a body's proposal never holds one
  * ([[decode]]), and one is read only from the node's record ([[fromRecord]]), as the flat rule
  * applies it (#85, owner decision of 2026-11-30 on the plan's question 2,
  * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7285989390).
  */
final class KeptPParamsUpdate[E <: EraTag] private (
    val update: PParamsUpdate[E],
    val outside: SortedMap[Int, ParamUpdate.Typed],
    val stored: ParamUpdate
):
  override def equals(that: Any): Boolean = that match
    case o: KeptPParamsUpdate[?] => update == o.update && outside == o.outside
    case _                       => false
  override def hashCode(): Int = (update, outside).hashCode
  override def toString: String =
    if outside.isEmpty then s"KeptPParamsUpdate($update)"
    else s"KeptPParamsUpdate($update, outside the era ${outside.mkString(", ")})"

object KeptPParamsUpdate:
  given [E <: EraTag]: CanEqual[KeptPParamsUpdate[E], KeptPParamsUpdate[E]] = CanEqual.derived

  /** The update the node keeps, read into the era at its decoder version: each stored field's bytes
    * read by its field, as [[KeptUpdate.fromStored]] reads them, and only at an era whose updates a
    * genesis delegate proposes ([[EraPParamsToBabbage]]), each as the node stored it
    * ([[DecodeAt.Reading.Stored]]): an extra entropy in any form an earlier build read and stored,
    * as the flat rule applies it. A stored form no decoder of the era gave is otherwise refused: a
    * key that is not one of the era's, or a value its field does not read, which a legacy field an
    * earlier build kept unread is (key 17 of a record stored before the Babbage translation, #85,
    * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7222565136).
    */
  def fromStored[E <: EraTag](stored: ParamUpdate)(using
      p: EraPParamsToBabbage[E],
      era: Era[E]
  ): Either[LedgerDecodeError, KeptPParamsUpdate[E]] =
    given DecodeAt = DecodeAt(
      DecoderVersion.ofVersion(era.eraProtVerLow),
      DecodeField.ParameterUpdate,
      DecodeAt.Reading.Stored
    )
    PParamsUpdate
      .readFields[E, (Int, Bytes), Unit](stored.fields.toVector.sortBy(_._1), ())(
        (k, bytes) => CborRead.decode(bytes).map(BigInt(k) -> _),
        (_, _, _) => ()
      )
      .map((update, _) => KeptPParamsUpdate(update, Sorted.empty[Int, ParamUpdate.Typed], stored))

  /** A delegate's update as the node's record of era `E` 's governance state holds it, read as the
    * flat rule applies it (#85, owner decision of 2026-11-30 on the plan's question 2,
    * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7285989390): each field the flat
    * rule keeps unread (`ParamUpdate.typed`, `Typed.Unread`) and each of a key that is not one of
    * the era's update keys kept apart as the flat rule reads it ([[outside]]); each other field
    * read as [[fromStored]] reads it, or, in a stored form the era's decoder refuses that the flat
    * rule applies (an indefinite list of two units, for one,
    * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7232304451), as the value the flat
    * rule's application of that one field to `base` gives the era's parameter
    * (`ProtocolParams.update`, read by [[ShelleyGovStateRecord.pparams]]); a value the flat rule
    * reads that the era's parameter cannot hold is kept apart too ([[outside]]). The bytes are kept
    * as they are stored.
    */
  def fromRecord[E <: EraTag](stored: ParamUpdate, base: ProtocolParams)(using
      r: ShelleyGovStateRecord[E]
  ): Either[LedgerDecodeError, KeptPParamsUpdate[E]] =
    given p: EraPParamsToBabbage[E] = r.pparamsOf
    val typed = ParamUpdate.typed(stored)
    val described = describedOf[E]
    // the one field `key` of `from` set in `into`
    def copied(d: PParam[E], from: PParamsUpdate[E], into: PParamsUpdate[E]): PParamsUpdate[E] =
      d.ppUpdate.fold(into)(u => u.ppuLens.replace(u.ppuLens.get(from))(into))
    stored.fields.toVector
      .sortBy(_._1)
      .foldLeftM((p.emptyPParamsUpdate, Sorted.empty[Int, ParamUpdate.Typed])) {
        case ((acc, outside), (key, bytes)) =>
          (typed.get(key), described.get(BigInt(key))) match
            // kept unread, or a field the era's parameters do not hold, as the flat rule reads it
            case (Some(unread @ ParamUpdate.Typed.Unread(_)), _) =>
              Right((acc, outside.updated(key, unread)))
            case (Some(value), None) => Right((acc, outside.updated(key, value)))
            // the era's parameter, as its decoder reads the stored form or as the flat rule applies
            // it; a value the flat rule reads that the parameter cannot hold, as the flat rule reads it
            case (Some(value), Some(d)) =>
              Right(
                eraRead[E](key, bytes).toOption
                  .orElse(flatRead[E](d, key, bytes, base))
                  .fold((acc, outside.updated(key, value)))(one => (copied(d, one, acc), outside))
              )
            // `typed` reads every key of the record, so none is missing from it
            case (None, _) =>
              Left(LedgerDecodeError.UnknownKey(DecodeField.ParameterUpdate, BigInt(key)))
      }
      .map((update, outside) => KeptPParamsUpdate(update, outside, stored))

  /** The parameters of era `E` an update sets, by their update's tag. */
  private def describedOf[E <: EraTag](using r: ShelleyGovStateRecord[E]): Map[BigInt, PParam[E]] =
    r.pparamsOf.eraPParams.flatMap(d => d.ppUpdate.map(u => u.ppuTag.value -> d)).toMap

  /** The one stored field `key` as the era's decoder reads it at its version
    * ([[DecodeAt.Reading.Stored]]), alone ([[fromRecord]]).
    */
  private[era] def eraRead[E <: EraTag](key: Int, bytes: Bytes)(using
      r: ShelleyGovStateRecord[E]
  ): Either[LedgerDecodeError, PParamsUpdate[E]] =
    given EraPParamsToBabbage[E] = r.pparamsOf
    given DecodeAt = DecodeAt(
      DecoderVersion.ofVersion(r.eraOf.eraProtVerLow),
      DecodeField.ParameterUpdate,
      DecodeAt.Reading.Stored
    )
    PParamsUpdate
      .readFields[E, (Int, Bytes), Unit](Vector(key -> bytes), ())(
        (k, b) => CborRead.decode(b).map(BigInt(k) -> _),
        (_, _, _) => ()
      )
      .map(_._1)

  /** The one stored field `key` of the parameter `d` as the flat rule applies it to `base`
    * (`ProtocolParams.update`), read back into the era's parameter ([[fromRecord]]).
    */
  private[era] def flatRead[E <: EraTag](
      d: PParam[E],
      key: Int,
      bytes: Bytes,
      base: ProtocolParams
  )(using
      r: ShelleyGovStateRecord[E]
  ): Option[PParamsUpdate[E]] =
    for
      u <- d.ppUpdate
      applied <- ProtocolParams.update(base, ParamUpdate(Map(key -> bytes)))(using r.sbe).toOption
      pp <- r.pparams(applied).toOption
    yield u.ppuLens.replace(Some(d.ppLens.get(pp)))(r.pparamsOf.emptyPParamsUpdate)

  /** The parameter of era `E` the update's tag `key` sets, if one is ([[fromRecord]]). */
  private[era] def parameterOf[E <: EraTag](key: Int)(using
      r: ShelleyGovStateRecord[E]
  ): Option[PParam[E]] = describedOf[E].get(BigInt(key))

  /** `DecCBOR (PParamsUpdate era)` ([[PParamsUpdate.decodeFields]]) of one delegate's proposed
    * update in a body's update proposal, read at `at` ([[KeptUpdate.decode]]), and only at an era
    * whose updates a genesis delegate proposes ([[EraPParamsToBabbage]]): each field's value kept
    * as the bytes it was read from ([[CborRead.kept]]), the form a proposal is stored in (ADR
    * 0006). A tag outside `Int` is refused as an unknown key of the update.
    */
  private[era] def decode[E <: EraTag](n: Node)(using
      p: EraPParamsToBabbage[E],
      at: DecodeAt
  ): Either[LedgerDecodeError, KeptPParamsUpdate[E]] =
    for
      (update, fields) <- PParamsUpdate.decodeFields[E](n)
      kept <- fields
        .traverse((tag, v) =>
          Either
            .cond(tag.isValidInt, tag.toInt -> CborRead.kept(v), tag)
            .leftMap(LedgerDecodeError.UnknownKey(DecodeField.ParameterUpdate, _))
        )
        .map(fs => ParamUpdate(fs.toMap))
    yield KeptPParamsUpdate(update, Sorted.empty[Int, ParamUpdate.Typed], kept)

/** The proposed updates of the genesis delegates (`newtype ProposedPPUpdates era`,
  * `Shelley/PParams.hs:270-272`, cardano-ledger f649f975), each kept with its stored form
  * ([[KeptPParamsUpdate]]). Equal as the reference's derived `Eq` (`:274`), by the updates.
  */
final case class KeptProposedPPUpdates[E <: EraTag](
    updates: SortedMap[KeyHash[Genesis], KeptPParamsUpdate[E]]
):
  /** The reference's `ProposedPPUpdates era`: the updates without their stored form, in the order
    * of the delegates' key hashes, as the reference's `Map` keeps them.
    */
  def proposed: ProposedPPUpdates[E] = ProposedPPUpdates(updates.transform((_, u) => u.update))

object KeptProposedPPUpdates:
  given [E <: EraTag]: CanEqual[KeptProposedPPUpdates[E], KeptProposedPPUpdates[E]] =
    CanEqual.derived

  /** `emptyPPPUpdates` (`Shelley/PParams.hs:294-295`, cardano-ledger f649f975). */
  def empty[E <: EraTag]: KeptProposedPPUpdates[E] = KeptProposedPPUpdates(Sorted.empty)

/** The future parameters of the era's governance state (`sgsFuturePParams :: FuturePParams era`,
  * `Shelley/Governance.hs:68`, cardano-ledger f649f975), kept with what PPUP did to them, from
  * which the node writes them back into its record ([[ShelleyGovStateRecord.toStored]]). The
  * reference's PPUP sets them on every timely update to `PotentialPParamsUpdate (votedFuturePParams
  * curProposals pp quorumN)` (`Shelley/Rules/Ppup.hs:180-192`, cardano-ledger f649f975), whatever
  * the update changed of the proposals, an empty one or one that proposes again what they hold
  * among them, and the node's flat rule writes its vote then too. The node's record holds fields
  * the era's parameters do not, and proposals may hold such fields ([[KeptPParamsUpdate.outside]]),
  * so the vote is kept as PPUP cast it, not inferred where the record is written back (#85).
  */
enum KeptFuturePParams[E <: EraTag]:
  /** Future parameters no timely update voted since the record was read: as the node's record holds
    * them ([[ShelleyGovStateRecord.fromStored]]), or as a rule set them
    * (`futurePParamsShelleyGovStateL`). Written back over the record's future parameters, or its
    * current ones where it has none.
    */
  case NotVoted(held: FuturePParams[E])

  /** A timely update's `PotentialPParamsUpdate (votedFuturePParams curProposals pp quorumN)`: the
    * parameters of the one winning update, which holds no field outside the era's parameters, or
    * none. Written back over the record's current parameters, those the vote applies the update to
    * (PPUP's `pp`), as the flat rule votes on them.
    */
  case Voted(prediction: Option[PParams[E]])

  /** A timely update's vote whose one winning update (`winner`) holds a field outside the era's
    * parameters ([[KeptPParamsUpdate.outside]]), which the era's parameters cannot hold. Written
    * back as the flat rule's vote on this epoch's proposals (`UpdateChecks.voted` on the record's
    * current parameters), as the flat rule writes it (#85, owner decision of 2026-11-30 on the
    * plan's question 2, https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7285989390).
    */
  case VotedOutside(winner: KeptPParamsUpdate[E])

  /** The reference's `FuturePParams era`: the record's or a rule's, or the vote's prediction; of a
    * winner holding a field outside the era's parameters, `PotentialPParamsUpdate Nothing`, the
    * era's parameters having no place for its prediction, which the record alone holds.
    */
  def future: FuturePParams[E] = this match
    case NotVoted(held)    => held
    case Voted(prediction) => FuturePParams.PotentialPParamsUpdate(prediction)
    case VotedOutside(_)   => FuturePParams.PotentialPParamsUpdate(None)

object KeptFuturePParams:
  given [E <: EraTag]: CanEqual[KeptFuturePParams[E], KeptFuturePParams[E]] = CanEqual.derived

/** `data ShelleyGovState era` (`Shelley/Governance.hs:63-70`, cardano-ledger f649f975): the
  * proposed updates of this epoch and of the next, and the current, previous and future parameters,
  * in the reference's order, the order its `EncCBOR` writes them in (`:108-122`). The proposals are
  * kept with their stored form ([[KeptProposedPPUpdates]]), and the future parameters with what
  * PPUP did to them ([[KeptFuturePParams]]).
  */
final case class ShelleyGovState[E <: EraTag](
    sgsCurProposals: KeptProposedPPUpdates[E],
    sgsFutureProposals: KeptProposedPPUpdates[E],
    sgsCurPParams: PParams[E],
    sgsPrevPParams: PParams[E],
    sgsFuturePParams: KeptFuturePParams[E]
)

object ShelleyGovState:
  given [E <: EraTag]: CanEqual[ShelleyGovState[E], ShelleyGovState[E]] = CanEqual.derived

  /** `emptyShelleyGovState` (`Shelley/Governance.hs:185-192`, cardano-ledger f649f975): no
    * proposal, the empty parameters and no future update.
    */
  def emptyShelleyGovState[E <: EraTag](using p: EraPParams[E]): ShelleyGovState[E] =
    ShelleyGovState[E](
      KeptProposedPPUpdates.empty[E],
      KeptProposedPPUpdates.empty[E],
      p.emptyPParams,
      p.emptyPParams,
      KeptFuturePParams.NotVoted(FuturePParams.NoPParamsUpdate())
    )

  /** `curPParamsShelleyGovStateL` (`Shelley/Governance.hs:74-75`, cardano-ledger f649f975). */
  def curPParamsShelleyGovStateL[E <: EraTag]: Lens[ShelleyGovState[E], PParams[E]] =
    Lens[ShelleyGovState[E], PParams[E]](_.sgsCurPParams)(v => _.copy(sgsCurPParams = v))

  /** `prevPParamsShelleyGovStateL` (`Shelley/Governance.hs:77-78`, cardano-ledger f649f975). */
  def prevPParamsShelleyGovStateL[E <: EraTag]: Lens[ShelleyGovState[E], PParams[E]] =
    Lens[ShelleyGovState[E], PParams[E]](_.sgsPrevPParams)(v => _.copy(sgsPrevPParams = v))

  /** `futurePParamsShelleyGovStateL` (`Shelley/Governance.hs:80-82`, cardano-ledger f649f975), on
    * the reference's `FuturePParams era` ([[KeptFuturePParams.future]]). Parameters set through it
    * are no timely update's vote ([[KeptFuturePParams.NotVoted]]); PPUP sets its vote itself.
    */
  def futurePParamsShelleyGovStateL[E <: EraTag]: Lens[ShelleyGovState[E], FuturePParams[E]] =
    Lens[ShelleyGovState[E], FuturePParams[E]](_.sgsFuturePParams.future)(v =>
      _.copy(sgsFuturePParams = KeptFuturePParams.NotVoted(v))
    )

/** Which of the governance state's proposed updates a refusal to read it names. */
enum ShelleyProposals:
  /** `sgsCurProposals`. */
  case Current

  /** `sgsFutureProposals`. */
  case Future

/** Why the node's flat record of a governance state before Conway cannot be read into an era's
  * [[ShelleyGovState]]. None is a verdict of the rules, and only a damaged record gives either: a
  * proposal's field the flat rule keeps unread, or holds in a stored form it applies, is read as
  * the flat rule applies it ([[KeptPParamsUpdate.fromRecord]]), so [[Proposal]] names a key that is
  * not one of the era's update keys or a value the era's parameter cannot hold (#85,
  * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7222565136).
  */
enum ShelleyGovStateReadError:
  /** A parameter record outside the era's types ([[PParamsError]]). */
  case Parameters(params: GovStateParams, error: PParamsError)

  /** A delegate's proposed update that the era's decoder does not read. */
  case Proposal(proposals: ShelleyProposals, genesis: KeyHash[Genesis], error: LedgerDecodeError)

/** How era `E` reads the node's flat record of its governance state (the flat
  * [[xyz.kd5ujc.scarab.ledger.state.ShelleyGovState]]) into its [[ShelleyGovState]] and writes it
  * back: glue while the node's ledger state holds the flat record (#85). The flat parameters hold
  * every era's fields and the era's record only its own, so the era's record is written back over
  * the record it was read from, whose other fields it keeps; the proposals are written back as the
  * bytes they keep. One instance per era, in the companion.
  */
sealed trait ShelleyGovStateRecord[E <: EraTag]:
  /** The era's fields of the node's parameters. */
  def pparams(p: ProtocolParams): Either[PParamsError, PParams[E]]

  /** The node's parameters `base` with the era's fields those of `pp`. */
  def storedPParams(pp: PParams[E], base: ProtocolParams): ProtocolParams

  /** The era's parameter and proposal classes: an era whose updates a genesis delegate proposes. */
  def pparamsOf: EraPParamsToBabbage[E]
  def eraOf: Era[E]

  /** The era as the flat rules name it, which applies a stored proposal as they do. */
  def sbe: ShelleyBasedEra[E]

object ShelleyGovStateRecord:
  // Shelley's, Allegra's and Mary's parameters are one record (`ShelleyPParams`,
  // `Shelley/PParams.hs:98-133`, `Allegra/PParams.hs:14`, `Mary/PParams.hs:21`, cardano-ledger
  // f649f975), read from and written to the node's by its own reader and writer.
  given shelley: ShelleyGovStateRecord[Shelley] with
    def pparams(
        p: ProtocolParams
    ): Either[PParamsError, PParams[Shelley]] =
      ShelleyPParams.fromStored(p).map(PParams[Shelley](_))
    def storedPParams(
        pp: PParams[Shelley],
        base: ProtocolParams
    ): ProtocolParams = ShelleyPParams.toStored(pp.hkd, base)
    def pparamsOf: EraPParamsToBabbage[Shelley] = EraPParamsToBabbage.shelley
    def eraOf: Era[Shelley] = Era.shelley
    def sbe: ShelleyBasedEra[Shelley] = ShelleyBasedEra.SShelley

  given allegra: ShelleyGovStateRecord[Allegra] with
    def pparams(
        p: ProtocolParams
    ): Either[PParamsError, PParams[Allegra]] =
      ShelleyPParams.fromStored(p).map(PParams[Allegra](_))
    def storedPParams(
        pp: PParams[Allegra],
        base: ProtocolParams
    ): ProtocolParams = ShelleyPParams.toStored(pp.hkd, base)
    def pparamsOf: EraPParamsToBabbage[Allegra] = EraPParamsToBabbage.allegra
    def eraOf: Era[Allegra] = Era.allegra
    def sbe: ShelleyBasedEra[Allegra] = ShelleyBasedEra.SAllegra

  given mary: ShelleyGovStateRecord[Mary] with
    def pparams(
        p: ProtocolParams
    ): Either[PParamsError, PParams[Mary]] =
      ShelleyPParams.fromStored(p).map(PParams[Mary](_))
    def storedPParams(
        pp: PParams[Mary],
        base: ProtocolParams
    ): ProtocolParams = ShelleyPParams.toStored(pp.hkd, base)
    def pparamsOf: EraPParamsToBabbage[Mary] = EraPParamsToBabbage.mary
    def eraOf: Era[Mary] = Era.mary
    def sbe: ShelleyBasedEra[Mary] = ShelleyBasedEra.SMary

  given alonzo: ShelleyGovStateRecord[Alonzo] with
    def pparams(
        p: ProtocolParams
    ): Either[PParamsError, PParams[Alonzo]] =
      AlonzoPParams.fromStored(p).map(PParams[Alonzo](_))
    def storedPParams(
        pp: PParams[Alonzo],
        base: ProtocolParams
    ): ProtocolParams = AlonzoPParams.toStored(pp.hkd, base)
    def pparamsOf: EraPParamsToBabbage[Alonzo] = EraPParamsToBabbage.alonzo
    def eraOf: Era[Alonzo] = Era.alonzo
    def sbe: ShelleyBasedEra[Alonzo] = ShelleyBasedEra.SAlonzo

  given babbage: ShelleyGovStateRecord[Babbage] with
    def pparams(
        p: ProtocolParams
    ): Either[PParamsError, PParams[Babbage]] =
      BabbagePParams.fromStored(p).map(PParams[Babbage](_))
    def storedPParams(
        pp: PParams[Babbage],
        base: ProtocolParams
    ): ProtocolParams = BabbagePParams.toStored(pp.hkd, base)
    def pparamsOf: EraPParamsToBabbage[Babbage] = EraPParamsToBabbage.babbage
    def eraOf: Era[Babbage] = Era.babbage
    def sbe: ShelleyBasedEra[Babbage] = ShelleyBasedEra.SBabbage

  /** A parameter record of the node's (`stored`) as era `E` reads it (`pp`), made only by
    * [[readPParams]], so that `pp` is the record's reading by the era's record: a later read of the
    * very same record may take `pp` instead of reading it again ([[fromStored]], #85).
    */
  final class ReadPParams[E <: EraTag] private[ShelleyGovStateRecord] (
      val stored: ProtocolParams,
      val pp: PParams[E]
  )

  /** The parameter record `stored` read into era `E` 's ([[ShelleyGovStateRecord.pparams]]), kept
    * with the record it was read from ([[ReadPParams]]).
    */
  def readPParams[E <: EraTag](stored: ProtocolParams)(using
      r: ShelleyGovStateRecord[E]
  ): Either[PParamsError, ReadPParams[E]] =
    r.pparams(stored).map(ReadPParams[E](stored, _))

  /** The node's flat record read into era `E` 's: each parameter record by the era's fields, each
    * proposed update by the era's decoder, with the bytes it keeps.
    */
  def fromStored[E <: EraTag](g: StoredShelleyGovState)(using
      r: ShelleyGovStateRecord[E]
  ): Either[ShelleyGovStateReadError, ShelleyGovState[E]] = fromStored[E](g, None)

  /** [[fromStored]], a parameter record that is the very record `known` was read from given as
    * `known` read it rather than read again: a reading is a function of the record alone, so it is
    * the reading [[fromStored]] would make, and a record `known` read was read without a refusal
    * (#85).
    */
  def fromStored[E <: EraTag](g: StoredShelleyGovState, known: Option[ReadPParams[E]])(using
      r: ShelleyGovStateRecord[E]
  ): Either[ShelleyGovStateReadError, ShelleyGovState[E]] =
    def params(which: GovStateParams, p: ProtocolParams) =
      known
        .collect { case read if read.stored eq p => read.pp }
        .fold(r.pparams(p))(Right(_))
        .leftMap(ShelleyGovStateReadError.Parameters(which, _))
    def proposals(which: ShelleyProposals, ps: SortedMap[KeyHash[Genesis], ParamUpdate]) =
      ps.toVector
        .traverse((genesis, stored) =>
          KeptPParamsUpdate
            .fromRecord[E](stored, g.curPParams)
            .bimap(ShelleyGovStateReadError.Proposal(which, genesis, _), genesis -> _)
        )
        .map(kvs => KeptProposedPPUpdates[E](Sorted.map(kvs)))
    val future: Either[ShelleyGovStateReadError, FuturePParams[E]] = g.futurePParams match
      case StoredFuturePParams.NoPParamsUpdate => Right(FuturePParams.NoPParamsUpdate())
      case StoredFuturePParams.DefinitePParamsUpdate(p) =>
        params(GovStateParams.Future, p).map(FuturePParams.DefinitePParamsUpdate(_))
      case StoredFuturePParams.PotentialPParamsUpdate(p) =>
        p.traverse(params(GovStateParams.Future, _)).map(FuturePParams.PotentialPParamsUpdate(_))
    (
      proposals(ShelleyProposals.Current, g.curProposals),
      proposals(ShelleyProposals.Future, g.futureProposals),
      params(GovStateParams.Current, g.curPParams),
      params(GovStateParams.Previous, g.prevPParams),
      future.map(KeptFuturePParams.NotVoted(_))
    ).mapN(ShelleyGovState[E](_, _, _, _, _))

  /** Era `E` 's record written back over the node's flat record `base`: each parameter record over
    * `base` 's of the same place, whose other eras' fields it keeps, and each proposed update as
    * the bytes it keeps. The future parameters are written as PPUP left them
    * ([[KeptFuturePParams]]): those no timely update voted over `base` 's future ones, or its
    * current ones where it has none; a timely update's prediction over `base` 's current ones, to
    * which the vote applies the winning update (`votedFuturePParams`,
    * `Shelley/Rules/Ppup.hs:180-192`, cardano-ledger f649f975), as the flat rule does on every
    * timely update, however little it changed the proposals; and a vote whose winner holds a field
    * outside the era's parameters ([[KeptPParamsUpdate.outside]]) as the flat rule's vote on this
    * epoch's proposals (`UpdateChecks.voted` on `base` 's current parameters, with `quorum`), which
    * sets the field, or, for a value the era cannot hold, gives parameters the era cannot read, as
    * the flat rule would hold them (#85, owner decision of 2026-11-30 on the plan's question 2).
    * The inverse of [[fromStored]]: a record read from `base` is written back as `base`.
    */
  def toStored[E <: EraTag](g: ShelleyGovState[E], base: StoredShelleyGovState, quorum: Word64)(
      using r: ShelleyGovStateRecord[E]
  ): StoredShelleyGovState =
    def proposals(ps: KeptProposedPPUpdates[E]): SortedMap[KeyHash[Genesis], ParamUpdate] =
      ps.updates.transform((_, kept) => kept.stored)
    val current = proposals(g.sgsCurProposals)
    val future = g.sgsFuturePParams match
      case KeptFuturePParams.NotVoted(held) =>
        val futureBase = base.futurePParams.nextParams.getOrElse(base.curPParams)
        held match
          case FuturePParams.NoPParamsUpdate() => StoredFuturePParams.NoPParamsUpdate
          case FuturePParams.DefinitePParamsUpdate(pp) =>
            StoredFuturePParams.DefinitePParamsUpdate(r.storedPParams(pp, futureBase))
          case FuturePParams.PotentialPParamsUpdate(pp) =>
            StoredFuturePParams.PotentialPParamsUpdate(pp.map(r.storedPParams(_, futureBase)))
      case KeptFuturePParams.Voted(prediction) =>
        StoredFuturePParams.PotentialPParamsUpdate(
          prediction.map(r.storedPParams(_, base.curPParams))
        )
      case KeptFuturePParams.VotedOutside(_) =>
        StoredFuturePParams.PotentialPParamsUpdate(
          UpdateChecks.voted[E](
            base.curPParams,
            current.iterator.map((k, u) => k.bytes -> u).toMap,
            quorum
          )(using r.sbe)
        )
    StoredShelleyGovState(
      current,
      proposals(g.sgsFutureProposals),
      r.storedPParams(g.sgsCurPParams, base.curPParams),
      r.storedPParams(g.sgsPrevPParams, base.prevPParams),
      future
    )
