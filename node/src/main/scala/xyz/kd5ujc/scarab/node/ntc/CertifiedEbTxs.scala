// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.Monad
import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{CertRbWithoutEbTxs, LeiosBlock}
import xyz.kd5ujc.scarab.network.ChainSyncServer
import xyz.kd5ujc.scarab.protocol.{EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.CardanoBlockFetch.RawNtNBlock
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Node-to-client ChainSync sends a block that certifies an endorser block with the endorser
  * block's transactions in its body (consensus#2566; `chainSyncBlocksServer`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/MiniProtocol/ChainSync/Server.hs:103-134`), so that a local client
  * sees the transactions the block applies. Every other block is sent as stored. The node-to-node
  * ChainSync and BlockFetch send blocks as stored, as there.
  */
private[node] object CertifiedEbTxs:
  /** `announcedEb` (`Server.hs:186-190`, ouroboros-consensus a65b396b): the endorser block a
    * block's header announces, at the block's slot; none for a block of another era, one that
    * announces nothing, or one whose header does not decode.
    */
  def announcedBy(raw: Bytes): Option[EbPoint] =
    LeiosBlock
      .dijkstraHeader(raw)
      .toOption
      .flatten
      .flatMap(h => h.leios.announcement.map(a => EbPoint(Word64.clamped(h.slot), a.hash)))

  /** What a block is sent as: as stored, or with the endorser block's transactions inlined. */
  enum Sent:
    case AsStored
    case Inlined(point: Point, bytes: Bytes)

  /** `inlineCertifiedEbTxs` (`Server.hs:192-235`, ouroboros-consensus a65b396b): a block whose
    * header says its body holds a certificate is sent with the transactions of the endorser block
    * the block before it announced, `announced`, which `closure` gives in their order
    * ([[LeiosBlock.withEndorserBlockTxs]]); any other block as stored, not decoded. In the
    * reference's order: no announcement, then the block that does not decode, then the endorser
    * block the store does not hold, then a transaction that does not decode. Whether a block
    * certifies is read from its header alone ([[LeiosBlock.dijkstraHeader]]), as the reference's
    * follower gives the header beside the stored block, so a certifying block whose body does not
    * decode is `Undecodable`; one whose envelope or header does not decode, which a stored block's
    * cannot, is sent as stored, as a block of any other era is.
    */
  def prepared[F[_]: Monad](
      closure: EbPoint => F[Option[Vector[Bytes]]],
      build: ReferenceBuild
  )(
      announced: Option[EbPoint],
      raw: Bytes
  ): F[Either[CertRbWithoutEbTxs, Sent]] =
    LeiosBlock.dijkstraHeader(raw) match
      case Right(Some(header)) if header.leios.blockBodyContainsLeiosCert =>
        val point = header.point
        announced match
          case None => Monad[F].pure(Left(CertRbWithoutEbTxs.NoAnnouncement(point)))
          case Some(eb) =>
            LeiosBlock.decode(raw, build) match
              case Left(error) => Monad[F].pure(Left(CertRbWithoutEbTxs.Undecodable(point, error)))
              case Right(block) =>
                closure(eb).map {
                  case None => Left(CertRbWithoutEbTxs.MissingEndorserBlock(point, eb))
                  case Some(txs) =>
                    LeiosBlock
                      .withEndorserBlockTxs(block, txs, build)
                      .bimap(
                        (index, cause) => CertRbWithoutEbTxs.EbTxsNotInlined(point, index, cause),
                        Sent.Inlined(point, _)
                      )
                }
      case Right(_) | Left(_) => Monad[F].pure(Right(Sent.AsStored))

  /** `inlineCertifiedEbTxsFollower` (`Server.hs:144-190`, ouroboros-consensus a65b396b): `inner` 's
    * updates, each block sent as [[prepared]] prepares it, the endorser block the last block sent
    * announced kept for the next; after a roll-back, the one the block at the roll-back point
    * announced, read by `blockAt` (none at the origin, or for a block not held). An intersection
    * needs no step of its own: it is always followed by a roll-back. A block that cannot be sent is
    * `failed` 's, which ends the client's connection, as the reference's server thread throws.
    */
  def following[F[_]: Sync](
      inner: ChainSyncServer.Source[F, RawNtNBlock],
      closure: EbPoint => F[Option[Vector[Bytes]]],
      blockAt: Point.Block => F[Option[Bytes]],
      failed: CertRbWithoutEbTxs => F[RawNtNBlock],
      build: ReferenceBuild
  ): F[ChainSyncServer.Source[F, RawNtNBlock]] =
    Ref.of[F, Option[EbPoint]](None).map { announcedVar =>
      new ChainSyncServer.Source[F, RawNtNBlock]:
        def intersect(points: Vector[Point]) = inner.intersect(points)

        def poll: F[Option[ChainSyncServer.Update[RawNtNBlock]]] =
          inner.poll.flatMap(_.traverse(onUpdate))

        def await: F[ChainSyncServer.Update[RawNtNBlock]] = inner.await.flatMap(onUpdate)

        private def onUpdate(
            update: ChainSyncServer.Update[RawNtNBlock]
        ): F[ChainSyncServer.Update[RawNtNBlock]] =
          update match
            case ChainSyncServer.Update.RollForward(at, block, tip) =>
              for
                announced <- announcedVar.get
                sent <- prepared(closure, build)(announced, block.bytes).flatMap {
                  case Left(reason)         => failed(reason)
                  case Right(Sent.AsStored) => Sync[F].pure(block)
                  case Right(Sent.Inlined(point, bytes)) =>
                    RawNtNBlock
                      .from(bytes)
                      .fold(e => failed(CertRbWithoutEbTxs.Unsendable(point, e)), Sync[F].pure)
                }
                _ <- announcedVar.set(announcedBy(block.bytes))
              yield ChainSyncServer.Update.RollForward(at, sent, tip)
            case ChainSyncServer.Update.RollBackward(point, tip) =>
              val announced = point match
                case Point.Origin       => Sync[F].pure(Option.empty[EbPoint])
                case block: Point.Block => blockAt(block).map(_.flatMap(announcedBy))
              announced.flatMap(announcedVar.set).as(update)
            case ChainSyncServer.Update.NotKept(_) => Sync[F].pure(update)
    }
