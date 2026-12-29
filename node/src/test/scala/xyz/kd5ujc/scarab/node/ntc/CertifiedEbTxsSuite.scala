// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.Id
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{CertRbWithoutEbTxs, LeiosBlock}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.network.ChainSyncServer
import xyz.kd5ujc.scarab.node.RecordedLeiosClosure
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.CardanoBlockFetch.RawNtNBlock
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, Tip}

/** Node-to-client ChainSync sends a block that certifies an endorser block with the endorser
  * block's transactions (consensus#2566; `inlineCertifiedEbTxs` and `inlineCertifiedEbTxsFollower`,
  * ouroboros-consensus a65b396b `Ouroboros/Consensus/MiniProtocol/ChainSync/Server.hs:144-265`, and
  * its suite `Test/Consensus/Cardano/MiniProtocol/ChainSync/Server.hs`), on the testnet's recorded
  * blocks (`fixtures/leios/testnet/blocks-rc-2026w44.tsv`: a certifying block, and the block of
  * slot 1,455,869 that announced the recorded endorser block of [[RecordedLeiosClosure]]).
  */
class CertifiedEbTxsSuite extends CatsEffectSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private lazy val blocks: Map[String, Bytes] =
    Files
      .readAllLines(Path.of("fixtures", "leios", "testnet", "blocks-rc-2026w44.tsv"))
      .asScala
      .toVector
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map(_.split('\t'))
      .map(r => r(0) -> hex(r(5)))
      .toMap

  private lazy val certifying = blocks("certifying")
  private lazy val announcing = blocks("announcing-with-txs")
  private lazy val eb: EbPoint = RecordedLeiosClosure.point
  private lazy val txs: Vector[Bytes] = RecordedLeiosClosure.stored.map(_._2)

  private def closure(point: EbPoint): Id[Option[Vector[Bytes]]] = Option.when(point == eb)(txs)

  private def decoded(raw: Bytes): LeiosBlock =
    LeiosBlock.decode(raw).fold(e => fail(e.message), identity)

  test("the announcing block names the recorded endorser block") {
    assertEquals(CertifiedEbTxs.announcedBy(announcing), Some(eb))
    // a certifying block may announce one of its own, at its slot
    assertEquals(
      CertifiedEbTxs.announcedBy(certifying).map(_.slot.toBigInt),
      Some(decoded(certifying).header.slot)
    )
  }

  test("a block without a certificate is sent as stored, and so are bytes that are no block") {
    assertEquals(
      CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(Some(eb), announcing),
      Right(CertifiedEbTxs.Sent.AsStored)
    )
    assertEquals(
      CertifiedEbTxs
        .prepared[Id](closure, ReferenceBuild.Leios)(None, Bytes.fromArray(Array[Byte](1, 2, 3))),
      Right(CertifiedEbTxs.Sent.AsStored)
    )
  }

  test("a certifying block is sent with the endorser block's transactions, its header as it came") {
    val stored = decoded(certifying)
    CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(Some(eb), certifying) match
      case Right(CertifiedEbTxs.Sent.Inlined(point, bytes)) =>
        val sent = decoded(bytes)
        assertEquals(point, stored.header.point)
        assertEquals(sent.header.raw, stored.header.raw)
        // each transaction as the store holds it (`toCBORForBlockInclusion = encodePreEncoded .
        // originalBytes`), in the endorser block's order
        assertEquals(sent.transactions.map(DijkstraTx.forBlockInclusion), txs)
        assertEquals(
          sent.leiosCertificate.map(_.certificate),
          stored.leiosCertificate.map(_.certificate)
        )
        assertEquals(sent.perasCertificate, stored.perasCertificate)
        // the header stays as it is, so its body hash no longer matches the body
        assert(sent.bodyHash != sent.header.bodyHash)
        assertEquals(stored.bodyHash, stored.header.bodyHash)
      case other => fail(other.toString)
  }

  test("no announcement, an endorser block not stored and a transaction that does not decode") {
    val point = decoded(certifying).header.point
    assertEquals(
      CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(None, certifying),
      Left(CertRbWithoutEbTxs.NoAnnouncement(point))
    )
    val other = EbPoint(eb.slot, EbHash.fromBytes(Bytes.fromArray(Array.fill[Byte](32)(7))))
    assertEquals(
      CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(Some(other), certifying),
      Left(CertRbWithoutEbTxs.MissingEndorserBlock(point, other))
    )
    val broken = txs.take(2) :+ Bytes.fromArray(Array[Byte](0x80.toByte)) :+ txs(2)
    CertifiedEbTxs.prepared[Id](_ => Some(broken), ReferenceBuild.Leios)(Some(eb), certifying) match
      case Left(CertRbWithoutEbTxs.EbTxsNotInlined(p, index, _)) =>
        assertEquals((p, index), (point, 2))
      case other => fail(other.toString)
  }

  test("a stored certifying block whose body does not decode is Undecodable, not sent as stored") {
    // the header read alone, as the follower's `GetHeader` reads it, so the block is known to
    // certify, then the stored block decoded (`inlineCertifiedEbTxs`'s `decodeStored`,
    // ouroboros-consensus a65b396b `Ouroboros/Consensus/MiniProtocol/ChainSync/Server.hs:221-235`)
    val point = decoded(certifying).header.point
    val truncated = certifying.take(certifying.size - 1)
    CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(Some(eb), truncated) match
      case Left(CertRbWithoutEbTxs.Undecodable(p, _)) => assertEquals(p, point)
      case other                                      => fail(other.toString)
    // the block's record of an indefinite length, `[8, [_ header, body]]`, its body cut short
    assertEquals(certifying.take(3), Bytes.fromArray(Array[Byte](0x82.toByte, 8, 0x82.toByte)))
    val indefinite = Bytes.fromArray(Array[Byte](0x82.toByte, 8, 0x9f.toByte)) ++
      certifying.drop(3).take(certifying.size - 4)
    CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(Some(eb), indefinite) match
      case Left(CertRbWithoutEbTxs.Undecodable(p, _)) => assertEquals(p, point)
      case other                                      => fail(other.toString)
    // a record that declares three items, `[8, [header, body, ...]]`, its header intact: the
    // header is read at its place, the block is known to certify, and it does not decode
    val threeItems = Bytes.fromArray(Array[Byte](0x82.toByte, 8, 0x83.toByte)) ++ certifying.drop(3)
    CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(Some(eb), threeItems) match
      case Left(CertRbWithoutEbTxs.Undecodable(p, _)) => assertEquals(p, point)
      case other                                      => fail(other.toString)
    // a block that announces without certifying is still sent as stored, not decoded
    assertEquals(
      CertifiedEbTxs.prepared[Id](closure, ReferenceBuild.Leios)(
        Some(eb),
        announcing.take(announcing.size - 1)
      ),
      Right(CertifiedEbTxs.Sent.AsStored)
    )
  }

  private def raw(bytes: Bytes): RawNtNBlock =
    RawNtNBlock.from(bytes).fold(e => fail(e.message), identity)

  /** A source that gives `updates` in turn. */
  private def source(
      updates: Vector[ChainSyncServer.Update[RawNtNBlock]]
  ): IO[ChainSyncServer.Source[IO, RawNtNBlock]] =
    Ref.of[IO, Vector[ChainSyncServer.Update[RawNtNBlock]]](updates).map { left =>
      new ChainSyncServer.Source[IO, RawNtNBlock]:
        def intersect(points: Vector[Point]) = IO.pure(Left(Tip.Origin))
        def poll = left.modify(us => (us.drop(1), us.headOption))
        def await =
          poll.flatMap(_.fold(IO.raiseError(new AssertionError("no more updates")))(IO.pure))
    }

  private def following(
      updates: Vector[ChainSyncServer.Update[RawNtNBlock]],
      held: Map[Point, Bytes]
  ): IO[(Vector[ChainSyncServer.Update[RawNtNBlock]], Vector[CertRbWithoutEbTxs])] =
    for
      failures <- Ref.of[IO, Vector[CertRbWithoutEbTxs]](Vector.empty)
      inner <- source(updates)
      outer <- CertifiedEbTxs.following[IO](
        inner,
        eb => IO.pure(closure(eb)),
        point => IO.pure(held.get(point)),
        reason => failures.update(_ :+ reason).as(raw(Bytes.empty)),
        ReferenceBuild.Leios
      )
      sent <- outer.poll.replicateA(updates.size)
      failed <- failures.get
    yield (sent.flatten.toVector, failed)

  private def forward(bytes: Bytes) =
    ChainSyncServer.Update.RollForward(decoded(bytes).header.point, raw(bytes), Tip.Origin)

  test("the follower keeps the announcement of the last block sent for the next") {
    following(Vector(forward(announcing), forward(certifying)), Map.empty).map { (sent, failed) =>
      assertEquals(failed, Vector.empty)
      assertEquals(sent.head, forward(announcing))
      sent(1) match
        case ChainSyncServer.Update.RollForward(_, block, _) =>
          assertEquals(decoded(block.bytes).transactions.size, txs.size)
        case other => fail(other.toString)
    }
  }

  test("after a roll-back the announcement is read from the block at the roll-back point") {
    val at = decoded(announcing).header.point
    val back = ChainSyncServer.Update.RollBackward(at, Tip.Origin)
    following(Vector(back, forward(certifying)), Map(at -> announcing)).map { (sent, failed) =>
      assertEquals(failed, Vector.empty)
      sent(1) match
        case ChainSyncServer.Update.RollForward(_, block, _) =>
          assertEquals(decoded(block.bytes).transactions.size, txs.size)
        case other => fail(other.toString)
    }
  }

  test("a certifying block first, or after a roll-back to the origin, follows no announcement") {
    val point = decoded(certifying).header.point
    val toOrigin = ChainSyncServer.Update.RollBackward(Point.Origin, Tip.Origin)
    // a block the server does not hold announces nothing
    val unheld = Vector(
      forward(announcing),
      ChainSyncServer.Update.RollBackward(decoded(announcing).header.point, Tip.Origin),
      forward(certifying)
    )
    Vector(
      Vector(forward(certifying)),
      Vector(forward(announcing), toOrigin, forward(certifying)),
      unheld
    ).traverse(updates => following(updates, Map.empty).map(_._2))
      .map(failed =>
        assertEquals(failed, Vector.fill(3)(Vector(CertRbWithoutEbTxs.NoAnnouncement(point))))
      )
  }
end CertifiedEbTxsSuite
