// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.data.NonEmptyVector
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.ledger.EnvelopeError
import xyz.kd5ujc.scarab.ledger.rules.Hfc
import xyz.kd5ujc.scarab.protocol.Era

/** What makes the hard-fork combinator enter an era: a definite parameter update to exactly the
  * era's first protocol major version, with at least `k` blocks of the epoch after its voting
  * deadline (`TriggerHardForkAtVersion`, mainnet style), or a configured epoch
  * (`TriggerHardForkAtEpoch`, the `Test<Era>HardForkAtEpoch` keys of test clusters).
  */
enum ForkTrigger:
  case AtVersion(major: Int)
  case AtEpoch(epoch: BigInt)

/** The era history of the Shelley-based eras and the envelope checks that depend on it.
  *
  * Upstream (ouroboros-consensus 4.2.0.x, the version cardano-node 11.1.3 uses):
  *   - `Ouroboros.Consensus.Cardano.Node` `toTriggerHardFork` (lines 355-365): an era is entered at
  *     its `eraProtVerLow` unless a `Test<Era>HardForkAtEpoch` key gives an epoch (`cardano-node`
  *     `Cardano.Node.Protocol.Cardano` lines 204-260);
  *   - `Shelley.ShelleyHFC` `singleEraTransition` (82ecba32 lines 194-249): with a version trigger
  *     the era is left at the next epoch when the definite parameter update of the state has
  *     exactly the next era's major version and at least `k` blocks followed the voting deadline
  *     ([[transition]]). The era a state is in is therefore a matter of its history, and every path
  *     that decides it ([[xyz.kd5ujc.scarab.ledger.rules.Hfc.tick]], the Genesis window's era
  *     summary) asks [[transition]];
  *   - `Shelley.Protocol.EnvelopeChecks.envelopeCheck` (lines 77-91): header and body size against
  *     the ticked pparams, and `ObsoleteNode` against the maximum major version, which is the
  *     header's for TPraos (`Protocol/TPraos.hs` lines 70-80) and the ledger view's for Praos
  *     (`Protocol/Praos.hs` lines 85-110). Conway's limit on the header's own major version is no
  *     part of it: BBODY checks that with the block
  *     ([[xyz.kd5ujc.scarab.ledger.era.rules.HeaderProtVerGate]]).
  *
  * Byron to Shelley is decided by the Byron rules (`ByronRules.Config`), not here.
  */
final case class HardForkConfig(triggers: Map[Era, ForkTrigger], maxMajorProtVer: Int):

  /** The era a chain started from genesis is in at its first slot (`epoch`, Shelley's first):
    * `injectInitialExtLedgerState` extends the initial state to slot 0, entering every era whose
    * transition its genesis state already decides (ouroboros-consensus 82ecba32
    * `HardFork/Combinator/Embed/Nary.hs:259-306`). A genesis state has no definite update and no
    * block after the voting deadline, so only a configured epoch (`Test<Era>HardForkAtEpoch`)
    * enters an era there; the protocol version of the Shelley genesis enters none.
    */
  def initialEra(k: BigInt)(epoch: BigInt): Era =
    eraOf(k)(Hfc.Pending(HardForkConfig.Sequence.head, epoch, None, 0L), epoch)

  /** The epoch at which the chain leaves the era of `pending` (`singleEraTransition`,
    * `ShelleyHFC.hs:220-227`, ouroboros-consensus 82ecba32): the configured epoch of the next era,
    * or with a version trigger the next epoch when the definite update is to exactly that version
    * and `afterVoting >= k`.
    */
  def transition(k: BigInt): Hfc.Transition = pending =>
    HardForkConfig
      .next(pending.era)
      .flatMap(trigger)
      .flatMap {
        case ForkTrigger.AtEpoch(epoch) => Some(epoch)
        case ForkTrigger.AtVersion(major) =>
          Option.when(
            pending.update.contains(BigInt(major)) && pending.afterVoting >= k
          )(pending.epoch + 1)
      }

  /** The trigger of `era` when this node may enter it. Dijkstra is entered only once the maximum
    * major protocol version reaches its first (12, [[HardForkConfig.eraProtVerLow]]): the reference
    * has 12 only with `ExperimentalHardForksEnabled` (cardano-node b004fe0c
    * `Cardano/Node/Protocol/Cardano.hs:192-194`), and this build does not apply Dijkstra's rules to
    * the node's chain yet. Below that its trigger is carried (`triggerHardForkDijkstra`,
    * ouroboros-consensus 2416493b `Cardano/Node.hs:724-728`) but never fires, so the chain stays in
    * Conway, where the reference with an epoch trigger would translate the state into Dijkstra.
    * That refusal is the owner's decision of 2026-11-04 on #54 (Dijkstra lands in parts behind a
    * refusal to enter it) and is removed when the node implements the era.
    */
  def trigger(era: Era): Option[ForkTrigger] =
    triggers
      .get(era)
      .filter(_ =>
        era != Era.Dijkstra || maxMajorProtVer >= HardForkConfig.eraProtVerLow(Era.Dijkstra)
      )

  /** The era a block at `epoch` is in, from the state `pending` of the chain before it: the eras
    * the combinator's tick enters on the way (`extendToSlot`), each asked of [[transition]] with
    * the same state, as the translations carry the update and the counter over.
    */
  def eraOf(k: BigInt)(pending: Hfc.Pending, epoch: BigInt): Era =
    @tailrec def go(era: Era): Era =
      val entered = transition(k)(pending.copy(era = era)).exists(_ <= epoch)
      HardForkConfig.next(era).filter(_ => entered) match
        case Some(next) => go(next)
        case None       => era
    go(pending.era)

  /** The era a ledger view forecast from the state `pending` to a slot of `epoch` is in: the
    * state's own, or once its known end is reached the next alone, never a later one
    * (`oneForecast`, `HardFork/Combinator/Ledger.hs:499-515`, ouroboros-consensus 82ecba32), where
    * the ledger's tick enters every era that is due ([[eraOf]]). A header of any other era is of the
    * wrong one (`HardForkEnvelopeErrWrongEra`, `:339-350`).
    */
  def forecastEra(k: BigInt)(pending: Hfc.Pending, epoch: BigInt): Era =
    transition(k)(pending)
      .filter(_ <= epoch)
      .flatMap(_ => HardForkConfig.next(pending.era))
      .getOrElse(pending.era)

  /** Envelope checks on a Shelley-based header, against the ledger state ticked to its slot.
    *
    * @param expected
    *   the era the hard-fork combinator has the chain in at the header's slot: the ticked state's
    *   for a block ([[eraOf]]), the forecast view's for a header ([[forecastEra]]); a header of
    *   another era is `WrongEra`
    */
  def check(
      era: Era,
      expected: Era,
      epoch: BigInt,
      headerMajor: BigInt,
      ledgerMajor: BigInt,
      headerSize: BigInt,
      maxHeaderSize: BigInt,
      bodySize: BigInt,
      maxBodySize: BigInt
  ): Either[EnvelopeError, Unit] =
    val maxMajor = BigInt(maxMajorProtVer)
    val checked = era match
      case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo   => headerMajor
      case Era.Byron | Era.Babbage | Era.Conway | Era.Dijkstra => ledgerMajor
    for
      _ <- Either.cond(
        era == expected,
        (),
        EnvelopeError.WrongEra(era, expected, epoch, ledgerMajor)
      )
      _ <- Either.cond(checked <= maxMajor, (), EnvelopeError.ObsoleteNode(checked, maxMajor))
      _ <- Either.cond(
        headerSize <= maxHeaderSize,
        (),
        EnvelopeError.HeaderSizeTooLarge(headerSize, maxHeaderSize)
      )
      _ <- Either.cond(
        bodySize <= maxBodySize,
        (),
        EnvelopeError.BlockSizeTooLarge(bodySize, maxBodySize)
      )
    yield ()

object HardForkConfig:
  /** The highest major protocol version cardano-node 11.1.3 supports without experimental eras
    * (`Cardano.Node.Protocol.Cardano` line 192: `ProtVer 11 2`).
    */
  val MaxMajorProtVer: Int = 11

  /** The Shelley-based eras in the order they are entered. */
  val Sequence: NonEmptyVector[Era] =
    NonEmptyVector.of(
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway,
      Era.Dijkstra
    )

  /** The Shelley-based era entered after `era`, if any. */
  def next(era: Era): Option[Era] =
    Sequence.toVector.lift(Sequence.toVector.indexOf(era) + 1)

  /** The first protocol major version of each era (`eraProtVerLow`). */
  def eraProtVerLow(era: Era): Int = era match
    case Era.Byron   => 0
    case Era.Shelley => 2
    case Era.Allegra => 3
    case Era.Mary    => 4
    case Era.Alonzo  => 5
    case Era.Babbage => 7
    case Era.Conway  => 9
    // `type ProtVerLow DijkstraEra = 12`, cardano-ledger 9df9f98c
    // `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:140`
    case Era.Dijkstra => 12

  /** An era with a `Test<Era>HardForkAtEpoch` key is entered at that epoch, any other at its first
    * protocol version.
    */
  def fromEpochs(epochs: Map[Era, BigInt], maxMajorProtVer: Int = MaxMajorProtVer): HardForkConfig =
    HardForkConfig(
      Sequence.tail.map { era =>
        era -> epochs
          .get(era)
          .fold[ForkTrigger](ForkTrigger.AtVersion(eraProtVerLow(era)))(
            ForkTrigger.AtEpoch(_)
          )
      }.toMap,
      maxMajorProtVer
    )

  /** Every era entered by protocol version, as on mainnet. */
  val default: HardForkConfig = fromEpochs(Map.empty)
