// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import cats.{Defer, MonadThrow}
import cats.effect.Clock
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import java.time.{Duration, Instant}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRules
import xyz.kd5ujc.scarab.ledger.{ChainError, Header, StorageError, ValidationError}

/** The block rules, measured: how long a block took to validate and apply, how large it, its header
  * and its body are, how long after the start of its slot it came and was applied, and which rule
  * family refused it. The sizes and delays are read from what the rules were given and from the
  * clock, after the rules returned; nothing of them reaches the rules. A block the rules have no
  * verdict on ([[ValidationError.refuses]]) is not counted as refused. The wrapped rules are called
  * exactly as before and their result, or the error they raise, passes through unchanged.
  */
object MeteredRules:
  /** A block applied later than this after its slot belongs to a catch-up, whose delays say nothing
    * of the network.
    */
  val CatchUp: Duration = Duration.ofMinutes(10)

  /** @param slotStart
    *   When a slot starts by the geometry a state knows; without it no delay is observed.
    * @param reached
    *   told the hash of a block as it reaches the rules, before they run; it has no say in them
    *   ([[EventMetrics.blockBegan]])
    */
  def apply[F[_]: MonadThrow: Clock: Defer, S](
      rules: BlockRules[F, S],
      slotStart: Option[(S, BigInt) => Instant] = None,
      reached: Option[Bytes => F[Unit]] = None
  )(using
      metrics: Metrics[F]
  ): BlockRules[F, S] = new BlockRules[F, S]:
    private def sizes(header: Header, block: Bytes): F[Unit] =
      metrics.observe(Catalogue.blockBytes, block.size.toDouble) *> (header match
        case h: Header.Shelley =>
          metrics.observe(
            Catalogue.headerBytes,
            (HeaderFieldsLabel.of(h), CertificateLabel.of(h)),
            h.raw.size.toDouble
          ) *> metrics.observe(Catalogue.blockBodyBytes, h.bodySize.toDouble)
        case _ => ().pure[F])

    private def delays(began: Instant, slotBegan: Instant): F[Unit] =
      Clock[F].realTimeInstant.flatMap { applied =>
        val adoption = Duration.between(slotBegan, applied)
        (metrics.observe(
          Catalogue.blockArrivalDelay,
          Duration.between(slotBegan, began).toNanos / 1e9
        ) *> metrics.observe(Catalogue.blockAdoptionDelay, adoption.toNanos / 1e9))
          .whenA(!adoption.isNegative && adoption.compareTo(CatchUp) <= 0)
      }

    def apply(state: S, header: Header, block: Bytes)(using
        validation: Raise[F, ValidationError],
        storage: Raise[F, StorageError],
        chain: Raise[F, ChainError]
    ): F[S] =
      for
        arrived <- Clock[F].realTimeInstant
        _ <- reached.traverse_(_(header.hash))
        began <- Clock[F].monotonic
        result <- Defer[F].defer {
          Handle
            .allow[ValidationError](
              Defer[F].defer(rules(state, header, block)).map(_.asRight[ValidationError])
            )
            .rescue(error => error.asLeft[S].pure[F])
        }
        took <- Clock[F].monotonic.map(_ - began)
        next <- result match
          case Right(applied) =>
            metrics.observe(Catalogue.blockApplySeconds, took.toNanos / 1e9) *>
              sizes(header, block) *>
              slotStart.traverse_(at => delays(arrived, at(applied, header.slot))).as(applied)
          case Left(error) =>
            metrics
              .inc(Catalogue.validationErrors, error.failure.rule)
              .whenA(error.refuses) *>
              validation.raise[ValidationError, S](error)
      yield next
