// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop, Shrink}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.ebPointOrdering
import xyz.kd5ujc.scarab.consensus.leios.fetch.ArrivalBytes
import xyz.kd5ujc.scarab.ledger.era.Version
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The LeiosTxCache's index: the reference's own tests of it, case by case and with its model
  * (`Test/Consensus/Leios/TxCache/Reference.hs` of `ouroboros-consensus-diffusion/test/
  * consensus-test` at ouroboros-consensus d6856cd1), which points and transactions it holds, its
  * eviction, and the transactions' locations. Then what is Scarab's own: the key a validated
  * transaction is recorded under, and that hashes a producer chose to collide cost no more.
  */
class LeiosTxCacheIndexSuite extends ScalaCheckSuite:
  import LeiosTxCacheIndex.MaxPointCount
  import TxState.{Inserted, Validated}

  // the reference runs its model property ten times as often as the others
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(1000)

  /** The payloads are numbers, so that what a lookup gives can be told apart. */
  private type Idx = LeiosTxCacheIndex[Int, Int]

  private val empty: Idx = LeiosTxCacheIndex.empty

  private def hashOf(w: Int): Bytes = Bytes(w.toByte +: Vector.fill(31)(0.toByte))
  private def tx(t: Int): LeiosTxHash = LeiosTxHash.fromBytes(hashOf(t))
  private def slot(s: Int): Word64 = Word64.fromUnsigned(s.toLong)

  /** The point of endorser block `e` at slot `s`. */
  private def at(s: Int, e: Int): EbPoint = EbPoint(slot(s), EbHash.fromBytes(hashOf(e)))

  extension (idx: Idx)
    /** The body of endorser block `e`, which lists `ts`, taken in at slot `s`: with the summary and
      * each transaction's location.
      */
    private def insert(s: Int, e: Int, ts: Int*) =
      val (next, (summary, located)) = idx.insertBody(at(s, e), ts.toVector.map(tx))
      (next, summary, ts.indices.toVector.map(located.get))

    private def body(s: Int, e: Int, ts: Int*): Idx = idx.insert(s, e, ts*)._1

    /** The bodies of endorser blocks `lo` to `hi`, each at its own slot, listing nothing. */
    private def bodies(lo: Int, hi: Int): Idx = (lo to hi).foldLeft(idx)((i, e) => i.body(e, e))

    /** Transactions not yet applied, each landed at its offset in endorser block `e`'s body. */
    private def land(s: Int, e: Int, offTxs: (Int, Int)*): Idx =
      offTxs.foldLeft(idx) { case (i, (off, t)) =>
        i.insertLandedTx(at(s, e), off, tx(t), Inserted(0))._1
      }

    private def bodyLanded(s: Int, e: Int, ts: Int*): Idx =
      idx.body(s, e, ts*).land(s, e, ts.zipWithIndex.map(_.swap)*)

    /** Every point older than the slot evicted: the points, and the transactions no longer held. */
    private def evictBelow(s: Int): (Idx, SortedSet[EbPoint], Vector[LeiosTxHash]) =
      val (next, points) = idx.evictOlderThan(slot(s))
      (next, points, (idx.txState.keySet -- next.txState.keySet).toVector)

    private def retains(s: Int, e: Int): Boolean = idx.pointState.contains(at(s, e))
    private def pointCount: Int = idx.pointState.size
    private def youngest(t: Int): Option[EbPoint] = idx.txState.get(tx(t)).map(_.youngestReference)
    private def location(t: Int): Option[TxLocation] = idx.lookupTxLocation(tx(t))

  // --- points ---

  test("taking a body in retains its point") {
    assert(empty.body(1, 1).retains(1, 1))
  }

  test("taking a body in again at the same point is a no-op") {
    val idx = empty.bodyLanded(1, 1, 10).body(1, 1, 10)
    assertEquals((idx.pointCount, idx.youngest(10)), (1, Some(at(1, 1))))
  }

  test("one endorser block's body taken in at two points: two points, each summarised") {
    val (idx1, summary1, _) = empty.insert(1, 1, 10)
    val (idx2, summary2, _) = idx1.land(1, 1, 0 -> 10).insert(2, 1, 10)
    assertEquals((idx2.pointCount, idx2.youngest(10)), (2, Some(at(2, 1))))
    assertEquals((summary1.map(_.acquired), summary2.map(_.acquired)), (Some(0), Some(1)))
  }

  // --- bodies ---

  test("taking a body in records none of its transactions") {
    assertEquals(empty.body(1, 1, 10, 11).txState.size, 0)
  }

  test("taking a body in makes its point the youngest reference of the transactions held") {
    val idx = empty.bodyLanded(1, 1, 10).body(2, 2, 10, 11)
    assertEquals((idx.youngest(10), idx.youngest(11)), (Some(at(2, 2)), None))
  }

  test("taking a body in summarises what the cache holds of its transactions") {
    val base =
      empty.bodyLanded(1, 1, 10, 11).insertLandedTx(at(1, 1), 1, tx(11), Validated(0))._1
    assertEquals(base.insert(2, 2, 10, 11, 12)._2, Some(InsertBodySummary(3, 2, 1, 2)))
  }

  // --- transactions ---

  test("landing a transaction not yet applied: it is held as inserted") {
    val idx = empty.body(1, 1, 10).insertLandedTx(at(1, 1), 0, tx(10), Inserted(7))._1
    assertEquals(idx.lookupTx(tx(10)), Some(Inserted(7)))
  }

  test("landing an applied transaction: it is held as validated") {
    val idx = empty.body(1, 1, 10).insertLandedTx(at(1, 1), 0, tx(10), Validated(9))._1
    assertEquals(idx.lookupTx(tx(10)), Some(Validated(9)))
  }

  test("an answer's bytes are classified by what the cache holds, each occurrence apart") {
    val held = empty.bodyLanded(1, 1, 1)
    val sent = Vector(1 -> 3L, 2 -> 5L, 2 -> 5L).map((t, n) => tx(t) -> BytesSize.wrap(n))
    val (good, extra) = (BytesSize.wrap(10L), BytesSize.wrap(3L))
    assertEquals(
      held.classifyTxs(at(1, 1), sent),
      ArrivalBytes(BytesSize.zero, BytesSize.zero, good, extra)
    )
    assertEquals(held.classifyTxs(at(2, 1), sent), ArrivalBytes.evicted(good + extra))
  }

  test("landing at a point the cache does not retain is a no-op") {
    val (idx, prior) = empty.insertLandedTx(at(1, 1), 0, tx(10), Inserted(7))
    assertEquals((prior, idx.lookupTx(tx(10))), (TxArrivalPrior.Evicted, None))
  }

  test("landing a transaction again counts it as held") {
    val (idx, prior) = empty
      .bodyLanded(1, 1, 10)
      .body(2, 2, 10)
      .insertLandedTx(at(2, 2), 0, tx(10), Inserted(7))
    assertEquals(
      (prior, idx.youngest(10), idx.lookupTx(tx(10))),
      (TxArrivalPrior.WasHeld, Some(at(2, 2)), Some(Inserted(7)))
    )
  }

  test("landing a transaction not applied keeps an applied one applied") {
    val (idx, prior) = empty
      .body(1, 1, 10)
      .insertLandedTx(at(1, 1), 0, tx(10), Validated(9))
      ._1
      .insertLandedTx(at(1, 1), 0, tx(10), Inserted(7))
    assertEquals(
      (prior, idx.lookupTx(tx(10))),
      (TxArrivalPrior.WasHeld, Some(Validated(9)))
    )
  }

  // --- eviction ---

  test("a body over the cap evicts the oldest point and its transactions") {
    val idx = empty.bodyLanded(1, 1, 200).bodies(2, MaxPointCount).body(129, 129)
    assertEquals((idx.pointCount, idx.youngest(200)), (MaxPointCount, None))
  }

  test("a transaction survives the eviction of one of its endorser block's two points") {
    val idx = empty.bodyLanded(1, 1, 200).bodies(2, 127).body(128, 1, 200).body(129, 129)
    assertEquals(
      (idx.retains(1, 1), idx.retains(128, 1), idx.youngest(200)),
      (false, true, Some(at(128, 1)))
    )
  }

  test("a shared transaction survives one referrer's eviction") {
    val idx =
      empty.bodyLanded(1, 1, 200).body(2, 2, 200).bodies(3, MaxPointCount).body(129, 129)
    assertEquals((idx.retains(1, 1), idx.youngest(200)), (false, Some(at(2, 2))))
  }

  test("a full cache evicts before it takes a body in, which sees nothing of the evicted point") {
    val (idx, summary, located) =
      empty.bodyLanded(1, 1, 200).bodies(2, MaxPointCount).insert(129, 129, 200)
    assertEquals(
      (idx.retains(1, 1), idx.youngest(200), summary.map(_.acquired), located),
      (false, None, Some(0), Vector(None))
    )
  }

  private val three = empty.bodyLanded(1, 1, 10).bodyLanded(2, 2, 20).bodyLanded(3, 3, 30)

  test("evictOlderThan drops the points below the boundary, and their transactions") {
    val (idx, points, txs) = three.evictBelow(3)
    assertEquals((points.toVector, txs), (Vector(at(1, 1), at(2, 2)), Vector(tx(10), tx(20))))
    assertEquals(
      (idx.retains(3, 3), idx.youngest(10), idx.youngest(30)),
      (true, None, Some(at(3, 3)))
    )
  }

  test("evictOlderThan keeps the points at the boundary slot") {
    val (_, points, txs) = three.evictBelow(2)
    assertEquals((points.toVector, txs), (Vector(at(1, 1)), Vector(tx(10))))
  }

  test("evictOlderThan below every slot evicts nothing") {
    val (idx, points, txs) = empty.bodies(1, 3).evictBelow(1)
    assertEquals((points.size, txs.size, idx.pointCount), (0, 0, 3))
  }

  test("evictOlderThan clears every point of a stale slot") {
    val (idx, points, _) = empty.body(1, 1).body(1, 2).body(2, 3).evictBelow(2)
    assertEquals((points.toVector, idx.retains(2, 3)), (Vector(at(1, 1), at(1, 2)), true))
  }

  test("evictOlderThan forgets a transaction that only the evicted points reference") {
    val (idx, _, txs) = empty.bodyLanded(1, 1, 10, 11).bodyLanded(2, 2, 12, 10).evictBelow(3)
    assertEquals((txs, idx.youngest(10)), (Vector(tx(10), tx(11), tx(12)), None))
  }

  test("evictOlderThan keeps a transaction that a retained point also references") {
    val (idx, _, txs) =
      empty.bodyLanded(1, 1, 10, 11).bodyLanded(2, 2, 12, 10).bodyLanded(3, 3, 10).evictBelow(3)
    assertEquals(
      (txs, idx.youngest(10), idx.location(10)),
      (Vector(tx(11), tx(12)), Some(at(3, 3)), Some(TxLocation(at(3, 3), 0)))
    )
  }

  test("a body below the pruned slot is ignored") {
    val pruned = empty.bodies(1, 10).evictBelow(5)._1
    val idx = pruned.body(4, 40)
    assertEquals((idx.pointCount, idx.retains(4, 40)), (pruned.pointCount, false))
  }

  test("a body at the pruned slot is taken in") {
    assert(empty.bodies(1, 10).evictBelow(5)._1.body(5, 55).retains(5, 55))
  }

  test("a lower boundary does not lower the pruned slot") {
    val pruned = empty.bodies(1, 10).evictBelow(5)._1.evictBelow(3)._1
    val idx = pruned.body(4, 40)
    assertEquals((idx.pointCount, idx.retains(4, 40)), (pruned.pointCount, false))
  }

  test("a full cache ignores a body older than every point it retains") {
    val (idx, summary, _) = empty.bodies(2, MaxPointCount + 1).insert(1, 250, 250)
    assertEquals((idx.retains(1, 250), idx.retains(2, 2), summary), (false, true, None))
  }

  test("a body the cache ignores is still told where its transactions landed") {
    // as older than every point of a full cache, as retained already, and as below the pruned slot
    val full = (2 to MaxPointCount + 1).foldLeft(empty)((i, e) => i.bodyLanded(e, e, e))
    val held = Vector(None, Some(TxLocation(at(7, 7), 0)))
    assertEquals(full.insert(1, 250, 250, 7)._2.isEmpty, true)
    assertEquals(full.insert(1, 250, 250, 7)._3, held)
    val two = empty.bodyLanded(7, 7, 7).body(8, 250, 250, 7)
    assertEquals((two.insert(8, 250, 250, 7)._2, two.insert(8, 250, 250, 7)._3), (None, held))
    val pruned = two.evictBelow(7)._1
    assertEquals((pruned.insert(6, 250, 250, 7)._2, pruned.insert(6, 250, 250, 7)._3), (None, held))
  }

  // --- locations ---

  test("landing records where a retained point holds its transactions") {
    val idx = empty.bodyLanded(1, 1, 10, 11)
    assertEquals(
      (idx.location(10), idx.location(11)),
      (Some(TxLocation(at(1, 1), 0)), Some(TxLocation(at(1, 1), 1)))
    )
  }

  test("taking a body in reports its transactions' locations") {
    assertEquals(
      empty.bodyLanded(1, 1, 10).insert(2, 2, 11, 10)._3,
      Vector(None, Some(TxLocation(at(1, 1), 0)))
    )
  }

  test("a transaction keeps the location of the younger of two points it landed at") {
    val base = empty.body(1, 1, 11, 10).body(5, 5, 10)
    val youngerFirst = base.land(5, 5, 0 -> 10).land(1, 1, 1 -> 10)
    val olderFirst = base.land(1, 1, 1 -> 10).land(5, 5, 0 -> 10)
    val expected = Some(TxLocation(at(5, 5), 0))
    assertEquals((youngerFirst.location(10), olderFirst.location(10)), (expected, expected))
  }

  // the cases on locations of the reference's hash-table handle (`Test/Consensus/Leios/TxCache/
  // Optimized.hs:258-309`, ouroboros-consensus d6856cd1)
  test("an older arrival preserves the younger location and its offset, also within a slot") {
    for
      (older, younger) <- Vector(((1, 1), (2, 2)), ((1, 1), (1, 2)))
      arrivals <- Vector(Vector(older -> 0, younger -> 1), Vector(younger -> 1, older -> 0))
    do
      val base = empty.body(older._1, older._2, 1).body(younger._1, younger._2, 0, 1)
      val landed = arrivals.foldLeft(base) { case (idx, ((s, e), off)) => idx.land(s, e, off -> 1) }
      assertEquals(
        landed.insert(3, 3, 1)._3,
        Vector(Some(TxLocation(at(younger._1, younger._2), 1)))
      )
  }

  test("validation survives replacing and clearing locations") {
    for version <- Vector(0, 0xffff) do
      val (held, replaced) = (Validated(version), Validated(0xffff - version))
      def landed(idx: Idx, s: Int, off: Int, state: TxState[Int, Int]): Idx =
        idx.insertLandedTx(at(s, s), off, tx(1), state)._1
      val inserted = landed(empty.body(1, 1, 0, 1), 1, 1, Inserted(0))
      val validated = landed(inserted, 1, 1, held)
      val (younger, _, located) = validated.insert(2, 2, 1)
      val cleared = younger.evictBelow(2)._1
      val (probed, _, gone) = cleared.insert(3, 3, 1)
      val other = landed(probed, 2, 0, replaced)
      val back = landed(other, 2, 0, held)
      val withoutYounger = back.evictBelow(3)._1
      val forgotten = withoutYounger.evictBelow(4)._1
      assertEquals(located, Vector(Some(TxLocation(at(1, 1), 1))))
      assertEquals(gone, Vector(None))
      assertEquals(
        Vector(
          inserted,
          validated,
          cleared,
          other,
          back,
          withoutYounger,
          forgotten
        )
          .map(_.lookupTx(tx(1))),
        Vector(
          Some(Inserted(0)),
          Some(held),
          Some(held),
          Some(replaced),
          Some(held),
          Some(held),
          None
        )
      )
  }

  test("evicting the point a location names drops the location") {
    val idx = empty.bodyLanded(1, 1, 10).body(2, 2, 10).evictBelow(2)._1
    assertEquals((idx.youngest(10), idx.location(10)), (Some(at(2, 2)), None))
  }

  test("evicting an older point keeps a transaction's location at a younger one") {
    val idx =
      empty.body(1, 1, 10).bodyLanded(5, 5, 10).land(1, 1, 0 -> 10).evictBelow(2)._1
    assertEquals(idx.location(10), Some(TxLocation(at(5, 5), 0)))
  }

  test("landing at a point the cache ignored keeps the retained points' locations") {
    val full = (2 to MaxPointCount + 1).foldLeft(empty)((i, e) => i.bodyLanded(e, e, e))
    val idx = full.bodyLanded(1, 250, 250)
    assertEquals((idx.location(2), idx.location(250)), (Some(TxLocation(at(2, 2), 0)), None))
  }

  test("a transaction keeps its location while older points land theirs and are evicted") {
    val idx = (200 +: (1 to MaxPointCount)).foldLeft(empty)((i, e) => i.bodyLanded(e, e, e))
    assertEquals(
      (idx.retains(200, 200), idx.location(200)),
      (true, Some(TxLocation(at(200, 200), 0)))
    )
  }

  // --- the model ---

  private enum Op:
    /** The body of endorser block `e`, which lists the transactions `e` and `e + 1`, so that
      * neighbours share one, taken in at slot `s`.
      */
    case Body(s: Int, e: Int)

    /** The transactions at these offsets of that body landed. */
    case Land(s: Int, e: Int, txs: Vector[(Int, TxState[Int, Int])])
    case Evict(s: Int)

  /** Some 200 bodies, so that every run evicts at the cap, of few enough endorser blocks that they
    * share transactions and are taken in at several points; landings, mostly at those points; and a
    * few boundaries.
    */
  private val genOps: Gen[Vector[Op]] =
    val point = Gen.zip(Gen.choose(1, 300), Gen.choose(1, 20))
    val payload = Gen.oneOf(
      Gen.choose(0, 3).map(Inserted(_): TxState[Int, Int]),
      Gen.choose(0, 3).map(Validated(_): TxState[Int, Int])
    )
    for
      bodies <- Gen.containerOfN[Vector, (Int, Int)](200, point)
      lands <- Gen.containerOf[Vector, Op](
        for
          (s, e) <- Gen.oneOf(Gen.oneOf(bodies), point)
          offs <- Gen.oneOf(Vector(0), Vector(1), Vector(0, 1))
          payloads <- Gen.containerOfN[Vector, TxState[Int, Int]](offs.size, payload)
        yield Op.Land(s, e, offs.zip(payloads))
      )
      boundaries <- Gen.choose(0, 3)
      evicts <- Gen.containerOfN[Vector, Int](boundaries, Gen.choose(1, 300))
      all = bodies.map(Op.Body(_, _)) ++ lands ++ evicts.map(Op.Evict(_))
      order <- Gen.containerOfN[Vector, Long](all.size, Gen.long)
    yield all.zip(order).sortBy(_._2).map(_._1)

  private given Shrink[Vector[Op]] = Shrink.shrinkContainer[Vector, Op](using
    identity,
    Shrink.shrinkAny,
    summon
  )

  /** What the model records of a transaction: the retained points it landed at or that were taken
    * in while the index held it, its payload, and the retained points it landed at, with its offset
    * there.
    */
  private final case class ModelTx(
      refs: SortedSet[EbPoint],
      payload: TxState[Int, Int],
      landings: SortedMap[EbPoint, Int]
  )

  private type Model = Map[Int, ModelTx]

  /** Without the points evicted between these two, and the transactions left with no point. */
  private def pruned(before: Idx, after: Idx, model: Model): Model =
    val gone = before.pointState.keySet -- after.pointState.keySet
    model.flatMap((t, m) =>
      val refs = m.refs -- gone
      Option.when(refs.nonEmpty)(t -> m.copy(refs = refs, landings = m.landings -- gone))
    )

  private def step(idx: Idx, model: Model, op: Op): (Idx, Model) = op match
    case Op.Body(s, e) =>
      val next = idx.body(s, e, e, e + 1)
      val left = pruned(idx, next, model)
      val inserted = !idx.retains(s, e) && next.retains(s, e)
      (
        next,
        if !inserted then left
        else
          Vector(e, e + 1).foldLeft(left)((m, t) =>
            m.updatedWith(t)(_.map(x => x.copy(refs = x.refs + at(s, e))))
          )
      )
    case Op.Land(s, e, txs) if idx.retains(s, e) =>
      val p = at(s, e)
      txs.foldLeft((idx, model)) { case ((i, m), (off, payload)) =>
        (
          i.insertLandedTx(p, off, tx(e + off), payload)._1,
          m.updatedWith(e + off) {
            case None => Some(ModelTx(SortedSet(p), payload, SortedMap(p -> off)))
            case Some(x) =>
              val kept = (payload, x.payload) match
                case (Inserted(_), held @ Validated(_)) => held
                case _                                  => payload
              Some(ModelTx(x.refs + p, kept, x.landings.updated(p, off)))
          }
        )
      }
    case Op.Land(_, _, _) => (idx, model)
    case Op.Evict(s) =>
      val next = idx.evictBelow(s)._1
      (next, pruned(idx, next, model))

  property("the index matches a recomputed model, through eviction") {
    val txs = (1 to 21).toVector
    Prop.forAll(genOps) { ops =>
      val states = ops.scanLeft((empty, Map.empty: Model)) { case ((i, m), op) => step(i, m, op) }
      Prop.all(ops.zip(states.drop(1)).map { case (op, (idx, model)) =>
        Prop(
          idx.pointCount <= MaxPointCount &&
            idx.txState.keySet.toSet == model.keySet.map(tx) &&
            txs.forall { t =>
              val m = model.get(t)
              idx.youngest(t) == m.flatMap(_.refs.lastOption) &&
              idx.lookupTx(tx(t)) == m.map(_.payload) &&
              idx.location(t) == m.flatMap(_.landings.lastOption.map(TxLocation(_, _)))
            }
        ) :| s"after $op"
      }*)
    }
  }

  // --- Scarab's own ---

  test("toVersionWord16: the major version itself, not its parity (ouroboros-consensus a65b396b)") {
    def version(v: VersionWord16): TxState[Unit, VersionWord16] = Validated(v)
    val v10 = VersionWord16.toVersionWord16(Version.lit(10))
    val v12 = VersionWord16.toVersionWord16(Version.lit(12))
    assertEquals(v12.value, 12)
    // 10 and 12, of one parity, are two keys: a transaction validated under the one is not under
    // the other (`== SJust (TxValidated protocolVersion)`, `Leios/Voting.hs:472-474`, a65b396b)
    val idx = LeiosTxCacheIndex
      .empty[Unit, VersionWord16]
      .insertBody(at(10, 1), Vector(tx(1)))
      ._1
      .insertLandedTx(at(10, 1), 0, tx(1), version(v10))
      ._1
    assertEquals(idx.lookupTx(tx(1)), Some(version(v10)))
    assertNotEquals(idx.lookupTx(tx(1)), Some(version(v12)))
  }

  /** `n` distinct transaction hashes with one `hashCode`: `Bytes.hashCode` is the polynomial of
    * base 31 over the signed bytes, so a pair of adjacent bytes `(k, 124 - 31 k)` contributes the
    * same for every `k` in `0..7`; sixteen pairs give `8^16` such hashes.
    */
  private def colliding(n: Int): Vector[LeiosTxHash] =
    Vector.tabulate(n) { i =>
      val digits = Vector.tabulate(16)(p => (i >> (3 * p)) & 7)
      LeiosTxHash.fromBytes(
        Bytes(digits.flatMap(k => Vector(k.toByte, (124 - 31 * k).toByte)))
      )
    }

  /** The order of the hashes' bytes, counting its comparisons in `count`. */
  private def counting(count: java.util.concurrent.atomic.AtomicLong): Ordering[LeiosTxHash] =
    (a, b) =>
      count.incrementAndGet()
      a.bytes.compareTo(b.bytes)

  test(
    "references a producer chose with one hashCode: insertion, lookup and eviction stay bounded"
  ) {
    val n = 4096
    val refs = colliding(n)
    assertEquals(refs.map(_.bytes.hashCode).distinct.size, 1)
    assertEquals(refs.distinct.size, n)
    val comparisons = new java.util.concurrent.atomic.AtomicLong(0)
    val start: Idx = LeiosTxCacheIndex.ordered(counting(comparisons))
    val held = start.insertBody(at(10, 1), refs)._1
    val landed = refs.zipWithIndex.foldLeft(held) { case (i, (h, off)) =>
      i.insertLandedTx(at(10, 1), off, h, Validated(1))._1
    }
    assertEquals(refs.map(landed.lookupTx).distinct, Vector(Some(Validated(1))))
    // a second body over the same transactions: each referenced anew, and located
    val (again, (summary, located)) = landed.insertBody(at(11, 2), refs)
    assertEquals(summary, Some(InsertBodySummary(n, n, n, n)))
    assertEquals(located.size, n)
    val (evicted, points) = again.evictOlderThan(slot(12))
    assertEquals(points.toVector, Vector(at(10, 1), at(11, 2)))
    assertEquals(evicted.txState.size, 0)
    // at most fourteen map operations a reference over the five passes (first body: three lookups;
    // landing: a lookup and an update; look up; second body: three lookups and an update; evict:
    // two lookups, an update and a removal), each at most the depth of a red-black tree,
    // 2 log2 n + 2 comparisons: about 1.6 million for 4,096, where keys of one hash in a hash map
    // cost O(n^2), some 8 million
    val log2 = 32 - Integer.numberOfLeadingZeros(n)
    val bound = 14L * n * (2L * log2 + 2)
    assert(comparisons.get <= bound, clue((comparisons.get, bound)))
    // and the maps are the ordered ones: every reference was placed by comparison, none hashed
    assert(comparisons.get >= 4L * n, clue(comparisons.get))
  }
