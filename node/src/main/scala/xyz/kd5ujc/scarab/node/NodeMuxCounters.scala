// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Sync, Temporal}
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.MuxCounters
import xyz.kd5ujc.scarab.node.metrics.{Metrics, MuxCountersGauges}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The node's mux counters: one set its node-to-node muxes count in, and one its node-to-client
  * muxes count in where it serves a local socket, as diffusion makes them (`withCounters`,
  * `ouroboros-network/lib/Ouroboros/Network/Diffusion.hs` 259-268 at f4bf3dd0).
  */
final case class NodeMuxCounters[F[_]](remote: MuxCounters[F], local: Option[MuxCounters[F]])

object NodeMuxCounters:
  /** `countersInterval` (`network-mux/src/Network/Mux/Counters.hs` 396-400 at f4bf3dd0), which
    * cardano-node 11.2.4 takes as it is (`Cardano/Node/Run.hs` 1030).
    */
  val Interval: FiniteDuration = 7.seconds

  /** The sets of the build: cardano-node 11.2.4 keeps them; 11.1.3's network-mux has none; the
    * Leios build's rc-2026w50 has them too, which is #1573's to take up.
    */
  def forBuild[F[_]: Sync](
      build: ReferenceBuild,
      localSocket: Boolean
  ): F[Option[NodeMuxCounters[F]]] =
    build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Sync[F].pure(None)
      case ReferenceBuild.Release11_2 =>
        (MuxCounters.make[F], Option.when(localSocket)(()).traverse(_ => MuxCounters.make[F]))
          .mapN(NodeMuxCounters(_, _))
          .map(Some(_))

  /** Every [[Interval]], the counts of each set into its gauges, for as long as it runs, as the
    * reference's loop snapshots each set and its metrics are set from the snapshot (`countersLoop`,
    * `Counters.hs` 402-420): the first after one interval.
    */
  def gauging[F[_]: Temporal](counters: NodeMuxCounters[F], metrics: Metrics[F]): F[Unit] =
    def set(side: MuxCountersGauges.Side, set: MuxCounters[F]): F[Unit] =
      set.failures.flatMap(side.values(_).traverse_((gauge, n) => metrics.set(gauge, n.toDouble)))
    val snapshot =
      set(MuxCountersGauges.remote, counters.remote) *>
        counters.local.traverse_(set(MuxCountersGauges.local, _))
    (Temporal[F].sleep(Interval) *> snapshot).foreverM[Unit]
