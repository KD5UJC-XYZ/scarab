// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import xyz.kd5ujc.scarab.network.recvPrefix
import xyz.kd5ujc.scarab.node.assertions.Assertions
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import cats.mtl.Handle
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Block, NodeError}
import xyz.kd5ujc.scarab.ledger.TestLedger.{out, txIn}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  EraTag,
  Hash32,
  Mary,
  Shelley,
  ShelleyBasedEra,
  VocabError
}
import xyz.kd5ujc.scarab.network.{
  Bearer,
  HandshakeClient,
  LocalTxMonitorServer,
  LocalTxSubmissionServer,
  Mux,
  MuxChannel,
  NetworkError,
  NodeToClientServer,
  Settled
}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.Snapshot
import xyz.kd5ujc.scarab.node.MirrorRules
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{Era, Handshake, LocalTxMonitor, ProtocolError, Protocols}
import xyz.kd5ujc.scarab.protocol.ChainSync.Role
import xyz.kd5ujc.scarab.protocol.LocalTxMonitor.{Kind, Message, State}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import scala.concurrent.duration.*

import TxKit.*

/** The mempool as LocalTxMonitor reports it, against the rules the reference's server applies. */
class LocalMonitorSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ScalaCheckSuite:
  private given Assertions[IO] = Assertions.noop[IO]
  private given cats.mtl.Raise[IO, xyz.kd5ujc.scarab.ledger.StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: xyz.kd5ujc.scarab.ledger.StorageError, A](error: E): IO[A] = IO(
      fail(error.message)
    )
  private def pool(capacityOverride: Option[Long] = None) =
    MempoolState.empty(Right(ledger(4)), 1000, capacityOverride.map(word32))

  private def held(raws: Bytes*): MempoolState =
    raws.foldLeft(pool())((s, raw) =>
      s.add(raw, env, Source.Local).fold(r => fail(r.message), _._1)
    )

  test("the snapshot is validated for the slot after the tip, in arrival order") {
    val (t1, id1) = pay(1)
    val (t2, id2) = pay(2)
    val snap = LocalMonitor.snapshot(held(t1, t2))
    assertEquals(snap.slot, BigInt(1001))
    assertEquals(
      snap.txs.map(_.tx),
      Vector(LocalMonitor.wrapTx(Era.Conway, t1), LocalMonitor.wrapTx(Era.Conway, t2))
    )
    assertEquals(snap.has(LocalMonitor.wrapId(Era.Conway, id1)), Right(true))
    assertEquals(snap.has(LocalMonitor.wrapId(Era.Conway, id2)), Right(true))
    assertEquals(
      snap.has(LocalMonitor.wrapId(Era.Conway, Bytes(Vector.fill(32)(7.toByte)))),
      Right(false)
    )
  }

  private def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
  private def refused(cause: GenTxId.Refusal) = Left(ProtocolError.UndecodableTxId(cause))

  /** `[era, h'id']`, an id of a Shelley-based era. */
  private def tagged(era: Int, id: Bytes): Bytes = hex(f"82$era%02x5820") ++ id

  /** `[0, [constructor, h'hash']]`, one of Byron's four ids. */
  private def byron(constructor: Int, hash: Bytes): Bytes =
    hex(f"820082$constructor%02x5820") ++ hash

  test("a held transaction is found under every era's tag, and under Byron's four ids") {
    val (t1, id1) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    (1 to 7).foreach(era => assertEquals(snap.has(tagged(era, id1)), Right(true), s"era $era"))
    (0 to 3).foreach(c => assertEquals(snap.has(byron(c, id1)), Right(true), s"Byron $c"))
  }

  test("an id that no held transaction has answers false under every tag") {
    val (t1, _) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    val absent = Bytes(Vector.fill(32)(7.toByte))
    (1 to 7).foreach(era => assertEquals(snap.has(tagged(era, absent)), Right(false), s"era $era"))
    (0 to 3).foreach(c => assertEquals(snap.has(byron(c, absent)), Right(false), s"Byron $c"))
    assertEquals(LocalMonitor.snapshot(pool()).has(tagged(6, absent)), Right(false))
  }

  property("membership is the hash's, whatever era or Byron id names it") {
    val (t1, id1) = pay(1)
    val held1 = Set(id1)
    val anyId = Gen.oneOf(
      Gen.const(id1),
      Gen.listOfN(32, Gen.choose(0, 255)).map(bs => Bytes(bs.map(_.toByte).toVector))
    )
    val names = Gen.oneOf(
      Gen.choose(1, 7).map(era => (id: Bytes) => tagged(era, id)),
      Gen.choose(0, 3).map(c => (id: Bytes) => byron(c, id))
    )
    val snap = LocalMonitor.snapshot(held(t1))
    forAll(anyId, names) { (id, name) =>
      assertEquals(snap.has(name(id)), Right(held1(id)))
    }
  }

  test("an id the era's decoder refuses is refused with where it stops") {
    val (t1, id1) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    val h = id1.hex
    val short = "11" * 28
    // a 28-byte id in Conway
    assertEquals(
      snap.has(hex(s"8206581c$short")),
      refused(
        GenTxId.Refusal
          .HashLength(Era.Conway, VocabError.WrongHashLength(VocabError.Kind.Hash32, 32, 28))
      )
    )
    // a bare id in Byron, whose decoder reads a list of its constructor and hash
    assertEquals(snap.has(hex(s"82005820$h")), refused(GenTxId.Refusal.ByronEnvelope))
    // an era past the last, and an era index that is not a Word8
    assertEquals(snap.has(hex(s"82085820$h")), refused(GenTxId.Refusal.UnknownEra(8)))
    assertEquals(snap.has(hex(s"821901005820$h")), refused(GenTxId.Refusal.EraIndex))
    assertEquals(snap.has(hex(s"82205820$h")), refused(GenTxId.Refusal.EraIndex))
    // the envelope: an indefinite list, three items, no list
    assertEquals(snap.has(hex(s"9f065820${h}ff")), refused(GenTxId.Refusal.EraEnvelope))
    assertEquals(snap.has(hex(s"83065820${h}00")), refused(GenTxId.Refusal.EraEnvelope))
    assertEquals(snap.has(hex(s"5820$h")), refused(GenTxId.Refusal.EraEnvelope))
    // Byron: a fifth constructor, a constructor past a Word8, a short hash, an indefinite list
    assertEquals(snap.has(hex(s"820082045820$h")), refused(GenTxId.Refusal.UnknownByronTag(4)))
    assertEquals(snap.has(hex(s"8200821901005820$h")), refused(GenTxId.Refusal.ByronTag))
    assertEquals(
      snap.has(hex(s"82008200581c$short")),
      refused(
        GenTxId.Refusal
          .HashLength(Era.Byron, VocabError.WrongHashLength(VocabError.Kind.Hash32, 32, 28))
      )
    )
    assertEquals(snap.has(hex(s"82009f005820${h}ff")), refused(GenTxId.Refusal.ByronEnvelope))
    // a chunked id, below decoder version 12 (Byron at 1, Conway at 9)
    val chunked = s"5f5810${h.take(32)}5810${h.drop(32)}ff"
    assertEquals(
      snap.has(hex(s"82008200$chunked")),
      refused(GenTxId.Refusal.IndefiniteBytes(Era.Byron))
    )
    assertEquals(
      snap.has(hex(s"8206$chunked")),
      refused(GenTxId.Refusal.IndefiniteBytes(Era.Conway))
    )
    assertEquals(
      snap.has(hex(s"8201$chunked")),
      refused(GenTxId.Refusal.IndefiniteBytes(Era.Shelley))
    )
    // not a byte string: text, a tagged string
    assertEquals(snap.has(hex("82066141")), refused(GenTxId.Refusal.ExpectedBytes(Era.Conway)))
    assertEquals(
      snap.has(hex(s"8206d8185820$h")),
      refused(GenTxId.Refusal.ExpectedBytes(Era.Conway))
    )
    // a float or a simple value is refused where the reference's decoder meets it: after the era
    assertEquals(snap.has(hex("8206f93c00")), refused(GenTxId.Refusal.ExpectedBytes(Era.Conway)))
    assertEquals(snap.has(hex("8206f7")), refused(GenTxId.Refusal.ExpectedBytes(Era.Conway)))
    assertEquals(snap.has(hex("8208f93c00")), refused(GenTxId.Refusal.UnknownEra(8)))
    assertEquals(snap.has(hex("82f93c005820" + h)), refused(GenTxId.Refusal.EraIndex))
    // text that is not UTF-8 is not a well-formed item
    snap.has(hex("820661ff")) match
      case Left(ProtocolError.UndecodableTxId(GenTxId.Refusal.Malformed(_))) => ()
      case other => fail(s"text that is not UTF-8 is malformed: $other")
  }

  test(
    "an id in the forms the reference's decoders also read: any width of a head, chunked from 12"
  ) {
    val (t1, id1) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    val h = id1.hex
    // the era index and the list length at a wider head than needed
    assertEquals(snap.has(hex(s"8218065820$h")), Right(true))
    assertEquals(snap.has(hex(s"9802065820$h")), Right(true))
    assertEquals(snap.has(hex(s"82008218005820$h")), Right(true))
    // Dijkstra reads at version 12: chunked bytes are accepted under 11.1 and 11.2, and refused
    // under Leios (rc-2026w51, cardano-ledger 8261c3ff, #1871)
    val chunkedDijkstra = hex(s"82075f5810${h.take(32)}5810${h.drop(32)}ff")
    assertEquals(snap.has(chunkedDijkstra), Right(true))
    assertEquals(
      LocalMonitor
        .snapshot(held(t1), xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_2)
        .has(chunkedDijkstra),
      Right(true)
    )
    assertEquals(
      LocalMonitor
        .snapshot(held(t1), xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios)
        .has(chunkedDijkstra),
      refused(GenTxId.Refusal.IndefiniteBytes(Era.Dijkstra))
    )
    assertEquals(
      GenTxId.prefix(hex("82075f"), xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios),
      LocalTxMonitor.TxIdPrefix.Refused(GenTxId.Refusal.IndefiniteBytes(Era.Dijkstra))
    )
    assertEquals(
      GenTxId.prefix(hex("82075f"), xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_2),
      LocalTxMonitor.TxIdPrefix.Short
    )
  }

  private val h32 = "11" * 32

  /** Prefixes the reference's decoder fails on, each with a completion and the refusal: the same
    * one [[GenTxId.decode]] gives the whole id.
    */
  private val refusedPrefixes: Vector[(String, String, GenTxId.Refusal)] = Vector(
    ("8208", s"5820$h32", GenTxId.Refusal.UnknownEra(8)),
    ("83", s"065820${h32}00", GenTxId.Refusal.EraEnvelope),
    ("9f", s"065820${h32}ff", GenTxId.Refusal.EraEnvelope),
    ("5820", h32, GenTxId.Refusal.EraEnvelope),
    ("82190100", s"5820$h32", GenTxId.Refusal.EraIndex),
    ("8220", s"5820$h32", GenTxId.Refusal.EraIndex),
    ("823b0000000000000000", s"5820$h32", GenTxId.Refusal.EraIndex),
    ("82008204", s"5820$h32", GenTxId.Refusal.UnknownByronTag(4)),
    ("820083", s"005820${h32}00", GenTxId.Refusal.ByronEnvelope),
    ("82005820", h32, GenTxId.Refusal.ByronEnvelope),
    ("820082190100", s"5820$h32", GenTxId.Refusal.ByronTag),
    ("820082005f", s"5820${h32}ff", GenTxId.Refusal.IndefiniteBytes(Era.Byron)),
    ("82065f", s"5820${h32}ff", GenTxId.Refusal.IndefiniteBytes(Era.Conway)),
    ("82015f", s"5820${h32}ff", GenTxId.Refusal.IndefiniteBytes(Era.Shelley)),
    ("820682", "0102", GenTxId.Refusal.ExpectedBytes(Era.Conway)),
    ("8206d818", s"5820$h32", GenTxId.Refusal.ExpectedBytes(Era.Conway))
  )

  /** Prefixes it waits on: the rest may still make an id it reads, or its next token, or the hash's
    * length, which is judged once the string has arrived whole, has not arrived.
    */
  private val shortPrefixes: Vector[String] = Vector(
    "",
    "82",
    "98",
    "9802",
    "8206",
    "8218",
    "821801",
    "821901",
    "823b00",
    "82075f",
    "82075f41",
    "820658",
    "8206582011",
    "8206581c11",
    "82008200",
    "8200820358",
    "8200821901"
  )

  test("a prefix of an id is refused at the token the reference's decoder fails on, not before") {
    refusedPrefixes.foreach { (prefix, completion, refusal) =>
      assertEquals(
        GenTxId.prefix(hex(prefix)),
        LocalTxMonitor.TxIdPrefix.Refused(refusal),
        s"prefix $prefix"
      )
      assertEquals(GenTxId.decode(hex(prefix + completion)), Left(refusal), s"whole $prefix")
    }
    shortPrefixes.foreach(prefix =>
      assertEquals(GenTxId.prefix(hex(prefix)), LocalTxMonitor.TxIdPrefix.Short, s"prefix $prefix")
    )
  }

  /** An id the decoder reads: every era, Byron's four constructors, the heads at any width, a
    * chunked hash in Dijkstra.
    */
  private val readIds: Gen[Bytes] =
    // an index or constructor below 24, at each width of its head
    def word(n: Int): Gen[String] =
      Gen.oneOf(f"$n%02x", f"18$n%02x", f"1900$n%02x", f"1a000000$n%02x", f"1b00000000000000$n%02x")
    val pair = Gen.oneOf("82", "9802", "990002")
    for
      era <- Gen.choose(0, 7)
      hash <- Gen.listOfN(32, Gen.choose(0, 255)).map(_.map(b => f"$b%02x").mkString)
      envelope <- pair
      index <- word(era)
      id <-
        if era == 0 then
          for
            inner <- pair
            constructor <- Gen.choose(0, 3).flatMap(word)
          yield s"$inner${constructor}5820$hash"
        else if era == 7 then
          Gen.oneOf(s"5820$hash", s"5f5810${hash.take(32)}5810${hash.drop(32)}ff")
        else Gen.const(s"5820$hash")
    yield hex(s"$envelope$index$id")

  property("no prefix of an id the decoder reads is refused") {
    forAll(readIds) { id =>
      assert(GenTxId.decode(id).isRight, id.hex)
      (0 until id.size).foreach(n =>
        assertEquals(
          GenTxId.prefix(Bytes(id.value.take(n))),
          LocalTxMonitor.TxIdPrefix.Short,
          s"${id.hex} cut at $n"
        )
      )
    }
  }

  test("the decoded id keeps its era and Byron's constructor; the hash is what is compared") {
    val id = Bytes(Vector.fill(32)(0x11.toByte))
    val hash = Hash32.fromBytes(id).toOption.get
    assertEquals(
      GenTxId.decode(tagged(6, id)),
      Right(GenTxId.Shelley(ShelleyBasedEra.SConway, hash))
    )
    assertEquals(
      GenTxId.decode(tagged(7, id)),
      Right(GenTxId.Shelley(ShelleyBasedEra.SDijkstra, hash))
    )
    assertEquals(
      GenTxId.decode(tagged(1, id)),
      Right(GenTxId.Shelley(ShelleyBasedEra.SShelley, hash))
    )
    assertEquals(GenTxId.decode(byron(0, id)), Right(GenTxId.Byron(ByronGenTxId.ByronTxId(hash))))
    assertEquals(GenTxId.decode(byron(1, id)), Right(GenTxId.Byron(ByronGenTxId.ByronDlgId(hash))))
    assertEquals(
      GenTxId.decode(byron(2, id)),
      Right(GenTxId.Byron(ByronGenTxId.ByronUpdateProposalId(hash)))
    )
    assertEquals(
      GenTxId.decode(byron(3, id)),
      Right(GenTxId.Byron(ByronGenTxId.ByronUpdateVoteId(hash)))
    )
    assertEquals(
      GenTxId.decode(byron(3, id)).map(_.hash),
      GenTxId.decode(tagged(5, id)).map(_.hash)
    )
  }

  test("the wire forms: [era, #6.24(tx)] and [era, h'id'] across every Shelley-based era") {
    val bodyIdBytes = Bytes(Vector.fill(32)(0x11.toByte))
    val payload = Bytes(Vector(1, 2, 3))
    assertEquals(LocalMonitor.wrapTx(Era.Conway, payload).hex, "8206d81843010203")
    assertEquals(LocalMonitor.wrapId(Era.Conway, bodyIdBytes).hex, "82065820" + "11" * 32)
    Vector(
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway,
      Era.Dijkstra
    ).foreach { era =>
      assertEquals(
        LocalMonitor.wrapTx(era, payload).hex,
        f"82${era.index}%02xd81843010203",
        s"wrapTx $era"
      )
      assertEquals(
        LocalMonitor.wrapId(era, bodyIdBytes).hex,
        f"82${era.index}%02x5820" + "11" * 32,
        s"wrapId $era"
      )
    }
  }

  private type Ended = Either[NetworkError, LocalTxSubmissionServer.End]

  private def send(ch: MuxChannel[IO], state: State, m: Message)(using Handle[IO, NetworkError]) =
    IO.fromEither(
      LocalTxMonitor.encode(state, Role.Client, m).left.map(e => RuntimeException(e.message))
    ).flatMap(ch.send)

  private def receive(ch: MuxChannel[IO], state: State)(using Handle[IO, NetworkError]) =
    ch.recvPrefix(LocalTxMonitor.MaxMessageBytes)(
      LocalTxMonitor.decodePrefix(state, Role.Server, _)
    )

  /** One node-to-client connection to the node's LocalTxMonitor server of `snapshot`, whose client
    * acquires it and then runs `client` with the channel and how the server ended. The server runs
    * in a fiber of the connection's scope, cancelled when it closes.
    */
  private def onTheWire[A](snapshot: Snapshot)(
      client: (MuxChannel[IO], IO[Ended]) => Handle[IO, NetworkError] ?=> IO[A]
  ): IO[A] =
    val magic = 42L
    val source = new LocalTxMonitorServer.Source[IO]:
      def acquire = IO.pure(snapshot)
      def awaitChange(seen: Snapshot) = IO.never
      def txIds = GenTxId.reader
    val connection = Resource.eval(Bearer.inMemory[IO]()).flatMap { (clientEnd, serverEnd) =>
      Handle
        .allow[NetworkError](
          NodeToClientServer
            .accept(
              serverEnd,
              magic,
              _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
              GenTx.reader,
              txMonitor = Some(source)
            )
            .map(Right(_): Ended)
        )
        .rescue(e => IO.pure(Left(e)))
        .background
        .map(joined => (clientEnd, joined.flatMap(_.embedNever)))
    }
    connection.use { (clientEnd, server) =>
      Handle
        .allow[NetworkError] {
          Mux.resource(clientEnd, Set(0, 9), Mux.Config()).use { mux =>
            for
              hs <- mux.channel(0)
              _ <- HandshakeClient.run(
                hs,
                Vector(23).map(v => v -> Handshake.Data(magic)),
                suite = Handshake.Suite.NodeToClient
              )
              ch <- mux.channel(9)
              _ <- send(ch, State.Idle, Message.Acquire)
              _ <- receive(ch, State.Acquiring)
              result <- client(ch, server)
            yield result
          }
        }
        .rescue(e => IO.raiseError(RuntimeException(e.message)))
    }

  /** [[onTheWire]]: the client asks `HasTx` of each of `answered` and reads the replies, then sends
    * `request`, a `HasTx` message written as raw bytes, and waits for the server to end. The
    * replies, and how the server ended; a reply to `request` fails the test.
    */
  private def refusedOnTheWire(
      snapshot: Snapshot,
      answered: Vector[Bytes],
      request: Bytes
  ): IO[(Vector[Message], Ended)] =
    onTheWire(snapshot) { (ch, server) =>
      // the reply the server should not send, or none once the client sees the connection end
      val reply: IO[Option[Message]] =
        Handle
          .allow[NetworkError](receive(ch, State.Busy(Kind.HasTx)).map(Option(_)))
          .rescue(_ => IO.pure(None))
      for
        replies <- answered.traverse(item =>
          send(ch, State.Acquired, Message.HasTx(item)) *> receive(ch, State.Busy(Kind.HasTx))
        )
        _ <- ch.send(request)
        _ <- ch.flush
        first <- IO.race(server, reply)
        ended <- first match
          case Left(ended)         => IO.pure(ended)
          case Right(None)         => server
          case Right(Some(answer)) => IO(fail(s"a refused id was answered: $answer"))
      yield (replies, ended)
    }

  test(
    "on the wire, a held id is found under another era's tag; a refused id ends the connection"
  ) {
    val (t1, id1) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    val h = id1.hex
    // a 28-byte id in Conway, a bare id in Byron, an era past the last
    val shapes = Vector(
      hex("8206581c" + "11" * 28) -> GenTxId.Refusal.HashLength(
        Era.Conway,
        VocabError.WrongHashLength(VocabError.Kind.Hash32, 32, 28)
      ),
      hex(s"82005820$h") -> GenTxId.Refusal.ByronEnvelope,
      hex(s"82085820$h") -> GenTxId.Refusal.UnknownEra(8)
    )
    shapes.traverse { (shape, refusal) =>
      refusedOnTheWire(
        snap,
        Vector(tagged(5, id1), byron(0, id1), tagged(6, Bytes(Vector.fill(32)(7.toByte)))),
        hex("8207") ++ shape
      ).map((replies, ended) =>
        assertEquals(
          replies,
          Vector(Message.ReplyHasTx(true), Message.ReplyHasTx(true), Message.ReplyHasTx(false))
        )
        assertEquals(
          ended,
          Left(
            NetworkError.Decode(Protocols.LocalTxMonitor, ProtocolError.UndecodableTxId(refusal))
          )
        )
      )
    }.void
  }

  test(
    "on the wire, a prefix of an id the decoder fails on ends the connection before the rest arrives"
  ) {
    val (t1, id1) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    // an era past the last, an envelope of three, Byron's fifth constructor: the id has not ended
    val prefixes = Vector(
      "82078208" -> GenTxId.Refusal.UnknownEra(8),
      "820783" -> GenTxId.Refusal.EraEnvelope,
      "820782008204" -> GenTxId.Refusal.UnknownByronTag(4)
    )
    prefixes.traverse { (prefix, refusal) =>
      refusedOnTheWire(snap, Vector(tagged(6, id1)), hex(prefix)).map((replies, ended) =>
        assertEquals(replies, Vector(Message.ReplyHasTx(true)), prefix)
        assertEquals(
          ended,
          Left(
            NetworkError.Decode(Protocols.LocalTxMonitor, ProtocolError.UndecodableTxId(refusal))
          ),
          prefix
        )
      )
    }.void
  }

  test("on the wire, a prefix of an id the decoder reads waits for the rest and is answered") {
    val (t1, id1) = pay(1)
    val snap = LocalMonitor.snapshot(held(t1))
    // the era-6 envelope alone, then the hash's head and half the hash, then the rest
    val whole = hex("8207") ++ tagged(6, id1)
    val parts = Vector(whole.slice(0, 4), whole.slice(4, 22), whole.slice(22, whole.size))
    onTheWire(snap) { (ch, _) =>
      parts.traverse_(part => ch.send(part) *> ch.flush) *> receive(ch, State.Busy(Kind.HasTx))
    }.map(reply => assertEquals(reply, Message.ReplyHasTx(true)))
  }

  test(
    "a transaction counts for its ledger size plus 4 bytes, and the sizes are those of the snapshot"
  ) {
    val (t1, _) = pay(1)
    val (t2, _) = pay(2)
    val snap = LocalMonitor.snapshot(held(t1, t2))
    // the ledger's `sizeTxF` leaves out the one byte of the is_valid flag (devnet: 200 of 201 bytes)
    val (s1, s2) = (t1.size - 1L, t2.size - 1L)
    assertEquals(snap.txs.map(_.measure.bytes), Vector(s1 + 4, s2 + 4))
    assertEquals(snap.sizes.sizeInBytes, s1 + s2 + 8L)
    assertEquals(snap.sizes.numberOfTxs, 2L)
    assertEquals(snap.txs.map(_.measure.exUnitsMemory), Vector(BigInt(0), BigInt(0)))
  }

  test(
    "the capacity is a whole number of block units: 2 by default, ceil(bytes / unit) otherwise"
  ) {
    val params = ledger(1).params
    val unit = params.maxBlockBodySize.toLong - 1024
    assertEquals(unit, 64512L)
    val one = Capacity.blockUnit(params)
    assertEquals(one.refScriptsBytes, 1048576L)
    assertEquals(Capacity.of(params, None).bytes, 2 * unit)
    assertEquals(Capacity.of(params, Some(word32(2 * unit))).bytes, 2 * unit)
    assertEquals(Capacity.of(params, Some(word32(2 * unit - 1))).bytes, 2 * unit)
    assertEquals(Capacity.of(params, Some(word32(2 * unit + 1))).bytes, 3 * unit)
    assertEquals(Capacity.of(params, Some(word32(1))).bytes, unit)
    assertEquals(Capacity.of(params, Some(word32(0))).bytes, unit)
    assertEquals(Capacity.of(params, Some(word32(2 * unit))).refScriptsBytes, 2L * 1048576)
    assertEquals(LocalMonitor.snapshot(pool()).sizes.capacityInBytes, 2 * unit)
    assertEquals(LocalMonitor.snapshot(pool(Some(1))).sizes.capacityInBytes, unit)
  }

  property("capacity is monotone in the byte capacity and never below one unit") {
    forAll(Gen.choose(0L, 5000000L), Gen.choose(0L, 5000000L)) { (a, b) =>
      val params = ledger(1).params
      val (lo, hi) = (a.min(b), a.max(b))
      val cl = Capacity.of(params, Some(word32(lo)))
      val ch = Capacity.of(params, Some(word32(hi)))
      cl.bytes <= ch.bytes && cl.bytes >= Capacity.blockUnit(params).bytes &&
      ch.bytes >= hi
    }
  }

  test("GetMeasures counts the transactions NextTx has not handed out, GetSizes all of them") {
    val (t1, _) = pay(1)
    val (t2, _) = pay(2)
    val snap = LocalMonitor.snapshot(held(t1, t2))
    val all = LocalTxMonitorServer.measures(snap.txs, snap.capacity)
    assertEquals(all.txCount, 2L)
    assertEquals(all.byName.keys.toList, LocalTxMonitorServer.MeasureNames)
    assertEquals(all.byName("transaction_bytes").size, BigInt(t1.size - 1 + t2.size - 1 + 8))
    val rest = LocalTxMonitorServer.measures(snap.txs.drop(1), snap.capacity)
    assertEquals(rest.txCount, 1L)
    assertEquals(rest.byName("transaction_bytes").size, BigInt(t2.size - 1 + 4))
    assertEquals(rest.byName("transaction_bytes").capacity, BigInt(snap.capacity.bytes))
  }

  test("a client awaiting a new snapshot is woken by a transaction and by a new tip") {
    val (t1, id1) = pay(1)
    Settled { settle =>
      for
        mempool <- Mempool
          .create[IO](Right(ledger(4)), 1000, env, None, MempoolEvents.none[IO])
        source = LocalMonitor.source(mempool)
        first <- source.acquire
        waiting <- source.awaitChange(first).start
        // the client waits for the pool to change
        _ <- settle
        _ <- mempool.add(t1, Source.Local)
        second <- waiting.joinWithNever
        again <- source.awaitChange(second).start
        _ <- settle
        _ <- mempool.sync(Right(ledger(4)), 1001)
        third <- again.joinWithNever
      yield
        assertEquals(first.txs.size, 0)
        assertEquals(second.txs.size, 1)
        assertEquals(second.has(LocalMonitor.wrapId(Era.Conway, id1)), Right(true))
        assertEquals(second.slot, BigInt(1001))
        // the transaction still applies at the new tip, only the slot moved
        assertEquals(third.slot, BigInt(1002))
        assertEquals(third.txs.size, 1)
    }
  }

  test("awaiting a snapshot the pool already differs from returns at once") {
    val (t1, _) = pay(1)
    for
      mempool <- Mempool
        .create[IO](Right(ledger(4)), 1000, env, None, MempoolEvents.none[IO])
      source = LocalMonitor.source(mempool)
      stale <- source.acquire
      _ <- mempool.add(t1, Source.Local)
      now <- source.awaitChange(stale).timeout(2.seconds)
    yield assertEquals(now.txs.size, 1)
  }

  private val allShelleyBased: Vector[Era] = Vector(
    Era.Shelley,
    Era.Allegra,
    Era.Mary,
    Era.Alonzo,
    Era.Babbage,
    Era.Conway,
    Era.Dijkstra
  )

  private def paymentIn(era: Era, i: Int = 1): (Bytes, Bytes) =
    val body = Bytes(
      head(5, 4) ++
        Vector(0x00.toByte) ++ head(4, 1) ++ head(4, 2) ++ bstr(txIn(i).id) ++ head(0, 0) ++
        Vector(0x01.toByte) ++ head(4, 1) ++ head(4, 2) ++ bstr(bob.address().raw) ++
        head(0, 99 * ada) ++
        Vector(0x02.toByte) ++ head(0, ada) ++
        Vector(0x03.toByte) ++ head(0, 100000)
    )
    val id = Blake2b.hash256.hash(body)
    val witnesses = Bytes(
      head(5, 1) ++ Vector(0x00.toByte) ++ head(4, 1) ++ head(4, 2) ++ bstr(alice.vkey) ++
        bstr(alice.sign(id))
    )
    val parts = Block.Transaction(body, witnesses, None, true)
    (EraInjection.envelope(parts, era), parts.id)

  private def earlierLedger[E <: EraTag](era: LedgerMempoolEra[E], major: Int)(using
      ShelleyBasedEra[E]
  ): EarlierPoolLedger[E] =
    EarlierPools.ledger(
      era,
      NativeRules.stateIn[E](
        major,
        (1 to 2).toVector.map(i => txIn(i) -> out(alice.address(), 100 * ada))
      )
    )

  import DijkstraRelayCapture.{
    dijkstraChain,
    dijkstraSetup,
    dijkstraSubmitted,
    dijkstraTip,
    dijkstraTxId,
    firstDijkstraPoolTip,
    paymentBlock
  }

  private lazy val dijkstraStates: IO[Vector[MirrorState]] =
    val rules = new MirrorRules[IO](
      dijkstraSetup.praos,
      dijkstraSetup.globals,
      dijkstraSetup.byronRules,
      dijkstraSetup.handOver,
      dijkstraSetup.byronHistory,
      PlutusBackend.default
    )
    dijkstraChain.foldLeftM(Vector(dijkstraSetup.mirrorStart)) { case (acc, (hdr, raw)) =>
      Handle
        .allow[NodeError](rules(acc.last, hdr, raw).map(acc :+ _))
        .rescue(e => IO(fail(e.message)))
    }
  private def dijkstraEnvOf(state: MirrorState, tip: BlockRef): MempoolEnv =
    MempoolEnv(
      dijkstraSetup.globals,
      dijkstraSetup.praos.geometry,
      PlutusBackend.default.evaluator,
      PlutusBackend.default.decoder,
      clock = Some(era => dijkstraSetup.txClock.at(state, era, tip.slot + 1))
    )

  private def dijkstraLedgerAt(state: MirrorState, tip: BlockRef): PoolLedger =
    val tr = dijkstraSetup.praos.forks.transition(dijkstraSetup.praos.geometry.k)
    PoolLedger.at(state, Some(tip), dijkstraEnvOf(state, tip), tr) match
      case Right(Right(l)) => l
      case other           => fail(s"unexpected pool ledger: $other")

  /** What `NextTx` lists a transaction of `era` submitted as `raw` in: its submission form up to
    * Conway; from Dijkstra its block form (rc-2026w51, `Shelley/Eras.hs:298-300, 312-314`,
    * ouroboros-consensus ee9649b0), the parts of its mempool form `[body, wits, aux / null]` under
    * a list head of four and the flag `true` after them.
    */
  private def listed(era: Era, raw: Bytes): Bytes = era match
    case Era.Dijkstra =>
      assertEquals(raw.take(1), Bytes(Vector(0x83.toByte)))
      LocalMonitor.wrapTx(
        era,
        Bytes(Vector(0x84.toByte)) ++ raw.drop(1) ++ Bytes(Vector(0xf5.toByte))
      )
    case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage | Era.Conway =>
      LocalMonitor.wrapTx(era, raw)

  private final case class EraFixture(
      era: Era,
      poolLedger: PoolLedger,
      tipSlot: BigInt,
      poolEnv: MempoolEnv,
      raw: Bytes,
      txId: Bytes,
      expectedLedgerSize: Long
  )

  private def fixtureFor(era: Era, states: Vector[MirrorState]): EraFixture = era match
    case Era.Shelley =>
      val (raw, id) = paymentIn(Era.Shelley)
      EraFixture(
        Era.Shelley,
        earlierLedger[Shelley](LedgerMempoolEra.SShelley, 2),
        1000,
        env,
        raw,
        id,
        raw.size.toLong
      )
    case Era.Allegra =>
      val (raw, id) = paymentIn(Era.Allegra)
      EraFixture(
        Era.Allegra,
        earlierLedger[Allegra](LedgerMempoolEra.SAllegra, 3),
        1000,
        env,
        raw,
        id,
        raw.size.toLong
      )
    case Era.Mary =>
      val (raw, id) = paymentIn(Era.Mary)
      EraFixture(
        Era.Mary,
        earlierLedger[Mary](LedgerMempoolEra.SMary, 4),
        1000,
        env,
        raw,
        id,
        raw.size.toLong
      )
    case Era.Alonzo =>
      val (raw, id) = paymentIn(Era.Alonzo)
      EraFixture(
        Era.Alonzo,
        earlierLedger[Alonzo](LedgerMempoolEra.SAlonzo, 5),
        1000,
        env,
        raw,
        id,
        raw.size.toLong - 1L
      )
    case Era.Babbage =>
      val (raw, id) = paymentIn(Era.Babbage)
      EraFixture(
        Era.Babbage,
        earlierLedger[Babbage](LedgerMempoolEra.SBabbage, 7),
        1000,
        env,
        raw,
        id,
        raw.size.toLong - 1L
      )
    case Era.Conway =>
      val (raw, id) = pay(1)
      EraFixture(
        Era.Conway,
        ledger(4),
        1000,
        env,
        raw,
        id,
        raw.size.toLong - 1L
      )
    case Era.Dijkstra =>
      val tip = dijkstraTip(paymentBlock - 1)
      EraFixture(
        Era.Dijkstra,
        dijkstraLedgerAt(states(paymentBlock), tip),
        tip.slot,
        dijkstraEnvOf(states(paymentBlock), tip),
        dijkstraSubmitted,
        dijkstraTxId,
        dijkstraSubmitted.size.toLong
      )
    case Era.Byron => fail("Byron is not a Shelley-based era")

  test(
    "LocalMonitor snapshot, wire NextTx/HasTx/GetSizes/GetMeasures across every Shelley-based era"
  ) {
    dijkstraStates.flatMap { states =>
      allShelleyBased.traverse_ { era =>
        val f = fixtureFor(era, states)
        val absent = Bytes(Vector.fill(32)(0x55.toByte))
        for
          mempool <- Mempool
            .create[IO](Right(f.poolLedger), f.tipSlot, f.poolEnv, None, MempoolEvents.none[IO])
          added <- mempool.add(f.raw, Source.Local)
          _ = assertEquals(added, Right(f.txId), s"$era Mempool.add")
          snap <- LocalMonitor.source(mempool).acquire
          _ = assertEquals(snap.slot, f.tipSlot + 1, s"$era slot")
          _ = assertEquals(snap.txs.map(_.tx), Vector(listed(era, f.raw)), s"$era tx")
          _ = allShelleyBased.foreach { tagEra =>
            assertEquals(
              snap.has(LocalMonitor.wrapId(tagEra, f.txId)),
              Right(true),
              s"$era has under $tagEra"
            )
            assertEquals(
              snap.has(LocalMonitor.wrapId(tagEra, absent)),
              Right(false),
              s"$era absent under $tagEra"
            )
          }
          _ = (0 to 3).foreach(c =>
            assertEquals(snap.has(byron(c, f.txId)), Right(true), s"$era Byron $c")
          )
          wireResult <- onTheWire(snap) { (ch, _) =>
            for
              _ <- send(ch, State.Acquired, Message.GetSizes)
              sizes <- receive(ch, State.Busy(Kind.GetSizes))
              _ <- send(ch, State.Acquired, Message.GetMeasures)
              measuresBefore <- receive(ch, State.Busy(Kind.GetMeasures))
              _ <- send(ch, State.Acquired, Message.NextTx)
              firstTx <- receive(ch, State.Busy(Kind.NextTx))
              _ <- send(ch, State.Acquired, Message.NextTx)
              emptyTx <- receive(ch, State.Busy(Kind.NextTx))
              _ <- send(ch, State.Acquired, Message.GetMeasures)
              measuresAfter <- receive(ch, State.Busy(Kind.GetMeasures))
              hasTags <- allShelleyBased.traverse(tagEra =>
                send(ch, State.Acquired, Message.HasTx(LocalMonitor.wrapId(tagEra, f.txId))) *>
                  receive(ch, State.Busy(Kind.HasTx))
              )
              _ <- send(ch, State.Acquired, Message.HasTx(LocalMonitor.wrapId(era, absent)))
              hasAbsent <- receive(ch, State.Busy(Kind.HasTx))
              _ <- send(ch, State.Acquired, Message.Release)
              _ <- send(ch, State.Idle, Message.Done)
            yield (sizes, measuresBefore, firstTx, emptyTx, measuresAfter, hasTags, hasAbsent)
          }
        yield
          val (sizes, measuresBefore, firstTx, emptyTx, measuresAfter, hasTags, hasAbsent) =
            wireResult
          assertEquals(
            sizes,
            Message.ReplyGetSizes(
              LocalTxMonitor.Sizes(snap.capacity.bytes, f.expectedLedgerSize + 4L, 1L)
            ),
            s"$era GetSizes"
          )
          measuresBefore match
            case Message.ReplyGetMeasures(m) =>
              assertEquals(m.txCount, 1L, s"$era txCount")
              assertEquals(m.byName.keys.toList, LocalTxMonitorServer.MeasureNames)
              assertEquals(
                m.byName("transaction_bytes"),
                LocalTxMonitor.Measure(
                  BigInt(f.expectedLedgerSize + 4L),
                  BigInt(snap.capacity.bytes)
                )
              )
              era match
                case Era.Shelley | Era.Allegra | Era.Mary =>
                  assertEquals(m.byName("ex_units_memory").capacity, BigInt(0))
                  assertEquals(m.byName("ex_units_steps").capacity, BigInt(0))
                  assertEquals(m.byName("reference_scripts_bytes").capacity, BigInt(0))
                case Era.Alonzo | Era.Babbage =>
                  assert(m.byName("ex_units_memory").capacity > 0)
                  assert(m.byName("ex_units_steps").capacity > 0)
                  assertEquals(m.byName("reference_scripts_bytes").capacity, BigInt(0))
                case Era.Conway | Era.Dijkstra | Era.Byron =>
                  assert(m.byName("ex_units_memory").capacity > 0)
                  assert(m.byName("ex_units_steps").capacity > 0)
                  assert(m.byName("reference_scripts_bytes").capacity > 0)
            case other => fail(s"$era unexpected GetMeasures: $other")
          assertEquals(firstTx, Message.ReplyNextTx(Some(listed(era, f.raw))))
          assertEquals(emptyTx, Message.ReplyNextTx(None))
          measuresAfter match
            case Message.ReplyGetMeasures(m) => assertEquals(m.txCount, 0L)
            case other => fail(s"$era unexpected GetMeasures after NextTx: $other")
          assertEquals(hasTags, Vector.fill(allShelleyBased.size)(Message.ReplyHasTx(true)))
          assertEquals(hasAbsent, Message.ReplyHasTx(false))
      }
    }
  }

  test(
    "AwaitAcquire across hard-fork era transitions re-tags NextTx, updates measures, and keeps HasTx"
  ) {
    val magic = 42L
    def runTransition(
        from: Era,
        to: Era,
        startLedger: PoolLedger,
        nextLedger: PoolLedger,
        startSlot: BigInt,
        nextSlot: BigInt,
        poolEnv: MempoolEnv,
        raw: Bytes,
        expectedId: Bytes,
        expectedNextRaw: Bytes
    ): IO[Unit] =
      Settled { settle =>
        for
          mempool <- Mempool
            .create[IO](Right(startLedger), startSlot, poolEnv, None, MempoolEvents.none[IO])
          added <- mempool.add(raw, Source.Local)
          _ = assertEquals(added, Right(expectedId), s"$from->$to add")
          source = LocalMonitor.source(mempool)
          out <- Resource
            .eval(Bearer.inMemory[IO]())
            .flatMap { (clientEnd, serverEnd) =>
              Handle
                .allow[NetworkError](
                  NodeToClientServer
                    .accept(
                      serverEnd,
                      magic,
                      _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
                      GenTx.reader,
                      txMonitor = Some(source)
                    )
                    .void
                )
                .rescue(_ => IO.unit)
                .background
                .as(clientEnd)
            }
            .use { clientEnd =>
              Handle
                .allow[NetworkError] {
                  Mux.resource(clientEnd, Set(0, 9), Mux.Config()).use { mux =>
                    for
                      hs <- mux.channel(0)
                      _ <- HandshakeClient.run(
                        hs,
                        Vector(23 -> Handshake.Data(magic)),
                        suite = Handshake.Suite.NodeToClient
                      )
                      ch <- mux.channel(9)
                      _ <- send(ch, State.Idle, Message.Acquire)
                      a1 <- receive(ch, State.Acquiring)
                      _ <- send(ch, State.Acquired, Message.GetMeasures)
                      mBefore <- receive(ch, State.Busy(Kind.GetMeasures))
                      _ <- send(ch, State.Acquired, Message.NextTx)
                      txBefore <- receive(ch, State.Busy(Kind.NextTx))
                      _ <- send(ch, State.Acquired, Message.AwaitAcquire)
                      a2 <- Resource
                        .make(
                          Handle
                            .allow[NetworkError](receive(ch, State.Acquiring).map(Right(_)))
                            .rescue(e => IO.pure(Left(e)))
                            .start
                        )(_.cancel)
                        .use { waiting =>
                          for
                            _ <- settle
                            dropped <- mempool.sync(Right(nextLedger), nextSlot)
                            _ = assertEquals(dropped, Vector.empty, s"$from->$to sync dropped")
                            res <- waiting.joinWithNever.flatMap(
                              _.fold(e => IO.raiseError(RuntimeException(e.message)), IO.pure)
                            )
                          yield res
                        }
                      _ <- send(ch, State.Acquired, Message.NextTx)
                      txAfter <- receive(ch, State.Busy(Kind.NextTx))
                      _ <- send(
                        ch,
                        State.Acquired,
                        Message.HasTx(LocalMonitor.wrapId(from, expectedId))
                      )
                      hasFrom <- receive(ch, State.Busy(Kind.HasTx))
                      _ <- send(
                        ch,
                        State.Acquired,
                        Message.HasTx(LocalMonitor.wrapId(to, expectedId))
                      )
                      hasTo <- receive(ch, State.Busy(Kind.HasTx))
                      _ <- send(ch, State.Acquired, Message.GetMeasures)
                      mAfter <- receive(ch, State.Busy(Kind.GetMeasures))
                      _ <- send(ch, State.Acquired, Message.GetSizes)
                      sizesAfter <- receive(ch, State.Busy(Kind.GetSizes))
                      _ <- send(ch, State.Acquired, Message.Release)
                      _ <- send(ch, State.Idle, Message.Done)
                    yield (a1, txBefore, mBefore, a2, txAfter, hasFrom, hasTo, mAfter, sizesAfter)
                  }
                }
                .rescue(e => IO.raiseError(RuntimeException(e.message)))
            }
        yield
          val (a1, txBefore, mBefore, a2, txAfter, hasFrom, hasTo, mAfter, sizesAfter) = out
          assertEquals(a1, Message.Acquired(startSlot + 1))
          assertEquals(txBefore, Message.ReplyNextTx(Some(LocalMonitor.wrapTx(from, raw))))
          mBefore match
            case Message.ReplyGetMeasures(m) => assertEquals(m.txCount, 1L)
            case other                       => fail(s"unexpected $other")
          assertEquals(a2, Message.Acquired(nextSlot + 1))
          assertEquals(
            txAfter,
            Message.ReplyNextTx(Some(LocalMonitor.wrapTx(to, expectedNextRaw)))
          )
          assertEquals(hasFrom, Message.ReplyHasTx(true))
          assertEquals(hasTo, Message.ReplyHasTx(true))
          mAfter match
            case Message.ReplyGetMeasures(m) =>
              assertEquals(m.txCount, 0L)
              to match
                case Era.Conway | Era.Dijkstra =>
                  assert(m.byName("reference_scripts_bytes").capacity > 0)
                case _ => ()
            case other => fail(s"unexpected $other")
          sizesAfter match
            case Message.ReplyGetSizes(s) => assertEquals(s.numberOfTxs, 1L)
            case other                    => fail(s"unexpected $other")
      }

    val (shelleyRaw, shelleyId) = paymentIn(Era.Shelley)
    val (babbageRaw, babbageId) = paymentIn(Era.Babbage)
    for
      _ <- runTransition(
        Era.Shelley,
        Era.Allegra,
        earlierLedger[Shelley](LedgerMempoolEra.SShelley, 2),
        earlierLedger[Allegra](LedgerMempoolEra.SAllegra, 3),
        1000,
        1001,
        env,
        shelleyRaw,
        shelleyId,
        shelleyRaw
      )
      _ <- runTransition(
        Era.Babbage,
        Era.Conway,
        earlierLedger[Babbage](LedgerMempoolEra.SBabbage, 7),
        ledger(4),
        1000,
        1001,
        env,
        babbageRaw,
        babbageId,
        babbageRaw
      )
      states <- dijkstraStates
      crossing = firstDijkstraPoolTip
      beforeTip = dijkstraTip(crossing - 1)
      crossingTip = dijkstraTip(crossing)
      conwayBeforeFork = dijkstraLedgerAt(states(crossing), beforeTip)
      dijkstraAtCrossing = dijkstraLedgerAt(states(crossing + 1), crossingTip)
      _ = assertEquals(conwayBeforeFork.era, Era.Conway)
      _ = assertEquals(dijkstraAtCrossing.era, Era.Dijkstra)
      mempool <- Mempool.create[IO](
        Right(conwayBeforeFork),
        beforeTip.slot,
        dijkstraEnvOf(states(crossing), beforeTip),
        None,
        MempoolEvents.none[IO]
      )
      source = LocalMonitor.source(mempool)
      _ <- Settled { settle =>
        Resource
          .eval(Bearer.inMemory[IO]())
          .flatMap { (clientEnd, serverEnd) =>
            Handle
              .allow[NetworkError](
                NodeToClientServer
                  .accept(
                    serverEnd,
                    magic,
                    _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
                    GenTx.reader,
                    txMonitor = Some(source)
                  )
                  .void
              )
              .rescue(_ => IO.unit)
              .background
              .as(clientEnd)
          }
          .use { clientEnd =>
            Handle
              .allow[NetworkError] {
                Mux.resource(clientEnd, Set(0, 9), Mux.Config()).use { mux =>
                  for
                    hs <- mux.channel(0)
                    _ <- HandshakeClient.run(
                      hs,
                      Vector(23 -> Handshake.Data(magic)),
                      suite = Handshake.Suite.NodeToClient
                    )
                    ch <- mux.channel(9)
                    _ <- send(ch, State.Idle, Message.Acquire)
                    a1 <- receive(ch, State.Acquiring)
                    _ <- send(ch, State.Acquired, Message.NextTx)
                    txBefore <- receive(ch, State.Busy(Kind.NextTx))
                    _ <- send(ch, State.Acquired, Message.AwaitAcquire)
                    a2 <- Resource
                      .make(
                        Handle
                          .allow[NetworkError](receive(ch, State.Acquiring).map(Right(_)))
                          .rescue(e => IO.pure(Left(e)))
                          .start
                      )(_.cancel)
                      .use { waiting =>
                        for
                          _ <- settle
                          _ <- mempool.sync(Right(dijkstraAtCrossing), crossingTip.slot)
                          res <- waiting.joinWithNever.flatMap(
                            _.fold(e => IO.raiseError(RuntimeException(e.message)), IO.pure)
                          )
                        yield res
                      }
                    _ <- send(ch, State.Acquired, Message.NextTx)
                    txAtCross <- receive(ch, State.Busy(Kind.NextTx))
                    _ <- send(ch, State.Acquired, Message.AwaitAcquire)
                    a3 <- Resource
                      .make(
                        Handle
                          .allow[NetworkError](receive(ch, State.Acquiring).map(Right(_)))
                          .rescue(e => IO.pure(Left(e)))
                          .start
                      )(_.cancel)
                      .use { waiting2 =>
                        for
                          _ <- settle
                          _ <- mempool.add(dijkstraSubmitted, Source.Local)
                          res <- waiting2.joinWithNever.flatMap(
                            _.fold(e => IO.raiseError(RuntimeException(e.message)), IO.pure)
                          )
                        yield res
                      }
                    _ <- send(ch, State.Acquired, Message.NextTx)
                    txAfter <- receive(ch, State.Busy(Kind.NextTx))
                    _ <- send(
                      ch,
                      State.Acquired,
                      Message.HasTx(LocalMonitor.wrapId(Era.Conway, dijkstraTxId))
                    )
                    hasConway <- receive(ch, State.Busy(Kind.HasTx))
                    _ <- send(
                      ch,
                      State.Acquired,
                      Message.HasTx(LocalMonitor.wrapId(Era.Dijkstra, dijkstraTxId))
                    )
                    hasDijkstra <- receive(ch, State.Busy(Kind.HasTx))
                    _ <- send(ch, State.Acquired, Message.GetSizes)
                    sizesAfter <- receive(ch, State.Busy(Kind.GetSizes))
                    _ <- send(ch, State.Acquired, Message.Release)
                    _ <- send(ch, State.Idle, Message.Done)
                  yield (
                    a1,
                    txBefore,
                    a2,
                    txAtCross,
                    a3,
                    txAfter,
                    hasConway,
                    hasDijkstra,
                    sizesAfter
                  )
                }
              }
              .rescue(e => IO.raiseError(RuntimeException(e.message)))
          }
          .map { (a1, txBefore, a2, txAtCross, a3, txAfter, hasConway, hasDijkstra, sizesAfter) =>
            assertEquals(a1, Message.Acquired(beforeTip.slot + 1))
            assertEquals(txBefore, Message.ReplyNextTx(None))
            assertEquals(a2, Message.Acquired(crossingTip.slot + 1))
            assertEquals(txAtCross, Message.ReplyNextTx(None))
            assertEquals(a3, Message.Acquired(crossingTip.slot + 1))
            assertEquals(
              txAfter,
              Message.ReplyNextTx(Some(listed(Era.Dijkstra, dijkstraSubmitted)))
            )
            assertEquals(hasConway, Message.ReplyHasTx(true))
            assertEquals(hasDijkstra, Message.ReplyHasTx(true))
            assertEquals(
              sizesAfter,
              Message.ReplyGetSizes(
                LocalTxMonitor.Sizes(
                  Capacity.of(dijkstraAtCrossing, None).bytes,
                  dijkstraSubmitted.size.toLong + 4L,
                  1L
                )
              )
            )
          }
      }
    yield ()
  }

  test(
    "AwaitAcquire wakes on same-slot remove and readmission of the same hash via ticket change"
  ) {
    val magic = 42L
    val (raw, id) = pay(1)
    for
      mempool <- Mempool.create[IO](Right(ledger(4)), 1000, env, None, MempoolEvents.none[IO])
      _ <- mempool.add(raw, Source.Local).map(r => assertEquals(r, Right(id)))
      snap1 <- mempool.snapshot
      _ = assertEquals(snap1.entries.map(_.ticket), Vector(1L))
      source = LocalMonitor.source(mempool)
      out <- Resource
        .eval(Bearer.inMemory[IO]())
        .flatMap { (clientEnd, serverEnd) =>
          Handle
            .allow[NetworkError](
              NodeToClientServer
                .accept(
                  serverEnd,
                  magic,
                  _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
                  GenTx.reader,
                  txMonitor = Some(source)
                )
                .void
            )
            .rescue(_ => IO.unit)
            .background
            .as(clientEnd)
        }
        .use { clientEnd =>
          Handle
            .allow[NetworkError] {
              Mux.resource(clientEnd, Set(0, 9), Mux.Config()).use { mux =>
                for
                  hs <- mux.channel(0)
                  _ <- HandshakeClient.run(
                    hs,
                    Vector(23 -> Handshake.Data(magic)),
                    suite = Handshake.Suite.NodeToClient
                  )
                  ch <- mux.channel(9)
                  _ <- send(ch, State.Idle, Message.Acquire)
                  a1 <- receive(ch, State.Acquiring)
                  _ <- send(ch, State.Acquired, Message.NextTx)
                  tx1 <- receive(ch, State.Busy(Kind.NextTx))
                  // Remove and readmit the same transaction at the same slot: only its ticket advances.
                  _ <- mempool.removeTxsEvenIfValid(Set(id))
                  _ <- mempool.add(raw, Source.Local).map(r => assertEquals(r, Right(id)))
                  snap2 <- mempool.snapshot
                  _ = assertEquals(snap2.entries.map(_.ticket), Vector(2L))
                  _ <- send(ch, State.Acquired, Message.AwaitAcquire)
                  a2 <- receive(ch, State.Acquiring).timeout(2.seconds)
                  _ <- send(ch, State.Acquired, Message.NextTx)
                  tx2 <- receive(ch, State.Busy(Kind.NextTx))
                  _ <- send(ch, State.Acquired, Message.Release)
                  _ <- send(ch, State.Idle, Message.Done)
                yield (a1, tx1, a2, tx2)
              }
            }
            .rescue(e => IO.raiseError(RuntimeException(e.message)))
        }
    yield
      val (a1, tx1, a2, tx2) = out
      assertEquals(a1, Message.Acquired(BigInt(1001)))
      assertEquals(tx1, Message.ReplyNextTx(Some(LocalMonitor.wrapTx(Era.Conway, raw))))
      assertEquals(a2, Message.Acquired(BigInt(1001)))
      assertEquals(tx2, Message.ReplyNextTx(Some(LocalMonitor.wrapTx(Era.Conway, raw))))
  }
