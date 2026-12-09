// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import cats.data.NonEmptyVector
import cats.effect.{Ref, Temporal}
import cats.syntax.all.*
import scala.concurrent.duration.*

/** The W49 allowance shared across bearers of the same big-ledger pools (ouroboros-network
  * 7732e7ec, `Ouroboros/Network/Diffusion/PoolAllowances.hs:119-205,288-356`). The address index
  * uses the diffusion address key, which can cover several connections or several pools.
  */
final class W49PoolAllowances[F[_], K, R] private (
    budget: W49EgressBudget[F],
    reading: F[W49PoolAllowances.Reading],
    pools: Ref[F, W49PoolAllowances.Pools[K, R]]
)(using F: Temporal[F]):
  import W49PoolAllowances.*

  /** Keep each bucket with its relay list and occurrence among identical lists when stake order
    * changes. New pools begin with zero credit at the current fresh-byte reading.
    */
  def rebuild(relays: Vector[NonEmptyVector[R]], index: Map[K, Vector[Int]]): F[Int] =
    budget.updatePoolIndex(reading.flatMap { at =>
      pools.modify { old =>
        val keys = relays
          .mapAccumulate(Map.empty[NonEmptyVector[R], Int]) { (seen, rs) =>
            val position = seen.getOrElse(rs, 0)
            (seen.updated(rs, position + 1), (rs, position))
          }
          ._2
        val charges = keys.iterator.map(k => k -> old.charges.getOrElse(k, at.refilled)).toMap
        (Pools(keys, charges, index), keys.count(old.charges.contains))
      }
    })

  def reindex(index: Map[K, Vector[Int]]): F[Unit] =
    budget.updatePoolIndex(pools.update(_.copy(index = index)))

  def patchIndex(changes: List[(K, Vector[Int])]): F[Unit] =
    budget.updatePoolIndex(
      pools.update(p =>
        p.copy(index = changes.foldRight(p.index) { case ((addr, positions), acc) =>
          if positions.isEmpty then acc.removed(addr) else acc.updated(addr, positions)
        })
      )
    )

  /** A new connection opens with a full free quota. Its own bucket unlocks empty at its first
    * qualifying rank query; a reconnect starts this wait again.
    */
  def register(
      key: K,
      standingAt: FiniteDuration => F[Standing]
  ): cats.effect.Resource[F, EgressGrants[F]] =
    cats.effect.Resource
      .eval(F.monotonic.flatMap(now => rule(key, standingAt, now)))
      .flatMap(r => budget.registerRanked(r.select, _ => F.unit))

  private[egress] def rule(
      key: K,
      standingAt: FiniteDuration => F[Standing],
      started: FiniteDuration
  ): F[Rule[F]] =
    Ref.of[F, Own](Own(None, Quota.full(started))).map { own =>
      def select(now: FiniteDuration): F[W49EgressBudget.Ranked[F]] = standingAt(now).flatMap {
        case Standing.LocalRoot =>
          F.pure(W49EgressBudget.Ranked(Tier.LocalRoot.ordinal, batch => quota(now, batch).void))
        case stance =>
          reading.flatMap { at =>
            own
              .modify { before =>
                val opened =
                  before.charged.orElse(Option.when(now - started >= 887.seconds)(at.refilled))
                (before.copy(charged = opened), opened.exists(at.hasCredit))
              }
              .flatMap { personal =>
                pools.get.map { p =>
                  val held = p.buckets(key)
                  val tier = rankFor(
                    stance,
                    personal,
                    Option
                      .when(held.nonEmpty)(held.exists(k => p.charges.get(k).exists(at.hasCredit)))
                  )
                  W49EgressBudget.Ranked(
                    tier.ordinal,
                    batch =>
                      quota(now, batch).flatMap { bytes =>
                        if bytes <= 0 then F.unit
                        else
                          tier match
                            case Tier.Partner | Tier.Stranger =>
                              own.update(a => a.copy(charged = a.charged.map(at.charge(_, bytes))))
                            case Tier.Pool =>
                              pools.update(current =>
                                current.copy(charges =
                                  held.foldLeft(current.charges)((cs, k) =>
                                    cs.updatedWith(k)(_.map(at.charge(_, bytes)))
                                  )
                                )
                              )
                            case Tier.Rest | Tier.LocalRoot => F.unit
                      }
                  )
                }
              }
          }
      }

      def quota(now: FiniteDuration, batch: Map[Int, Int]): F[Long] =
        val (free, billed) = batch.iterator.foldLeft((0L, 0L)) { case ((f, b), (num, bytes)) =>
          if W49EgressPolicy.uncharged(num) then (f + bytes, b) else (f, b + bytes)
        }
        own
          .modify { before =>
            val (quota, excess) = before.quota.spend(now, free)
            (before.copy(quota = quota), billed + excess)
          }
      Rule(select)
    }

object W49PoolAllowances:
  private[egress] final case class Rule[F[_]](
      select: FiniteDuration => F[W49EgressBudget.Ranked[F]]
  )

  enum Standing:
    case LocalRoot, Partner, Other

  /** The ordinal is `tierNumber` at ouroboros-network 7732e7ec, `Network/Mux/Types.hs:357-367`. */
  enum Tier:
    case LocalRoot, Partner, Pool, Stranger, Rest

  def rankFor(standing: Standing, own: Boolean, pools: Option[Boolean]): Tier = standing match
    case Standing.LocalRoot      => Tier.LocalRoot
    case Standing.Partner if own => Tier.Partner
    case Standing.Partner | Standing.Other =>
      pools match
        case Some(true)  => Tier.Pool
        case Some(false) => Tier.Rest
        case None        => if own then Tier.Stranger else Tier.Rest

  /** Read at each grant. The accumulated fresh bytes are monotonic; the allowance maximum changes
    * with the ledger. The reference uses kappa = 3/2 and caps credit at two fresh objects.
    */
  final case class Reading(fresh: BigInt, maximum: BigInt):
    def refilled: BigInt = (3 * fresh) / 2
    private def capacity: BigInt = 2 * ((3 * maximum) / 2)
    def hasCredit(charged: BigInt): Boolean = capacity > 0 && refilled > charged
    def charge(charged: BigInt, bytes: Long): BigInt =
      if hasCredit(charged) then charged.max(refilled - capacity) + bytes else charged

  private final case class Pools[K, R](
      keys: Vector[(NonEmptyVector[R], Int)],
      charges: Map[(NonEmptyVector[R], Int), BigInt],
      index: Map[K, Vector[Int]]
  ):
    def buckets(key: K): Vector[(NonEmptyVector[R], Int)] =
      index.getOrElse(key, Vector.empty).flatMap(keys.lift)

  private final case class Own(charged: Option[BigInt], quota: Quota)

  private final case class Quota(level: BigInt, time: FiniteDuration):
    def spend(now: FiniteDuration, bytes: Long): (Quota, Long) =
      if bytes == 0 then (this, 0L)
      else
        val elapsed = (BigInt(now.toNanos) - time.toNanos).max(0)
        val available = (level + 5000 * elapsed).min(Quota.cap)
        val need = BigInt(bytes) * Quota.unit
        val paid = need.min(available)
        val excess = (need - paid + Quota.unit - 1) / Quota.unit
        (Quota(available - paid, if now > time then now else time), excess.toLong)

  private object Quota:
    val unit: BigInt = 1000000000
    val cap: BigInt = 200000 * unit
    def full(now: FiniteDuration): Quota = Quota(cap, now)

  def create[F[_]: Temporal, K, R](
      budget: W49EgressBudget[F],
      reading: F[Reading]
  ): F[W49PoolAllowances[F, K, R]] =
    Ref
      .of[F, Pools[K, R]](Pools(Vector.empty, Map.empty, Map.empty))
      .map(new W49PoolAllowances(budget, reading, _))
