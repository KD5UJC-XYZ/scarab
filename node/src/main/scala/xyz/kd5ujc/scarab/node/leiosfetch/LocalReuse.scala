// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.kernel.Concurrent
import cats.Applicative
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, VersionWord16}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.LeiosTxHash

import LocalReuse.PreparedTxs

/** The transactions of a received body the node has at hand, chosen once a body (`LocalReuse`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/LocalReuse.hs:61-86`): it holds no queue
  * and no permit, which are the body workers'.
  */
trait LocalReuse[F[_]]:
  /** `prepareBodyTxs`: of the transactions `references` lists, by offset, those the source has,
    * each checked against the size and the hash listed. Where the fetch is closing, or closes while
    * the source is waited for, nothing is reused.
    */
  def prepare(
      closing: LocalReuse.Closing[F],
      references: SortedMap[Int, (LeiosTxHash, BytesSize)]
  ): F[PreparedTxs]

object LocalReuse:
  /** Whether the fetch closes (`runtimeClosing`), now and as a wait. */
  final case class Closing[F[_]](now: F[Boolean], reached: F[Unit])

  /** Where a body's transactions are looked for (`LocalSource`, `LocalReuse.hs:26-32` at ee9649b0):
    * one selection of the transactions named, with the major protocol version they were all
    * validated under, if the source names one; then the bytes of each selected. A selection without
    * a version is reused, but never told as validated.
    */
  final case class LocalSource[F[_], T](
      lookup: Vector[(LeiosTxHash, BytesSize)] => F[(Map[LeiosTxHash, T], Option[VersionWord16])],
      bytes: T => F[Option[Bytes]]
  )

  /** The checked transactions to write with the body, by offset, and which were validated, under
    * what (`PreparedTxs`, `LocalReuse.hs:56-59` at ee9649b0). Neither says that the point holds
    * them.
    */
  final case class PreparedTxs(
      bytes: SortedMap[Int, Bytes],
      validated: Map[LeiosTxHash, VersionWord16]
  ) derives CanEqual

  /** `mempoolLocalSource` (`LocalReuse.hs:43-54` at ee9649b0), of the mempool whose index
    * `readIndex` reads as one state.
    */
  def mempool[F[_]: Applicative](readIndex: F[LeiosTxIndex]): LocalSource[F, Bytes] =
    LocalSource(
      requested =>
        readIndex.map(index =>
          (requested.flatMap((h, _) => index.txs.get(h).map(h -> _)).toMap, index.protVer)
        ),
      _.some.pure[F]
    )

  /** `newLocalReuse` (`LocalReuse.hs:65-86` at ee9649b0). The reference reads `closing` in the
    * transaction of the selection, so that closing ends a selection that waits; the source is an
    * effect here, raced against the closing. The choice is made once: what the source has
    * afterwards changes neither the transactions chosen nor their version.
    */
  def of[F[_], T](source: LocalSource[F, T])(using F: Concurrent[F]): LocalReuse[F] =
    (closing, references) =>
      val nothing: (Map[LeiosTxHash, T], Option[VersionWord16]) = (Map.empty, None)
      val selected = closing.now.ifM(
        F.pure(nothing),
        F.race(closing.reached, source.lookup(references.values.toVector))
          .map(_.getOrElse(nothing))
      )
      selected.flatMap((hits, version) =>
        references.toVector
          .traverseFilter { case (offset, (hash, size)) =>
            hits
              .get(hash)
              .flatTraverse(source.bytes)
              .map(_.filter(isListed(_, hash, size)).map(raw => (offset, hash, raw)))
          }
          .map(reused =>
            PreparedTxs(
              SortedMap.from(reused.map((offset, _, raw) => offset -> raw)),
              version.fold(Map.empty)(v => reused.map((_, hash, _) => hash -> v).toMap)
            )
          )
      )

  private def isListed(raw: Bytes, hash: LeiosTxHash, size: BytesSize): Boolean =
    raw.size.toLong == size.toLong && LeiosTxHash.fromBytes(Blake2b.hash256.hash(raw)) == hash
