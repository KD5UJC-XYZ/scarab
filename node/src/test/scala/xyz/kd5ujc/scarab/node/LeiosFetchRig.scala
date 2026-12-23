// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Resource}
import cats.mtl.Raise
import fs2.Stream
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{EbBounds, LeiosVotingHorizon, StdGen}
import xyz.kd5ujc.scarab.network.{HotBundle, IngressLimits, Mux, NodeToNode, NodeToNodeServer}
import xyz.kd5ujc.scarab.protocol.{EbPoint, NtnVersion, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreSuite,
  writeEbBody
}

/** The node's Leios fetch as the suites run it: over a store, with no mempool, and with what it
  * acquires readable in order.
  */
object LeiosFetchRig:
  private val ingress = IngressLimits.nodeToNode(ReferenceBuild.Leios)

  /** The version both sides offer at most: 16, the first whose connections run the Leios
    * mini-protocols (`versionHasLeios`, `Ouroboros/Consensus/Network/NodeToNode.hs:1694-1695` at
    * ouroboros-consensus ee9649b0).
    */
  private val version = NtnVersion.V16

  /** A connection the Leios build dials, with its ingress limits: a reply to a client that is not
    * running ends it.
    */
  val dialling: NodeToNode.Settings = NodeToNode.Settings(
    bundle = HotBundle.Leios,
    mux = Mux.Config(ingress = ingress),
    maxVersion = version
  )

  /** A connection the Leios build accepts, with the same limits and versions. */
  val accepting: NodeToNodeServer.Settings = NodeToNodeServer.Settings(
    bundle = HotBundle.Leios,
    mux = Mux.Config(role = Mux.Role.Responder, ingress = ingress),
    maxVersion = version
  )

  /** The node's fetch over `store`, from its complete closures, acquiring on `acquisitions`, the
    * store's failure told to `fatal`.
    */
  def node(
      store: LeiosStore[IO],
      acquisitions: LeiosAcquisitions[IO],
      slotOnset: BigInt => IO[BigInt] = LeiosNotifyRelaySuite.justBegun,
      limits: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default,
      fatal: LeiosStoreError => IO[Unit] = e => IO.raiseError(new AssertionError(e.toString))
  ): IO[LeiosFetchNode[IO]] =
    LeiosStoreSuite.ok(
      LeiosTxCache
        .create[IO]
        .flatMap(txCache =>
          LeiosFetchNode.create[IO](
            store,
            StdGen.mk(4),
            LeiosStoreSuite.slot(0),
            fatal,
            _ => IO.pure(None),
            slotOnset,
            LeiosNotifyRelaySuite.neverDue,
            acquisitions,
            IO.pure(None),
            LeiosMempoolTxs.none[IO],
            txCache,
            limits
          )
        )
    )

  /** Forecasts of no bounds, every slot within ten of the current one worth voting on. */
  val unbounded: LeiosFetchKernel.Forecasts[Unit] =
    LeiosFetchKernel.Forecasts(_ => Left(()), horizon)

  /** Forecasts of `bounds` at every slot, with the same horizon. */
  def bounded(bounds: EbBounds): LeiosFetchKernel.Forecasts[Unit] =
    LeiosFetchKernel.Forecasts(_ => Right(bounds), horizon)

  private def horizon(current: Word64): Option[LeiosVotingHorizon] =
    Some(LeiosVotingHorizon(current, LeiosStoreSuite.slot(10)))

  /** The fetch's threads at `slot`, its immutable tip staying where it is. */
  def running(node: LeiosFetchNode[IO], slot: Option[Word64]): Resource[IO, Unit] =
    node.kernel[Unit](IO.pure(slot), IO.pure(unbounded), Stream.empty, IO.raiseError)

  /** `eb` 's body and the transactions `txs`, at their offsets, written at `point`. */
  def write(store: LeiosStore[IO], point: EbPoint, eb: LeiosEb, txs: Vector[(Int, Bytes)])(using
      Raise[IO, LeiosStoreError]
  ): IO[Unit] = store.writeEbBody(point, eb, Vector.empty, SortedMap.from(txs)).void

  /** The endorser block of `txs`. */
  def endorsing(txs: NonEmptyVector[Bytes]): LeiosEb =
    LeiosStoreSuite.eb(txs.map(LeiosStoreSuite.entry))
