// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.data.NonEmptyChain
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError, Node}
import xyz.kd5ujc.scarab.ledger.{Block, DecoderVersion, PosixClock, ProtocolParams, TxIn}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoEraPParams,
  Relation,
  EraPParams,
  EraTx as EraTxOf,
  EraTxError,
  IsPhase2Valid,
  Mismatch,
  PParams,
  PParamsError,
  ScriptVerdictUnavailable,
  ShelleyGovStateReadError,
  ShelleyGovStateRecord,
  Tx,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxoPredFailure,
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  LedgerMempoolDefect,
  LedgerMempoolEra,
  LedgerMempoolRun,
  LedgerValidatedTx,
  ShelleyLedgerPredFailure,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  EraTag,
  GovState,
  Mary,
  Shelley,
  ShelleyGovState as StoredShelleyGovState
}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

// The pool's transactions of the eras from Shelley to Babbage on the era rules: read into the era's
// types, measured as each era's consensus measures them, and judged by the era's `ApplyTx`
// ([[LedgerMempoolRun]]), as Conway's are ([[ConwayRead]], [[ConwayPoolLedger]]).

/** A transaction of an era from Shelley to Babbage as a client or a peer submitted it, read into
  * the era's types in the layout of the pool's ledger: its parts as they were received, with the
  * flag, and the transaction in the era's types, which the rules judge. The two are set together
  * ([[withIsValid]]), so they hold the same flag.
  */
final case class EarlierRead[E <: EraTag] private (
    era: LedgerMempoolEra[E],
    parts: Block.Transaction,
    tx: Tx[TxLevel.Top, E]
):
  private val t: EraTxOf[E] = EarlierEras.eraTx(era)

  /** The id, the hash of the body. */
  def id: Bytes = parts.id

  /** The era as the hard-fork combinator names it. */
  def protocolEra: Era = EarlierEras.protocolEra(era)

  /** The transaction as the reference writes it to relay and to list it
    * ([[EraInjection.envelope]]): before Alonzo `[body, witnesses, auxiliary data or null]`, from
    * Alonzo with the flag.
    */
  lazy val raw: Bytes = EraInjection.envelope(parts, protocolEra)

  /** `sizeTxF` of the era (`sizeShelleyTxF`, `Shelley/Tx.hs:151-173`; `sizeAlonzoTxF`,
    * `Alonzo/Tx.hs:323-332`, cardano-ledger f649f975).
    */
  def size: Long = t.sizeTxF[TxLevel.Top](tx)(using t.bodyOf.top)

  /** What the transaction reads from the UTxO set, which the pool fetches from the store before the
    * rules run: every input of its body (`allInputsTxBodyF`).
    */
  def inputs: Set[TxIn] = t.bodyOf.allInputs(t.body[TxLevel.Top](tx)(using t.bodyOf.top))

  /** The ordinary output indices of the transaction. The next index is reserved for a possible
    * collateral return in Babbage.
    */
  private[mempool] def outputCount: Int =
    val body = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    t.bodyOf.outputs[TxLevel.Top](body)(using t.bodyOf.top).size

  /** The two forms with the flag `valid` (`tx & isValidTxL .~ valid`), in an era that has the flag;
    * none before Alonzo.
    */
  def withIsValid(valid: IsPhase2Valid): Option[EarlierRead[E]] =
    EarlierEras
      .withIsValid(era, tx, valid)
      .map(EarlierRead(era, parts.copy(isValid = valid == IsPhase2Valid.Phase2Valid), _))

object EarlierRead:
  /** The transaction of `era` whose parts `parts` are, read by the era's decoders in `layout`: the
    * projection's failure where the era's decoders refuse what the flat ones read.
    */
  def of[E <: EraTag](
      era: LedgerMempoolEra[E],
      parts: Block.Transaction,
      layout: StateLayout
  ): Either[EraTxError, EarlierRead[E]] =
    EarlierEras.decode(era, parts, layout).map(EarlierRead(era, parts, _))

  /** A transaction of `era` read in wire field order from a submitted envelope node. */
  def fromNode[E <: EraTag](
      era: LedgerMempoolEra[E],
      node: Node,
      layout: StateLayout,
      detached: Boolean
  ): Either[(Option[Bytes], EraTxError), EarlierRead[E]] =
    val version = DecoderVersion.of(EarlierEras.protocolEra(era))
    era match
      case LedgerMempoolEra.SShelley =>
        ShelleyTx
          .fromEnvelopeNode(node, layout, version, detached)
          .map((parts, tx) => EarlierRead(era, parts, tx))
      case LedgerMempoolEra.SAllegra =>
        AllegraTx
          .fromEnvelopeNode(node, layout, version, detached)
          .map((parts, tx) => EarlierRead(era, parts, tx))
      case LedgerMempoolEra.SMary =>
        MaryTx
          .fromEnvelopeNode(node, layout, version, detached)
          .map((parts, tx) => EarlierRead(era, parts, tx))
      case LedgerMempoolEra.SAlonzo =>
        AlonzoTx
          .fromEnvelopeNode(node, layout, version, detached)
          .map((parts, tx) => EarlierRead(era, parts, tx))
      case LedgerMempoolEra.SBabbage =>
        BabbageTx
          .fromEnvelopeNode(node, layout, version, detached)
          .map((parts, tx) => EarlierRead(era, parts, tx))

  /** A transaction translated into `era` from the one before (`translateEra`), its parts those it
    * was read from, the flag as the translation set it.
    */
  private[mempool] def translated[E <: EraTag](
      era: LedgerMempoolEra[E],
      parts: Block.Transaction,
      tx: Tx[TxLevel.Top, E]
  ): EarlierRead[E] = EarlierRead(era, parts, tx)

/** A transaction of an era from Shelley to Babbage the pool holds: the transaction with the flag of
  * its verdict, and what it was validated with (`Validated (GenTx (ShelleyBlock proto era))`,
  * `ShelleyValidatedTx`, ouroboros-consensus 82ecba32 `Shelley/Ledger/Mempool.hs:138-141`;
  * [[LedgerValidatedTx]]).
  */
final case class EarlierAdmitted[E <: EraTag](
    read: EarlierRead[E],
    validated: LedgerValidatedTx[E],
    admissionTables: Option[Held.AdmissionTables] = None
)

/** The refusal of a transaction of `era`: LEDGER's failures in the reference's order, or a
  * measure's (`ApplyTxError era`), each in the era's types.
  */
final case class EarlierRefusal[E <: EraTag](
    era: LedgerMempoolEra[E],
    failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]
)

/** Why the pool has no verdict on a transaction of an era from Shelley to Babbage, none of them a
  * refusal of it: the node's own limits and defects, which no peer is charged for.
  */
enum EarlierUnjudged extends DomainError:
  /** A script the evaluator gave no verdict for: answered as Conway's is, the client's service
    * unavailable and the peer's connection closed.
    */
  case Unavailable(cause: ScriptVerdictUnavailable)

  /** A stored output of the transaction's inputs that the era's types cannot read. */
  case UtxoState(cause: UtxoStateDefect.StoredOutput)

  /** The node's record of the governance state cannot be read into the era's. */
  case GovStateRead(cause: ShelleyGovStateReadError)

  /** The node's two readings of the transaction disagree: the era's decoders refuse what the flat
    * ones read ([[EarlierRead.of]]).
    */
  case Projection(cause: EraTxError)

  def message: String = this match
    case Unavailable(cause)  => s"no verdict on a script: ${cause.reason}"
    case UtxoState(cause)    => s"a stored output the era's types cannot read: $cause"
    case GovStateRead(cause) => s"the governance state cannot be read: $cause"
    case Projection(cause)   => s"the era's decoders refuse the transaction: $cause"

object EarlierUnjudged:
  /** What a defect of the era's rules on the transaction `id` comes to for the pool, as Conway's
    * ([[ConwayUnjudged.rejection]]): a defect the flat rules raise too keeps their route, a
    * quantity of the state out of range is the state's, the rest no verdict.
    */
  def rejection(id: Bytes, defect: LedgerMempoolDefect): Rejection = defect match
    case LedgerMempoolDefect.Unavailable(cause) =>
      Rejection.EarlierUnjudged(Some(id), Unavailable(cause))
    case LedgerMempoolDefect.Ledger(cause) => Rejection.Ledger(cause)
    case LedgerMempoolDefect.UtxoState(UtxoStateDefect.Vocab(error)) =>
      Rejection.Ledger(xyz.kd5ujc.scarab.ledger.LedgerFailure.StateOutOfRange(id, error))
    case LedgerMempoolDefect.UtxoState(cause: UtxoStateDefect.StoredOutput) =>
      Rejection.EarlierUnjudged(Some(id), UtxoState(cause))
    case LedgerMempoolDefect.GovStateRead(cause) =>
      Rejection.EarlierUnjudged(Some(id), GovStateRead(cause))

/** What a transaction of an era from Shelley to Babbage is judged with besides the ledger: the slot
  * (`mkMempoolEnv`), and the reference's `Globals` and the UTXO rules' context but for the
  * validation ([[LedgerMempoolRun.Judging]]): the network, the system start and the era history of
  * the clock at the pool's tip, the Plutus backend and the signature verifiers.
  */
final case class EarlierPoolEnv(slot: BigInt, judging: LedgerMempoolRun.Judging)

object EarlierPoolEnv:
  /** The environment of a transaction of the pool in `era`, judged at `slot`. A clock with no
    * horizon ([[PosixClock.Total]], pools of tests without a chain) is one era with no end of the
    * geometry's slots ([[DijkstraPoolEnv.horizonOf]]).
    */
  def of(env: MempoolEnv, slot: BigInt, era: Era): EarlierPoolEnv =
    val clock = env.clock.fold(PosixClock.total(env.globals.systemStart, env.geometry))(_(era))
    val (start, horizon) = DijkstraPoolEnv.horizonOf(clock, env.rules)
    EarlierPoolEnv(
      slot,
      LedgerMempoolRun.Judging(
        env.rules,
        env.globals.network,
        start,
        horizon,
        env.evaluator,
        env.verdicts,
        env.decoder
      )
    )

/** What differs between the eras from Shelley to Babbage for the pool, each by an exhaustive match
  * on the era's witness ([[LedgerMempoolEra]]).
  */
object EarlierEras:
  /** The era as the hard-fork combinator names it. */
  def protocolEra[E <: EraTag](era: LedgerMempoolEra[E]): Era = era match
    case LedgerMempoolEra.SShelley => Era.Shelley
    case LedgerMempoolEra.SAllegra => Era.Allegra
    case LedgerMempoolEra.SMary    => Era.Mary
    case LedgerMempoolEra.SAlonzo  => Era.Alonzo
    case LedgerMempoolEra.SBabbage => Era.Babbage

  def eraTx[E <: EraTag](era: LedgerMempoolEra[E]): EraTxOf[E] = era match
    case LedgerMempoolEra.SShelley => EraTxOf.shelley
    case LedgerMempoolEra.SAllegra => EraTxOf.allegra
    case LedgerMempoolEra.SMary    => EraTxOf.mary
    case LedgerMempoolEra.SAlonzo  => EraTxOf.alonzo
    case LedgerMempoolEra.SBabbage => EraTxOf.babbage

  /** The node's record of the era's governance state, Shelley's. */
  def govIs[E <: EraTag](era: LedgerMempoolEra[E]): GovState[E] =:= StoredShelleyGovState =
    era match
      case LedgerMempoolEra.SShelley => summon[GovState[Shelley] =:= StoredShelleyGovState]
      case LedgerMempoolEra.SAllegra => summon[GovState[Allegra] =:= StoredShelleyGovState]
      case LedgerMempoolEra.SMary    => summon[GovState[Mary] =:= StoredShelleyGovState]
      case LedgerMempoolEra.SAlonzo  => summon[GovState[Alonzo] =:= StoredShelleyGovState]
      case LedgerMempoolEra.SBabbage => summon[GovState[Babbage] =:= StoredShelleyGovState]

  /** The parameters in force, `p`, read into the era's. */
  def pparams[E <: EraTag](
      era: LedgerMempoolEra[E],
      p: ProtocolParams
  ): Either[PParamsError, PParams[E]] = era match
    case LedgerMempoolEra.SShelley => ShelleyGovStateRecord.shelley.pparams(p)
    case LedgerMempoolEra.SAllegra => ShelleyGovStateRecord.allegra.pparams(p)
    case LedgerMempoolEra.SMary    => ShelleyGovStateRecord.mary.pparams(p)
    case LedgerMempoolEra.SAlonzo  => ShelleyGovStateRecord.alonzo.pparams(p)
    case LedgerMempoolEra.SBabbage => ShelleyGovStateRecord.babbage.pparams(p)

  /** The parts `parts` read by the era's decoders, a pool's parameters in `layout`. */
  def decode[E <: EraTag](
      era: LedgerMempoolEra[E],
      parts: Block.Transaction,
      layout: StateLayout
  ): Either[EraTxError, Tx[TxLevel.Top, E]] = era match
    case LedgerMempoolEra.SShelley => ShelleyTx.decode(parts, layout)
    case LedgerMempoolEra.SAllegra => AllegraTx.decode(parts, layout)
    case LedgerMempoolEra.SMary    => MaryTx.decode(parts, layout)
    case LedgerMempoolEra.SAlonzo  => AlonzoTx.decode(parts, layout)
    case LedgerMempoolEra.SBabbage => BabbageTx.decode(parts, layout)

  /** `tx & isValidTxL .~ valid` in an era that has the flag, Alonzo and Babbage; none before. */
  def withIsValid[E <: EraTag](
      era: LedgerMempoolEra[E],
      tx: Tx[TxLevel.Top, E],
      valid: IsPhase2Valid
  ): Option[Tx[TxLevel.Top, E]] = era match
    case LedgerMempoolEra.SShelley | LedgerMempoolEra.SAllegra | LedgerMempoolEra.SMary => None
    case LedgerMempoolEra.SAlonzo  => Some(tx.withIsValid(valid))
    case LedgerMempoolEra.SBabbage => Some(tx.withIsValid(valid))

  /** `isIncorrectClaimedFlag` of the era (`SupportsTwoPhaseValidation`, ouroboros-consensus
    * 82ecba32 `Shelley/Eras.hs:272-313`): the only failure is UTXOS's `ValidationTagMismatch`,
    * under LEDGER's UTXOW and UTXO, whatever the flag it names: Alonzo's one nesting; Babbage's
    * two, through Babbage's UTXOW and Alonzo's, and through Babbage's UTXOW's own UTXO failure.
    * None before Alonzo, whose eras have no such class.
    */
  def isIncorrectClaimedFlag[E <: EraTag](
      era: LedgerMempoolEra[E],
      failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]
  ): Boolean =
    failures.length == 1 && (era match
      case LedgerMempoolEra.SShelley | LedgerMempoolEra.SAllegra | LedgerMempoolEra.SMary => false
      case LedgerMempoolEra.SAlonzo  => alonzoTagMismatch(failures.head)
      case LedgerMempoolEra.SBabbage => babbageTagMismatch(failures.head))

  private def tagMismatch[A <: EraTag](u: AlonzoUtxoPredFailure[A]): Boolean = u match
    case AlonzoUtxoPredFailure.UtxosFailure(s) =>
      s match
        case AlonzoUtxosPredFailure.ValidationTagMismatch(_, _) => true
        case _                                                  => false
    case _ => false

  private def alonzoTagMismatch(f: ShelleyLedgerPredFailure[Alonzo]): Boolean = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w) => alonzoUtxowTagMismatch(w)
    case _                                        => false

  private def alonzoUtxowTagMismatch(w: AlonzoUtxowPredFailure[Alonzo]): Boolean = w match
    case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(s) => alonzoShelleyUtxow(s)
    case _                                                         => false

  private def alonzoShelleyUtxow(s: ShelleyUtxowPredFailure[Alonzo]): Boolean = s match
    case ShelleyUtxowPredFailure.UtxoFailure(u) => alonzoUtxo(u)
    case _                                      => false

  private def alonzoUtxo(u: AlonzoUtxoPredFailure[Alonzo]): Boolean = tagMismatch[Alonzo](u)

  private def babbageTagMismatch(f: ShelleyLedgerPredFailure[Babbage]): Boolean = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w) => babbageUtxowTagMismatch(w)
    case _                                        => false

  private def babbageUtxowTagMismatch(w: BabbageUtxowPredFailure[Babbage]): Boolean = w match
    case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a) => babbageAlonzoUtxow(a)
    case BabbageUtxowPredFailure.UtxoFailure(u)                     => babbageUtxo(u)
    case _                                                          => false

  private def babbageAlonzoUtxow(a: AlonzoUtxowPredFailure[Babbage]): Boolean = a match
    case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(s) => babbageShelleyUtxow(s)
    case _                                                         => false

  private def babbageShelleyUtxow(s: ShelleyUtxowPredFailure[Babbage]): Boolean = s match
    case ShelleyUtxowPredFailure.UtxoFailure(u) => babbageUtxo(u)
    case _                                      => false

  private def babbageUtxo(u: BabbageUtxoPredFailure[Babbage]): Boolean = u match
    case BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(a) => tagMismatch[Babbage](a)
    case _                                                        => false

  /** `txMeasurePhase1` of the era (ouroboros-consensus 82ecba32 `Shelley/Ledger/Mempool.hs`): from
    * Shelley to Mary the size alone (`txInBlockSize`, `:402-415`, the instances of `:522-544`),
    * from Alonzo the size and the execution units (`txMeasureAlonzo`, `:590-612`), accumulated,
    * size first, as `Validation` accumulates them; each failure the era's (`MaxTxSizeUTxO era`,
    * `:424-475`; `ExUnitsTooBigUTxO era`, `:614-650`). The measure's bytes are the size plus
    * [[Capacity.PerTxOverhead]].
    */
  def phase1[E <: EraTag](
      read: EarlierRead[E],
      pp: PParams[E]
  ): Either[NonEmptyChain[ShelleyLedgerPredFailure[E]], TxMeasure] =
    read.era match
      case LedgerMempoolEra.SShelley =>
        bytesOnly[Shelley](read, pp)(m =>
          ShelleyLedgerPredFailure.UtxowFailure(
            ShelleyUtxowPredFailure.UtxoFailure(ShelleyUtxoPredFailure.MaxTxSizeUTxO[Shelley](m))
          )
        )
      case LedgerMempoolEra.SAllegra =>
        bytesOnly[Allegra](read, pp)(m =>
          ShelleyLedgerPredFailure.UtxowFailure(
            ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.MaxTxSizeUTxO[Allegra](m))
          )
        )
      case LedgerMempoolEra.SMary =>
        bytesOnly[Mary](read, pp)(m =>
          ShelleyLedgerPredFailure.UtxowFailure(
            ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.MaxTxSizeUTxO[Mary](m))
          )
        )
      case LedgerMempoolEra.SAlonzo =>
        alonzoMeasure[Alonzo](read, pp)(
          m => alonzoInUtxow(AlonzoUtxoPredFailure.MaxTxSizeUTxO(m)),
          m => alonzoInUtxow(AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(m))
        )
      case LedgerMempoolEra.SBabbage =>
        alonzoMeasure[Babbage](read, pp)(babbageTooBig, babbageTooMuch)

  private type SizeMismatch = Mismatch[Relation.RelLTEQ, BigInt]
  private type UnitsMismatch = Mismatch[Relation.RelLTEQ, ExUnits]

  /** `MaxTxSizeUTxO AlonzoEra` and `ExUnitsTooBigUTxO AlonzoEra` (`Shelley/Ledger/Mempool.hs:
    * 458-468, 614-624`, ouroboros-consensus 82ecba32): Alonzo's UTXO failure under Shelley's UTXOW
    * in Alonzo's.
    */
  private def alonzoInUtxow(u: AlonzoUtxoPredFailure[Alonzo]): ShelleyLedgerPredFailure[Alonzo] =
    ShelleyLedgerPredFailure.UtxowFailure(
      AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
        ShelleyUtxowPredFailure.UtxoFailure[Alonzo](u)
      )
    )

  /** `MaxTxSizeUTxO BabbageEra` (`Shelley/Ledger/Mempool.hs:470-480`, ouroboros-consensus
    * 82ecba32): Alonzo's failure in Babbage's UTXO under Babbage's UTXOW's own UTXO failure.
    */
  private def babbageTooBig(m: SizeMismatch): ShelleyLedgerPredFailure[Babbage] =
    ShelleyLedgerPredFailure.UtxowFailure(
      BabbageUtxowPredFailure.UtxoFailure(
        BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
          AlonzoUtxoPredFailure.MaxTxSizeUTxO(m)
        )
      )
    )

  /** `ExUnitsTooBigUTxO BabbageEra` (`Shelley/Ledger/Mempool.hs:626-639`, ouroboros-consensus
    * 82ecba32): Alonzo's failure in Babbage's UTXO under Shelley's UTXOW, in Alonzo's, in
    * Babbage's.
    */
  private def babbageTooMuch(m: UnitsMismatch): ShelleyLedgerPredFailure[Babbage] =
    ShelleyLedgerPredFailure.UtxowFailure(
      BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure[Babbage](
            BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
              AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(m)
            )
          )
        )
      )
    )

  /** `txInBlockSize` (`Shelley/Ledger/Mempool.hs:402-415`, ouroboros-consensus 82ecba32): the size
    * (`sizeTxF`) at most `maxTxSize`.
    */
  private def bytesOnly[E <: EraTag](read: EarlierRead[E], pp: PParams[E])(
      tooBig: SizeMismatch => ShelleyLedgerPredFailure[E]
  )(using EraPParams[E]): Either[NonEmptyChain[ShelleyLedgerPredFailure[E]], TxMeasure] =
    val size = read.size
    val limit = EraPParams.ppMaxTxSizeL[E].get(pp).value
    Either.cond(
      BigInt(size) <= limit,
      TxMeasure(size + Capacity.PerTxOverhead, BigInt(0), BigInt(0), 0L),
      NonEmptyChain.one(tooBig(Mismatch(BigInt(size), limit)))
    )

  /** What a held transaction counts for ([[Capacity.measure]]): its size (`sizeTxF`) plus
    * [[Capacity.PerTxOverhead]], and from Alonzo its execution units (`totExUnits`), as its first
    * measure counted it ([[phase1]]).
    */
  def measure[E <: EraTag](read: EarlierRead[E]): TxMeasure =
    val bytes = read.size + Capacity.PerTxOverhead
    def units[A <: EraTag](r: EarlierRead[A])(using
        t: xyz.kd5ujc.scarab.ledger.era.AlonzoEraTx[A]
    ): TxMeasure =
      val u = t.getTotalExUnits[TxLevel.Top](r.tx)(using t.bodyOf.top)
      TxMeasure(bytes, u.mem, u.steps, 0L)
    read.era match
      case LedgerMempoolEra.SShelley | LedgerMempoolEra.SAllegra | LedgerMempoolEra.SMary =>
        TxMeasure(bytes, BigInt(0), BigInt(0), 0L)
      case LedgerMempoolEra.SAlonzo  => units[Alonzo](read)
      case LedgerMempoolEra.SBabbage => units[Babbage](read)

  /** `txMeasureAlonzo` (`Shelley/Ledger/Mempool.hs:590-612`, ouroboros-consensus 82ecba32) of
    * Alonzo and Babbage: the size against `maxTxSize` and the execution units (`totExUnits`)
    * pointwise against `maxTxExUnits`, the two failures accumulated, size first.
    */
  private def alonzoMeasure[E <: EraTag](read: EarlierRead[E], pp: PParams[E])(
      tooBig: SizeMismatch => ShelleyLedgerPredFailure[E],
      tooMuch: UnitsMismatch => ShelleyLedgerPredFailure[E]
  )(using
      t: xyz.kd5ujc.scarab.ledger.era.AlonzoEraTx[E],
      p: AlonzoEraPParams[E],
      e: EraPParams[E]
  ): Either[NonEmptyChain[ShelleyLedgerPredFailure[E]], TxMeasure] =
    val size = BigInt(read.size)
    val maxTxSize = EraPParams.ppMaxTxSizeL[E].get(pp).value
    val units = t.getTotalExUnits[TxLevel.Top](read.tx)(using t.bodyOf.top)
    val maxTxExUnits = AlonzoEraPParams.ppMaxTxExUnitsL[E].get(pp).units
    val first = Option.unless(size <= maxTxSize)(tooBig(Mismatch(size, maxTxSize)))
    val second = Option.unless(units.fits(maxTxExUnits))(tooMuch(Mismatch(units, maxTxExUnits)))
    NonEmptyChain
      .fromSeq(first.toList ++ second.toList)
      .toLeft(TxMeasure(read.size + Capacity.PerTxOverhead, units.mem, units.steps, 0L))

  /** `translateEra` of a transaction of `from` into the era after it (`translateEraThroughCBOR`,
    * the instances of `Allegra/Translation.hs:74-76`, `Mary/Translation.hs:63-65`,
    * `Alonzo/Translation.hs:73-88`, `Babbage/Translation.hs:61-78`, cardano-ledger f649f975), a
    * pool's parameters in `layout`: the next era's read, or none where it refuses. From Mary to
    * Alonzo the transaction is marked as passing its scripts (`Phase2Valid`); from Alonzo the flag
    * is kept. Babbage's next is Conway's ([[ConwayTx.translate]]).
    */
  def next[E <: EraTag](read: EarlierRead[E], layout: StateLayout): Option[Translated] =
    read.era match
      case LedgerMempoolEra.SShelley =>
        AllegraTx
          .translate(read.tx, layout)
          .toOption
          .map(tx =>
            Translated.Earlier(EarlierRead.translated(LedgerMempoolEra.SAllegra, read.parts, tx))
          )
      case LedgerMempoolEra.SAllegra =>
        MaryTx
          .translate(read.tx, layout)
          .toOption
          .map(tx =>
            Translated.Earlier(EarlierRead.translated(LedgerMempoolEra.SMary, read.parts, tx))
          )
      case LedgerMempoolEra.SMary =>
        AlonzoTx
          .translate(read.tx, layout)
          .toOption
          .map(tx =>
            Translated.Earlier(
              EarlierRead.translated(
                LedgerMempoolEra.SAlonzo,
                read.parts.copy(isValid = tx.isValid == IsPhase2Valid.Phase2Valid),
                tx
              )
            )
          )
      case LedgerMempoolEra.SAlonzo =>
        BabbageTx
          .translate(read.tx, layout)
          .toOption
          .map(tx =>
            Translated.Earlier(EarlierRead.translated(LedgerMempoolEra.SBabbage, read.parts, tx))
          )
      case LedgerMempoolEra.SBabbage =>
        ConwayTx
          .translate(read.tx, layout)
          .toOption
          .map(tx => Translated.InConway(ConwayRead.translated(read.parts, tx)))

  /** A transaction translated into the next era: one before Conway, or Conway's. */
  enum Translated:
    case Earlier(read: EarlierRead[?])
    case InConway(read: ConwayRead)
