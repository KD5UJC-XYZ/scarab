// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import java.time.Instant
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.ebPointOrdering
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.{BlockRef, VolatileChain}
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, Header}
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.node.read.ChainRead
import xyz.kd5ujc.scarab.network.egress.W49PoolAllowances.Reading
import xyz.kd5ujc.scarab.protocol.{EbPoint, Era, ReferenceBuild}

/** The W49 egress credits of this process (ouroboros-consensus d6856cd1,
  * `Leios/FreshBytes.hs:49-147` and `NodeKernel.hs:715-773,1278-1293`).
  */
private[node] final class W49FreshBytes[F[_]] private (
    start: Instant,
    state: Ref[F, W49FreshBytes.State],
    maximum: F[BigInt]
)(using F: Sync[F]):
  import W49FreshBytes.*

  private def wallTime: F[Instant] = F.realTime.map(d => Instant.EPOCH.plusNanos(d.toNanos))

  def read: F[Reading] = (state.get.map(_.total), maximum).mapN(Reading.apply)

  /** The newly committed suffix, oldest first, limited to the selected fragment. Header estimates
    * are forced only while the block is fresh and newer than the high-water slot.
    */
  def adopted(headers: Vector[Header], geometry: EpochGeometry): F[Unit] =
    wallTime.flatMap(now =>
      state.update { s =>
        val bytes = headers.reverseIterator
          .takeWhile(h => s.last.forall(_ < h.slot) && fresh(now, geometry.slotStart(h.slot)))
          .map(h =>
            BigInt(FetchCoordinator.estimatedBytes(h)) +
              LeiosChainSync.leiosHeader(h).flatMap(_.leios.announcement).fold(0L)(_.size)
          )
          .sum
        val last = headers.lastOption.map(_.slot).filter(n => s.last.forall(_ < n)).orElse(s.last)
        s.copy(total = s.total + bytes, last = last)
      }
    )

  /** An announcement's slot onset. A certificate alone supplies none. */
  def announced(point: EbPoint, onset: FiniteDuration): F[Unit] =
    state.update(s =>
      if point.slot.toBigInt < s.immutable || s.held(point) || s.onsets.contains(point) then s
      else s.copy(onsets = s.onsets.updated(point, onset))
    )

  def seeded(points: Vector[EbPoint]): F[Unit] = state.update(s => s.copy(held = s.held ++ points))

  def pruned(slot: BigInt): F[Unit] = state.update(s =>
    if slot <= s.immutable then s
    else
      s.copy(
        immutable = slot,
        held = s.held.dropWhile(_.slot.toBigInt < slot),
        onsets = s.onsets.dropWhile((p, _) => p.slot.toBigInt < slot)
      )
  )

  /** The first acquired body owns the credit for its declared transaction bytes; completing the
    * closure later adds nothing. The same hash can be acquired at a different point.
    */
  def acquired(point: EbPoint, source: Source, closure: => Long): F[Unit] =
    wallTime.flatMap(now =>
      state.update { s =>
        if point.slot.toBigInt < s.immutable || s.held(point) then s
        else
          val counts = source match
            case Source.Forged => true
            case Source.Fetched =>
              s.onsets.get(point).exists(t => fresh(now, start.plusNanos(t.toNanos)))
          s.copy(
            total = if counts then s.total + closure else s.total,
            held = s.held + point,
            onsets = s.onsets - point
          )
      }
    )

private[node] object W49FreshBytes:
  enum Source:
    case Fetched, Forged

  private final case class State(
      last: Option[BigInt],
      total: BigInt,
      immutable: BigInt,
      held: SortedSet[EbPoint],
      onsets: SortedMap[EbPoint, FiniteDuration]
  )

  private def fresh(now: Instant, onset: Instant): Boolean = !now.isAfter(onset.plusSeconds(20))

  /** Nodes whose ledger view cannot supply the block maximum use the pinned Byron default. */
  private val defaultMaximum = BigInt(90112)

  /** The selected ledger's forecast one slot after its tip (slot 0 at origin), the same single-era
    * crossing and exclusive horizon as the header checks.
    */
  def forecast[S: ChainRead](setup: NodeSetup, state: S, tip: Option[BlockRef]): BigInt =
    val slot = tip.fold(BigInt(0))(_.slot + 1)
    val geometry = state.geometry(setup.geometry)
    val first = state.consensus.byron.firstShelleyEpoch
    val globals =
      Globals(first.fold(setup.globals)(e => setup.globals.copy(firstEpoch = e)), geometry)
    val config = setup.praos.copy(geometry = geometry)
    Praos2Headers
      .of(setup.globals.referenceBuild)
      .flatMap { rules =>
        state.ledger(tip).toOption.flatMap {
          case None =>
            for
              byron <- setup.byronRules
              ledger <- state.consensus.byron.ledger
              (era, bound, _, _) = rules.byronRange(config, byron, ledger, slot)
              if era == Era.Shelley && slot < bound
              shelley <- setup.handOver
            yield shelley.protocolParams.maxBlockBodySize
          case Some(xyz.kd5ujc.scarab.node.read.InEra.Of(_, ledger)) =>
            rules.forecast(config, globals, ledger, state.afterVoting, tip, slot).toOption.flatMap {
              case Praos2Headers.Forecast.Leios(view) =>
                Some(
                  BigInt(
                    view.maxBodySize.toLong
                  ) + view.maxEbReferencesSize.toLong + view.maxEbTxsSize.toLong
                )
              case Praos2Headers.Forecast.WithoutLeios(_, end) =>
                rules.inRange(globals, tip, slot, end, None).toOption.filter(identity).map { _ =>
                  val params =
                    if geometry.epochOf(slot) == ledger.epoch.toBigInt + 1 then
                      ledger.paramsNextEpoch(globals.ledger)
                    else ledger.params
                  params.maxBlockBodySize
                }
            }
        }
      }
      .getOrElse(defaultMaximum)

  /** Cache the forecast by the selected point. Many grants between blocks read the same view; a
    * rollback to a different hash at the same slot invalidates it.
    */
  def forChain[F[_]: Sync, S: ChainRead](
      mode: ReferenceBuild.Egress,
      setup: NodeSetup,
      selected: F[VolatileChain[S]]
  ): F[Option[W49FreshBytes[F]]] = mode match
    case ReferenceBuild.Egress.Ordinary => Sync[F].pure(None)
    case ReferenceBuild.Egress.W49 =>
      for
        initial <- selected
        cache <- Ref.of[F, (xyz.kd5ujc.scarab.protocol.ChainSync.Point, BigInt)](
          (initial.tip, forecast(setup, initial.state, initial.tipRef))
        )
        current = selected.flatMap(c =>
          cache.modify { last =>
            val next =
              if last._1 == c.tip then last else (c.tip, forecast(setup, c.state, c.tipRef))
            (next, next._2)
          }
        )
        counter <- create(mode, initial.tipRef.map(_.slot), setup.geometry.systemStart, current)
      yield counter

  def create[F[_]: Sync](
      mode: ReferenceBuild.Egress,
      tip: Option[BigInt],
      start: Instant,
      maximum: F[BigInt]
  ): F[Option[W49FreshBytes[F]]] = mode match
    case ReferenceBuild.Egress.Ordinary => Sync[F].pure(None)
    case ReferenceBuild.Egress.W49 =>
      Ref
        .of[F, State](State(tip, 0, 0, SortedSet.empty, SortedMap.empty))
        .map(r => Some(new W49FreshBytes(start, r, maximum)))
