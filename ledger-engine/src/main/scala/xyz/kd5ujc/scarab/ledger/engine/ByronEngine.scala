// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{LedgerDecodeError, ProviderDefect}
import xyz.kd5ujc.scarab.ledger.byron.{
  ByronCert,
  ByronError,
  ByronLedger,
  ByronLedgerState,
  ByronPayload,
  ByronProposal,
  ByronTxAux,
  ByronUpdate,
  ByronVote,
  DelegationError,
  DelegationRules,
  TxFeePolicy,
  UpdateError,
  UpdateState
}

/** What the reference's ledger answers on a Byron payload, as this build computes it. */
enum ByronVerdict:
  /** The rule accepts the payload, whose hash is `id`, and `next` is the session after it, at the
    * same slot.
    */
  case Accepted(next: ByronSession, id: Bytes)

  /** The rule refuses the payload, by its first failure. */
  case Refused(id: Bytes, failure: ByronFailure)

  /** The reference's decoder refuses the bytes. */
  case Malformed(problem: LedgerDecodeError)

/** The rule that refused a payload, with its failure (`ApplyMempoolPayloadErr`,
  * `Byron/API/Mempool.hs`, cardano-ledger f649f975).
  */
enum ByronFailure:
  case Payment(cause: ByronError)
  case Certificate(cause: DelegationError)
  case Proposal(cause: UpdateError)
  case Vote(cause: UpdateError)

/** The Byron ledger's verdict on a payload at a session's slot, for programs that run no node. */
object ByronEngine:
  /** The verdict on what a client submits, `[kind, payload]`: a payment, a delegation certificate,
    * an update proposal or a vote (`applyMempoolPayload`, `Byron/API/Mempool.hs`, cardano-ledger
    * f649f975). It is judged on its canonical encoding, as a node does, so the id, the size and the
    * signed bytes are not always those of `payload` ([[ByronPayload.submitted]]). It is the
    * ledger's judgment alone: a node also measures a payload of any kind before.
    */
  def submit(session: ByronSession, payload: Bytes): Either[NoVerdict, ByronVerdict] =
    read(ByronPayload.submitted(payload)) { submitted =>
      val id = submitted.payload.id
      submitted.payload match
        case ByronPayload.Payment(tx)    => payment(session, tx)
        case ByronPayload.Certificate(c) => certificate(session, id, c)
        case ByronPayload.Proposal(p)    => proposal(session, id, p)
        case ByronPayload.Vote(v, _)     => vote(session, id, v)
    }

  /** The verdict on `tx`, `[transaction, witnesses]`, as a block at the session's slot holds it: on
    * its own bytes. The block's own limits are not judged, nor is any other part of its body: a
    * block's proposal and votes are judged together with its endorsement.
    */
  def inBlock(session: ByronSession, tx: Bytes): Either[NoVerdict, ByronVerdict] =
    read(ByronPayload.inBlock(tx))(payment(session, _))

  private[engine] def read[A](result: => Either[ByronPayload.Unread, A])(
      judged: A => Either[NoVerdict, ByronVerdict]
  ): Either[NoVerdict, ByronVerdict] =
    LedgerEngine
      .caught(_ => NoVerdict.Unreadable(ReaderLimit.Stack))(result)
      .flatMap {
        case Right(a) => LedgerEngine.caught(NoVerdict.Thrown(_))(judged(a)).flatten
        case Left(ByronPayload.Unread.Refused(cause)) =>
          Reading.limitOf(cause) match
            // the reader has no bound here but the greatest size of an input
            // (`Cbor.Limits.Unbounded`), so a count past it is one the bytes cannot hold
            case None | Some(ReaderLimit.Budget(_)) => Right(ByronVerdict.Malformed(cause))
            case Some(limit)                        => Left(NoVerdict.Unreadable(limit))
        case Left(ByronPayload.Unread.Admitted(cause)) =>
          Left(
            Reading
              .limitOf(cause)
              .fold(NoVerdict.Defect(RuleDefect.ByronReading(cause)))(NoVerdict.Unreadable(_))
          )
      }

  private def payment(
      session: ByronSession,
      tx: ByronTxAux
  ): Either[NoVerdict, ByronVerdict] =
    val state = session.state
    ByronLedger.applyTx(
      session.context.config,
      state.update.adoptedParams,
      state.utxo,
      tx
    ) match
      case Right(utxo)             => accepted(session, tx.tx.id, state.copy(utxo = utxo))
      case Left(d: ProviderDefect) => provider(d)
      case Left(e: ByronError)     => refusedPayment(tx.tx.id, e)

  /** `updateDelegation` of the one certificate: it is scheduled, and the delegation ticked again.
    */
  private def certificate(
      session: ByronSession,
      id: Bytes,
      cert: ByronCert
  ): Either[NoVerdict, ByronVerdict] =
    val config = session.context.config
    val state = session.state
    val slot = session.slot.toBigInt
    val env = DelegationRules.Env(
      config.magic,
      config.genesisKeys,
      slot / config.epochSlots,
      slot,
      config.k,
      config.signatures
    )
    DelegationRules.update(env, state.delegation, Vector(cert)) match
      case Right(delegation)       => accepted(session, id, state.copy(delegation = delegation))
      case Left(d: ProviderDefect) => provider(d)
      case Left(e: DelegationError) =>
        Right(ByronVerdict.Refused(id, ByronFailure.Certificate(e)))

  private def environment(session: ByronSession): ByronUpdate.Env =
    val config = session.context.config
    ByronUpdate.Env(
      config.magicId,
      config.magic,
      config.k,
      session.slot.toBigInt,
      config.genesisKeys.size,
      session.state.delegation.delegationMap,
      config.signatures
    )

  /** `registerProposal` alone, without the votes and the endorsement a block's payload goes on to.
    */
  private def proposal(session: ByronSession, id: Bytes, p: ByronProposal) =
    updated(
      session,
      id,
      ByronUpdate.registerProposal(environment(session), session.state.update, p)
    )(ByronFailure.Proposal(_))

  /** `registerVote` alone: `registerVotes`, which a block runs, also moves confirmed software to
    * the application versions.
    */
  private def vote(session: ByronSession, id: Bytes, v: ByronVote) =
    updated(
      session,
      id,
      ByronUpdate.registerVote(environment(session), session.state.update, v)
    )(ByronFailure.Vote(_))

  private def updated(
      session: ByronSession,
      id: Bytes,
      result: Either[UpdateError | ProviderDefect, UpdateState]
  )(failure: UpdateError => ByronFailure): Either[NoVerdict, ByronVerdict] =
    result match
      case Right(update)           => accepted(session, id, session.state.copy(update = update))
      case Left(d: ProviderDefect) => provider(d)
      // the endorsement's, which neither rule runs
      case Left(e @ UpdateError.MultipleProposalsForProtocolVersion(_)) =>
        defect(ByronError.Update(e))
      case Left(e: UpdateError) => Right(ByronVerdict.Refused(id, failure(e)))

  private def accepted(session: ByronSession, id: Bytes, next: ByronLedgerState) =
    Right(ByronVerdict.Accepted(session.after(next), id))

  private def provider(cause: ProviderDefect) =
    Left(NoVerdict.Defect(RuleDefect.ByronProvider(cause)))

  private def defect(cause: ByronError) = Left(NoVerdict.Defect(RuleDefect.InByron(cause)))

  /** A payment's failure, unless it is none of the reference's `updateUTxO`: its own addresses were
    * read with it, so one that does not decode there is a stored output's, and the others are of a
    * block. A fee's fixed part out of range is the state's fault: the reference reads no such
    * parameter (`Common/TxSizeLinear.hs:70-80`, cardano-ledger f649f975).
    */
  private def refusedPayment(id: Bytes, error: ByronError): Either[NoVerdict, ByronVerdict] =
    error match
      case ByronError.TxTooLarge(_, _) | ByronError.MissingInput(_) |
          ByronError.OverlappingOutputs | ByronError.WrongSignature(_) | ByronError.WrongKey(_) |
          ByronError.FeeTooSmall(_, _) | ByronError.FeeCalculation(
            TxFeePolicy.Error.Overflow(_) | TxFeePolicy.Error.SizeTooLarge(_)
          ) | ByronError.LovelaceOutOfRange(_) | ByronError.NetworkMagicMismatch(_, _) |
          ByronError.UnknownAttributes(_) =>
        Right(ByronVerdict.Refused(id, ByronFailure.Payment(error)))
      case ByronError.FeeCalculation(
            TxFeePolicy.Error.SummandOutOfRange(_) | TxFeePolicy.Error.SizeTooSmall(_)
          ) | ByronError.Decode(_) | ByronError.WitnessCount(_, _) |
          ByronError.ProtocolMagicMismatch(_, _) | ByronError.HeaderTooLarge(_, _) |
          ByronError.BlockTooLarge(_, _) | ByronError.ProofMismatch(_) | ByronError.Delegation(_) |
          ByronError.Update(_) | ByronError.MissingDelegatedSignature =>
        defect(error)
