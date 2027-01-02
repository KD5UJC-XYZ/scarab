// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.*

/** The Leios committee a mark snapshot memoizes and its rotation into the set position, against the
  * native `mkMarkSnapShot` and `mkSetSnapShot` of the Leios testnet's build
  * (`fixtures/reference/leios-committee-w49`). Every acceptance verdict and every accepted byte is
  * compared; no case is excluded.
  */
class LeiosCommitteeReferenceSuite extends FunSuite:
  private given ProtVer = ProtVer(Word64.fromUnsigned(12), Word64.zero)

  private def hex(value: String): Bytes =
    Bytes.fromHex(value).fold(e => fail(e.toString), identity)

  private val rows = Files
    .readString(Path.of("fixtures/reference/leios-committee-w49/cases.jsonl"))
    .linesIterator
    .filter(_.nonEmpty)
    .map(line => parse(line).fold(e => fail(e.toString), identity).hcursor)
    .toVector

  test("the corpus is present") {
    assert(rows.nonEmpty)
  }

  /** The case kind of a corpus row: absent for a committee case. */
  private def kind(row: io.circe.HCursor): Option[String] = row.get[String]("kind").toOption

  private def number(row: io.circe.ACursor, name: String): BigInt =
    row.get[BigInt](name).fold(e => fail(e.toString), identity)

  rows.filter(kind(_).isEmpty).foreach { row =>
    def field(name: String): String = row.get[String](name).fold(e => fail(e.toString), identity)
    val name = field("name")
    test(s"$name agrees with the native committee and set snapshot") {
      val codecs = LeiosStateCodecs
      val decoded = codecs.snapShots.decodeBytes(hex(field("cbor")), HaskellState.limits)
      val reference = row.downField("reference")
      val accepted = reference.get[Boolean]("accepted").fold(e => fail(e.toString), identity)
      assertEquals(decoded.isRight, accepted, s"native result: ${reference.focus}")
      decoded.foreach { snapshots =>
        val layout = snapshots.layout match
          case l: SnapShots.Layout.Leios => l
          case other                     => fail(s"not the Leios layout: $other")
        val committee = LeiosCommitteeSelection
          .ofMark(snapshots.mark, layout)
          .fold(e => fail(s"no committee: $e"), identity)
        assertEquals(codecs.leiosCommittee.check(committee), None)
        val committeeBytes = codecs.leiosCommittee.encodeUnchecked(committee)
        def expected(name: String): String =
          reference.get[String](name).fold(e => fail(e.toString), identity)
        assertEquals(committeeBytes.hex, expected("committee"))
        // `SetSnapShot` (9df9f98c `State/SnapShots.hs:485-493`): `[snapshot, committee]`.
        val set = "82" + codecs.snapShot.encodeUnchecked(snapshots.mark).hex + committeeBytes.hex
        assertEquals(set, expected("set"))
      }
    }
  }

  rows.filter(kind(_).contains("rotate")).foreach { row =>
    def field(name: String): String = row.get[String](name).fold(e => fail(e.toString), identity)
    test(s"${field("name")} agrees with the native SNAP rotation") {
      val codecs = LeiosStateCodecs
      def right[E, A](result: Either[E, A]): A = result.fold(e => fail(e.toString), identity)
      val old = right(codecs.snapShots.decodeBytes(hex(field("cbor")), HaskellState.limits))
      val mark = right(codecs.snapShot.decodeBytes(hex(field("mark")), HaskellState.limits))
      val layout = old.layout match
        case l: SnapShots.Layout.Leios => l
        case other                     => fail(s"not the Leios layout: $other")
      val rotated = LeiosCommitteeSelection.rotate(
        old,
        layout,
        mark,
        right(EpochNo.fromBigInt(number(row, "epoch"))),
        right(LeiosCommitteeSize.fromBigInt(number(row, "size"))),
        right(EpochInterval.fromBigInt(number(row, "age"))),
        Coin(number(row, "fee"))
      )
      val reference = row.downField("reference")
      assertEquals(reference.get[Boolean]("accepted"), Right(true), s"native: ${reference.focus}")
      val expected = reference.get[String]("snapshots").fold(e => fail(e.toString), identity)
      assertEquals(rotated.map(codecs.snapShots.encodeUnchecked(_).hex), Right(expected))
    }
  }

  rows.filter(kind(_).contains("kesAge")).foreach { row =>
    // the corpus's numbers are 64-bit unsigned words; `toLong` keeps their bits
    def word(name: String): Word64 = Word64.fromUnsigned(number(row, name).toLong)
    test(s"${row.get[String]("name").getOrElse("")} agrees with the native maxKeyAgeEpochs") {
      val epochSize = NonZero.from(word("epochSize")).fold(e => fail(e.toString), identity)
      val age = EpochInterval.ofKes(word("maxKesEvolutions"), word("slotsPerKesPeriod"), epochSize)
      assertEquals(BigInt(age.toLong), number(row.downField("reference"), "maxKeyAge"))
    }
  }

  // States the reference cannot hold: Scarab gives a typed defect for each, never a keyless seat.

  private def decoded(name: String): (SnapShots, SnapShots.Layout.Leios) =
    val row = rows
      .find(_.get[String]("name") == Right(name))
      .getOrElse(fail(s"missing native case $name"))
    val raw = hex(row.get[String]("cbor").fold(e => fail(e.toString), identity))
    val snapshots = LeiosStateCodecs.snapShots
      .decodeBytes(raw, HaskellState.limits)
      .fold(e => fail(e.render), identity)
    snapshots.layout match
      case l: SnapShots.Layout.Leios => (snapshots, l)
      case other                     => fail(s"not the Leios layout: $other")

  private def withKeys(
      s: SnapShots,
      key: (KeyHash[StakePool], PoolBlsKey) => PoolBlsKey
  ): SnapShots =
    s.copy(mark =
      s.mark.copy(pools =
        Sorted.map(s.mark.pools.iterator.map((id, p) => id -> p.copy(blsKey = key(id, p.blsKey))))
      )
    )

  private def byStake(s: SnapShots): Vector[KeyHash[StakePool]] =
    s.mark.pools.toVector.sortBy(-_._2.stake.toBigInt).map(_._1)

  test("a seated pool of the 11.1 layout is a defect, not a keyless seat") {
    val (s, layout) = decoded("keys-seated-by-stake")
    val stable = withKeys(s, (_, _) => PoolBlsKey.Node11_1)
    assertEquals(
      LeiosCommitteeSelection.ofMark(stable.mark, layout),
      Left(LeiosCommitteeError.LayoutMismatch(byStake(s).head))
    )
    assertEquals(
      LeiosCommitteeSelection.ofMark(stable.mark, layout.copy(markCommitteeSize = 0)),
      Right(LeiosCommittee.empty),
      "a size of zero inspects no pool"
    )
  }

  test("a seated key is seated as the state holds it, neither decoded nor its possession checked") {
    // `selectLeiosCommittee` seats `bksKey` straight (`State/Leios.hs:101, 116-120`,
    // cardano-ledger cf400247): the key's possession was proven at registration (ledger#6226). A
    // key no decoder admits (192 bytes of 1, off the curve) is seated as it is held
    val held = Bytes.fromArray(Array.fill[Byte](192)(1))
    val epoch = EpochNo.fromUnsigned(7L)
    val pool = LeiosGen.stakePoolSnapShot
      .pureApply(org.scalacheck.Gen.Parameters.default, org.scalacheck.rng.Seed(1573L))
      .copy(blsKey = PoolBlsKey.Leios(Some(BlsKeyState.bls(held, epoch))))
    val id = KeyHash
      .fromBytes[StakePool](Bytes.fromArray(Array.fill[Byte](28)(2)))
      .fold(e => fail(e.toString), identity)
    assertEquals(
      LeiosCommitteeSelection
        .select(
          epoch,
          EpochInterval.one,
          LeiosCommitteeSize.fromBigInt(1).fold(e => fail(e.toString), identity),
          Sorted.map(Vector(id -> pool))
        )
        .map(_.seats.map(_.verificationKey)),
      Right(Vector(Some(held)))
    )
  }

  test("a selection parameter outside its word is a defect") {
    val (s, layout) = decoded("keys-seated-by-stake")
    assertEquals(
      LeiosCommitteeSelection.ofMark(s.mark, layout.copy(markCommitteeSize = BigInt(65536))),
      Left(
        LeiosCommitteeError.OutOfRange(LeiosCommitteeError.Parameter.CommitteeSize, BigInt(65536))
      )
    )
    assertEquals(
      LeiosCommitteeSelection.ofMark(s.mark, layout.copy(markMaxKeyAge = BigInt(-1))),
      Left(LeiosCommitteeError.OutOfRange(LeiosCommitteeError.Parameter.MaxKeyAge, BigInt(-1)))
    )
  }

  test("a full-width selection over many pools runs on a small stack (ADR 0011)") {
    val (s, layout) = decoded("absent-key")
    val template = s.mark.pools.values.head
    val pools = Sorted.map((0 until 70000).iterator.map { i =>
      val id = KeyHash
        .fromBytes[StakePool](Bytes.fromArray(java.nio.ByteBuffer.allocate(28).putInt(i).array()))
        .fold(e => fail(e.toString), identity)
      id -> template.copy(stake = CompactCoin.fromUnsigned(i % 97), blsKey = PoolBlsKey.Leios(None))
    })
    val committee = onSmallStack(
      LeiosCommitteeSelection.ofMark(
        s.mark.copy(pools = pools),
        layout.copy(markCommitteeSize = 0xffff)
      )
    ).fold(e => fail(s"no committee: $e"), identity)
    assertEquals(committee.seats.size, 0xffff)
    assert(committee.seats.forall(_.verificationKey.isEmpty))
  }

  private def onSmallStack[A](body: => A): A =
    var result: Option[Either[Throwable, A]] = None
    val thread = new Thread(
      null,
      () =>
        result = Some(
          try Right(body)
          catch case t: Throwable => Left(t)
        ),
      "small",
      256 * 1024
    )
    thread.start()
    thread.join()
    result.getOrElse(fail("the thread did not finish")).fold(throw _, identity)
