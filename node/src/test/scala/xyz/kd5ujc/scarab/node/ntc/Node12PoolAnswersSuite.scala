// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.NonEmptyVector
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value}
import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras}
import xyz.kd5ujc.scarab.consensus.state.{
  EraSummary,
  MirrorClock,
  MirrorProvenance,
  Placement,
  ProtocolState
}
import xyz.kd5ujc.scarab.ledger.{PlutusStats, Utxo}
import xyz.kd5ujc.scarab.ledger.state.{
  BlsKeyState,
  Coin,
  CompactCoin,
  Dijkstra,
  EpochNo,
  IndividualPoolStake,
  KeyHash,
  LeiosCommittee,
  LeiosSeat,
  NewEpochState,
  NonZero,
  PoolDistr,
  ShelleyBasedEra,
  SnapShot,
  SlotNo,
  Sorted,
  StakePool,
  VRFVerKeyHash,
  VocabError,
  WithOrigin
}
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.read.{ChainRead, InEra, MirrorEraRead, Read}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellState,
  Node12StateCodecs,
  ReferenceLayout,
  Versions
}

/** The three replies cardano-node 12.0.0 writes in another form than the Leios build does
  * ([[Node12QueryCodecs]]): against the ledger's own Dijkstra goldens of them
  * (`libs/cardano-ledger-api/golden/dijkstra/cbor/{queryLeiosCommittee,
  * querySetSnapshotStakePoolDistr}.cbor`, cardano-ledger 48bf9494), built here from the fields
  * their JSON twins list, and asked of a session of the 12.0 build over the public Leios testnet's
  * state (`fixtures/leios/state-w49/testnet-505431`). `GetStakeDistribution2` has no golden there:
  * its entries are those of `EncCBOR IndividualPoolStake` (`State/PoolDistr.hs:86-98`).
  * [[DijkstraPoolAnswersSuite]] has the Leios build's forms.
  */
class Node12PoolAnswersSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
  private def ok[A](a: Either[VocabError, A]): A = a.fold(e => fail(e.toString), identity)
  private def pool(id: String): KeyHash[StakePool] = ok(KeyHash.fromBytes[StakePool](hex(id)))
  private def coin(n: Long): CompactCoin = CompactCoin.fromUnsigned(n)

  private val v12 = Versions.eraLow(ShelleyBasedEra.SDijkstra)

  private val a = "a646474b8f5431261506b6c273d307c7569a4eb6c96b42dd4a29520a"
  private val e = "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
  private val vrfHex = "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c"
  private val vrf = ok(VRFVerKeyHash.fromBytes(hex(vrfHex)))
  // the Dijkstra goldens' `exampleBlsKey`, uncompressed
  private val publicKey =
    "057565542eaa01ef2b910bf0eaba4d98a1e5b8b79cc425db08f8780732d0ea9bc85fc6175f272b2344bb27bc572e" +
      "bf14022e52689dcedfccf44a00e5bd1aa59db44517217d6b0f21b372169ee761938c28914ddcb9663de54db288e7" +
      "60a8e14f0f465dc9f94edd3ea43442840e4ef6aeb51d1f77e8e5c5a0fadfb46f186f4644899c7cbefd6ead2b138b" +
      "030b2914b748051cbab5d38fceb8bea84973ac08d1db5436f177dbcb11d9b7bbb39b6dc32047472f573c64be1d28" +
      "fd848716c2844f88"

  private def listOf(items: Vector[Bytes]): Bytes =
    CborOut.build { w =>
      w.array(items.size)
      items.foreach(w.raw)
    }

  private def written[A](codec: Codec[A], values: Vector[A]): String =
    listOf(values.map(v => codec.write(v).fold(e => fail(e.toString), identity))).hex

  private def distribution(
      total: Long,
      pools: (String, QueriedPoolStake)*
  ): QueriedPoolDistr =
    QueriedPoolDistr(
      Sorted.map(pools.map((id, s) => pool(id) -> s)),
      ok(NonZero.from(Coin(BigInt(total))))
    )

  /** The golden's three distributions, in its order: none, one keyless pool, and a pool whose key
    * was registered in epoch 200 beside a keyless one.
    */
  private val distributions = Vector(
    distribution(1),
    distribution(1, e -> QueriedPoolStake(Rational(1, 1), coin(1), vrf, None)),
    distribution(
      6000000000L,
      a -> QueriedPoolStake(
        Rational(3, 8),
        coin(5000000000L),
        vrf,
        Some(BlsKeyState(hex(publicKey), EpochNo.fromUnsigned(200)))
      ),
      e -> QueriedPoolStake(Rational(1, 4), coin(1000000000L), vrf, None)
    )
  )

  private val keyItem = "81" + "82" + "58c0" + publicKey + "18c8"

  test("GetPoolDistr2 in Dijkstra: 12.0.0's golden QueryResultPoolDistr, byte for byte") {
    val golden =
      "83" +
        "82a001" +
        "82a1581c" + e + "84d81e820101015820" + vrfHex + "80" + "01" +
        "82a2" +
        "581c" + a + "84d81e8203081b000000012a05f2005820" + vrfHex + keyItem +
        "581c" + e + "84d81e8201041a3b9aca005820" + vrfHex + "80" +
        "1b0000000165a0bc00"
    assertEquals(written(Node12QueryCodecs.setDistribution(using v12), distributions), golden)
  }

  test("GetStakeDistribution2: the key and its epoch a fourth item only where there is a key") {
    val expected =
      "83" +
        "82a001" +
        "82a1581c" + e + "83d81e820101015820" + vrfHex + "01" +
        "82a2" +
        "581c" + a + "84d81e8203081b000000012a05f2005820" + vrfHex + keyItem +
        "581c" + e + "83d81e8201041a3b9aca005820" + vrfHex +
        "1b0000000165a0bc00"
    assertEquals(written(Node12QueryCodecs.poolDistr(using v12), distributions), expected)
  }

  test("only a 12.0 session's distribution is looked up again; the others have the state's own") {
    val held = PoolDistr(
      Sorted.map(
        List(pool(e) -> IndividualPoolStake(Rational(1, 1), coin(1), vrf, None))
      ),
      ok(NonZero.from(Coin(BigInt(1))))
    )
    def result(table: QueryTable) = PoolDistrResult.of(table, SnapShot.empty, held)
    List(QueryTable.Node11_1, QueryTable.Node11_2, QueryTable.Leios).foreach { table =>
      result(table) match
        case PoolDistrResult.Release(pd) => assert(pd eq held, table.toString)
        case PoolDistrResult.Leios(pd)   => assert(pd eq held, table.toString)
        case PoolDistrResult.Node12(_)   => fail(s"$table has 12.0's")
    }
    assertEquals(result(QueryTable.Node12), PoolDistrResult.Node12(distributions(1)))
  }

  private val one = "01" * 28
  private val two = "02" * 28

  test("GetLeiosCommittee: 12.0.0's golden QueryResultLeiosCommittee, byte for byte") {
    val seats = Vector(
      QueriedSeat(Rational(3, 8), Some(hex(publicKey)), pool(one)),
      QueriedSeat(Rational(1, 4), None, pool(two))
    )
    val both =
      "82" + "83d81e8203088158c0" + publicKey + "581c" + one + "83d81e82010480581c" + two
    assertEquals(
      written(
        Node12QueryCodecs.committees(using v12),
        Vector(
          LeiosCommitteeResult.Node12(Vector.empty, Some(Vector.empty)),
          LeiosCommitteeResult.Node12(seats, Some(seats)),
          LeiosCommitteeResult.Node12(seats, None)
        )
      ),
      "83" + "82808180" + "82" + both + "81" + both + "82" + both + "80"
    )
  }

  test("a committee of more than 23 seats is still a list of definite length") {
    val seats = Vector.fill(24)(QueriedSeat(Rational(1, 24), None, pool(one)))
    val bytes = written(
      Node12QueryCodecs.committees(using v12),
      Vector(LeiosCommitteeResult.Node12(seats, None))
    )
    assertEquals(bytes.take(8), "81" + "82" + "9818")
  }

  test(
    "the seats go to the pools by stake, equal stakes by ascending id, ending with the shorter"
  ) {
    def share(stake: Long) = IndividualPoolStake(Rational(1, 4), coin(stake), vrf)
    val distribution = PoolDistr(
      Sorted.map(
        Vector(
          pool(one) -> share(5),
          pool(two) -> share(9),
          pool(a) -> share(5),
          pool(e) -> share(1)
        )
      ),
      ok(NonZero.from(Coin(20)))
    )
    def seated(seats: Int) = QueriedSeat
      .of(LeiosCommittee(Vector.fill(seats)(LeiosSeat(Rational(1, 9), None))), distribution)
      .map(_.pool.bytes.hex)
    assertEquals(seated(3), Vector(two, one, a))
    assertEquals(seated(6), Vector(two, one, a, e))
    assertEquals(seated(0), Vector.empty)
  }

  test("the seats are those of the whole distribution in order, whatever their number") {
    // 60 pools of 7 stakes, so that most stakes are shared, in no order of either
    val pools = Vector.tabulate(60)(n => pool(f"${n * 37 % 60}%02x" * 28) -> coin(n * 11L % 7))
    val distribution = PoolDistr(
      Sorted.map(pools.map((id, stake) => id -> IndividualPoolStake(Rational(1, 60), stake, vrf))),
      ok(NonZero.from(Coin(180)))
    )
    val ordered =
      pools.sortBy((id, stake) => (-stake.toBigInt, id.bytes.hex)).map(_._1)
    List(0, 1, 2, 9, 59, 60, 61).foreach { seats =>
      val committee = LeiosCommittee(Vector.tabulate(seats)(n => LeiosSeat(Rational(n, 99), None)))
      val answered = QueriedSeat.of(committee, distribution)
      assertEquals(answered.map(_.pool), ordered.take(seats), s"$seats seats")
      assertEquals(answered.map(_.weight), committee.seats.map(_.weight).take(60), s"$seats seats")
    }
  }

  private val setup: NodeSetup = NtcGolden.setup
  private final case class Native(in: InEra)
  private given ChainRead[Native] with
    extension (native: Native)
      def provenance: MirrorProvenance = MirrorProvenance.complete
      def era: Era = Era.Dijkstra
      def ledgerEpoch: BigInt = testnet.epoch.toBigInt
      def tipSlot: WithOrigin[SlotNo] = WithOrigin.Origin
      def tipBlock: Option[BlockRef] = None
      // These queries read the ledger state only; the genesis state's stands in for the rest.
      def protocol: ProtocolState = setup.mirrorStart.protocol
      def afterVoting: Long = 0L
      def consensus: ConsensusExtras = setup.mirrorStart.consensus
      def plutus: PlutusStats = PlutusStats.zero
      def utxo: Utxo = Utxo.empty
      def summary(placement: Placement): NonEmptyVector[EraSummary] =
        MirrorClock.interpreter(setup.mirrorStart, placement)
      def ledger(at: Option[BlockRef]): Read[Option[InEra]] = Right(Some(native.in))

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def decoded(b: Bytes): Node =
    Cbor.decode(b, HaskellState.limits).fold(e => fail(e.toString), identity)

  /** The testnet's state at epoch 23, whose pools have voting keys, in the 12.0 layout. */
  private lazy val testnet: NewEpochState[Dijkstra] =
    val raw = Bytes.wrap(
      Files.readAllBytes(Path.of("fixtures/leios/state-w49/testnet-505431/state"))
    )
    val ledger =
      Vector(1, 0, Era.Dijkstra.ordinal, 1, 1).foldLeft(decoded(raw))((n, i) => items(n)(i))
    Node12StateCodecs
      .newEpochState[Dijkstra](using ShelleyBasedEra.SDijkstra)
      .decode(ledger)
      .fold(e => fail(e.render), identity)

  private def asked(query: BlockQuery[Dijkstra, ?]): Node =
    val era = ShelleyBasedEra.SDijkstra
    val answer = QueryAnswers.answerOrWhy(
      NtcGolden.queryEnv.copy(reference = ReferenceLayout.of(ReferenceBuild.Release12_0)),
      QueryView(Point.Origin, None, Native(InEra.Of(era, new MirrorEraRead(testnet)(using era)))),
      Map.empty,
      NtcQuery.IfCurrent(era, query),
      NtcVersion.V24
    )
    items(decoded(answer.fold(e => fail(e.toString), identity)))(0)

  private def bytes(n: Node): Bytes = n.value match
    case Value.ByteString(b) => b
    case other               => fail(s"not bytes: $other")

  test("a 12.0 session answers GetLeiosCommittee with the pool whose key each seat holds") {
    val answer = items(asked(BlockQuery.GetLeiosCommittee[Dijkstra]()))
    val current = items(answer(0)).map(items)
    val next = items(items(answer(1))(0)).map(items)
    assert(current.nonEmpty && next.nonEmpty)
    val snapshots = testnet.es.snapshots
    for (seats, snapshot) <- Vector((current, snapshots.set), (next, snapshots.mark)) do
      seats.foreach { seat =>
        assertEquals(seat.size, 3)
        val held = snapshot.pools(pool(bytes(seat(2)).hex)).blsKey.held.map(_.key)
        items(seat(1)).map(bytes).foreach(key => assertEquals(held, Some(key)))
      }
    assert((current ++ next).exists(seat => items(seat(1)).nonEmpty), "a seat holds a key")
  }

  test("a 12.0 session answers both distributions with each key's registration epoch") {
    val expected = testnet.es.snapshots.set.pools.values.flatMap(_.blsKey.held).toSet
    assert(expected.nonEmpty)
    def keys(n: Node): Set[(Bytes, BigInt)] = items(n)(0).value match
      case Value.Map(entries) =>
        entries.iterator
          .flatMap((_, share) => items(share).lift(3))
          .flatMap(items)
          .map { key =>
            val fields = items(key)
            val epoch = fields(1).value match
              case Value.UInt(n) => n
              case other         => fail(s"not an epoch: $other")
            (bytes(fields(0)), epoch)
          }
          .toSet
      case other => fail(s"not a map: $other")
    val set = keys(asked(BlockQuery.GetPoolDistr2[Dijkstra](None)))
    assertEquals(set, expected.map(k => (k.key, k.registeredIn.toBigInt)))
    assert(keys(asked(BlockQuery.GetStakeDistribution2[Dijkstra]())).nonEmpty)
  }
