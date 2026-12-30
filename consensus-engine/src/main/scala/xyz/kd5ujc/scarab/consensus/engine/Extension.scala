// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.{
  BlockRef,
  EraConsensusConfig,
  HeaderEnvelope,
  SelectView,
  ShelleyHeaderRules
}
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, Header}
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.ledger.state.{EraTag, Word64}
import xyz.kd5ujc.scarab.protocol.Era

/** The check of one header on a chain. Its order is the reference's: the anchor's place, the range
  * of its forecast, the envelope, the protocol.
  */
private[engine] object Extension:
  def judge(
      context: ConsensusContext,
      chain: Chain,
      anchor: LedgerAnchor,
      header: EncodedHeader
  ): Either[NoVerdict, HeaderVerdict] =
    caught {
      for
        _ <- followed(header.era)
        verdict <- Header
          .fromRaw(header.era, header.bytes, context.globals.referenceBuild)
          .fold(
            Outcomes.unread,
            decoded =>
              anchor match
                case shelley: LedgerAnchor.Shelley[e] => onChain(context, chain, shelley, decoded)
          )
      yield verdict
    }

  /** `body`, with what it throws as [[NoVerdict.Thrown]]: also an exhausted stack and a library
    * that does not load, which `NonFatal` does not take.
    */
  private def caught[A](body: => Either[NoVerdict, A]): Either[NoVerdict, A] =
    Either
      .catchOnly[StackOverflowError](
        Either
          .catchOnly[LinkageError](
            Either.catchNonFatal(body).leftMap(NoVerdict.Thrown(_)).flatten
          )
          .leftMap(NoVerdict.Thrown(_))
          .flatten
      )
      .leftMap(NoVerdict.Thrown(_))
      .flatten

  private def followed(era: Era): Either[NoVerdict, Unit] = era match
    case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage | Era.Conway => Right(())
    case Era.Byron | Era.Dijkstra => Left(NoVerdict.EraNotYet(era))

  private def onChain[E <: EraTag](
      context: ConsensusContext,
      chain: Chain,
      anchor: LedgerAnchor.Shelley[E],
      h: Header.Shelley
  ): Either[NoVerdict, HeaderVerdict] =
    val parent = chain.tip
    val rules = parent.standing.rules
    val envelope =
      HeaderEnvelope.check(context.checkpoints, None)(parent.block, h, previousBoundary = false)
    for
      _ <- placed(chain, anchor, rules.geometry).leftMap(NoVerdict.Anchor(_))
      verdict <- anchor.tip.filter(h.slot < _.slot) match
        case Some(tip) =>
          // the reference has no forecast for a slot before the anchor's, which its client never
          // asks for; the envelope refuses the header, as its parent is at or after the anchor
          envelope.fold(
            Outcomes.refusal(_).map(HeaderVerdict.Refused(_)),
            _ => Left(NoVerdict.Defect(RuleDefect.SlotBeforeAnchor(h.slot, tip.slot)))
          )
        case None =>
          for
            _ <- forecast(rules.geometry, anchor.tip, h)
            checked <- Outcomes.of(
              ShelleyHeaderRules
                .prepare(
                  anchor.ledger,
                  anchor.afterVoting.toLong,
                  anchor.tip,
                  parent.standing.protocol,
                  h,
                  None,
                  envelope,
                  rules.config,
                  rules.globals
                )
                .result
            )
          yield checked.fold(
            HeaderVerdict.Refused(_),
            protocol =>
              HeaderVerdict.Valid(
                Candidate(
                  context,
                  chain.add(
                    Kept(
                      BlockRef(h.slot, h.hash, h.blockNo),
                      SelectView.of(h),
                      Standing(h.era, protocol, rules)
                    )
                  )
                )
              )
          )
    yield verdict

  /** The anchor's block is one the chain keeps, and its ledger fits it. */
  private def placed[E <: EraTag](
      chain: Chain,
      anchor: LedgerAnchor.Shelley[E],
      geometry: EpochGeometry
  ): Either[AnchorError, Unit] =
    for
      place <- chain
        .at(Points.of(anchor.tip))
        .filter(_.block == anchor.tip)
        .toRight(AnchorError.NotKept(anchor.tip))
      era = EraNes.eraOf(anchor.ledger.era)
      _ <- Either.cond(
        era == place.standing.era,
        (),
        AnchorError.OtherEra(era, place.standing.era)
      )
      ledgerEpoch = anchor.ledger.epoch.toBigInt
      blockEpoch = anchor.tip.fold(BigInt(0))(tip => geometry.epochOf(tip.slot))
      _ <- Either.cond(
        ledgerEpoch <= blockEpoch,
        (),
        AnchorError.LaterEpoch(ledgerEpoch, blockEpoch)
      )
    yield ()

  /** The header's slot is in the range of the anchor's forecast (`maxFor`,
    * `Shelley/Ledger/SupportsProtocol.hs:77,127` of ouroboros-consensus-cardano,
    * ouroboros-consensus 82ecba32), and no quantity its check computes wraps in the reference.
    */
  private def forecast(
      geometry: EpochGeometry,
      tip: Option[BlockRef],
      h: Header.Shelley
  ): Either[NoVerdict, Unit] =
    val horizon = tip.fold(BigInt(0))(_.slot + 1) + geometry.stabilityWindow.toBigInt
    for
      _ <- within64(WideQuantity.Horizon, horizon)
      _ <- Either.cond(h.slot < horizon, (), NoVerdict.BeyondForecast(h.slot, horizon))
      _ <- within64(WideQuantity.NonceWindow, h.slot + nonceWindow(geometry, h.era))
      _ <- within64(WideQuantity.NextEpoch, geometry.firstSlot(geometry.epochOf(h.slot) + 1))
    yield ()

  private def within64(quantity: WideQuantity, value: BigInt): Either[NoVerdict, Unit] =
    Either.cond(value <= Word64.max.toBigInt, (), NoVerdict.OutOfRange(quantity, value))

  /** The window of the era's protocol; Conway's for the eras [[followed]] leaves out. */
  private def nonceWindow(geometry: EpochGeometry, era: Era): BigInt = era match
    case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo =>
      EraConsensusConfig.shelley.candidateNonceWindow(geometry).toBigInt
    case Era.Babbage => EraConsensusConfig.babbage.candidateNonceWindow(geometry).toBigInt
    case Era.Byron | Era.Conway | Era.Dijkstra =>
      EraConsensusConfig.conway.candidateNonceWindow(geometry).toBigInt
