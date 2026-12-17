// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Sync, Temporal}
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.MuxCounters
import xyz.kd5ujc.scarab.node.metrics.{Metrics, MuxCountersGauges}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** One of the node's sets of mux counters: its node-to-node muxes' (`Remote`) or its node-to-client
  * muxes' (`Local`), the reference's `Side` (ouroboros-network f4bf3dd0
  * `tracing/Network/Mux/Tracing.hs` 600-604).
  */
enum MuxSet:
  case Remote, Local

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

  /** Every [[Interval]], a snapshot of each set into its gauges and to `traced`, for as long as it
    * runs, as the reference's loop traces each set's snapshot, which its metrics are set from
    * (`countersLoop`, `Counters.hs` 405-424): the first after one interval, the remote set first. A
    * gauge is a `Double`, so a byte count past 2^53 (8 PiB) is exported rounded, where the
    * reference's integer metric is exact; the line keeps the exact `Long`.
    */
  def gauging[F[_]: Temporal](
      counters: NodeMuxCounters[F],
      metrics: Metrics[F],
      traced: (MuxSet, MuxCounters.Counts) => F[Unit]
  ): F[Unit] =
    def read(which: MuxSet, side: MuxCountersGauges.Side, set: MuxCounters[F]): F[Unit] =
      set.snapshot.flatMap(counts =>
        side.values(counts).traverse_((gauge, n) => metrics.set(gauge, n.toDouble)) *>
          traced(which, counts)
      )
    val snapshot =
      read(MuxSet.Remote, MuxCountersGauges.remote, counters.remote) *>
        counters.local.traverse_(read(MuxSet.Local, MuxCountersGauges.local, _))
    (Temporal[F].sleep(Interval) *> snapshot).foreverM[Unit]
