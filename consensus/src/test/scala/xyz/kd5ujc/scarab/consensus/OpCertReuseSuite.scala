// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import scala.collection.immutable.SortedMap
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.PraosState
import xyz.kd5ujc.scarab.ledger.{Header, Nonce}
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, KeyHash, VocabError, WithOrigin, Word64}

/** The rule of operational certificate reuse over the chain-dependent state ([[Praos2.reuse]],
  * [[Praos2.recordedCert]]) against the walk over a header's ancestors that Dingo's post-quantum
  * prototype decides it with (`introduced`, dingo 615343434b `ledger/opcert_reuse.go:127-158`,
  * written again here as [[walk]]), over generated trees of blocks: every block of a tree was
  * accepted by the model of the rules around it (the certificate's start period is not after the
  * block's, `Praos2Error.KesBeforeStart`; the counter is the pool's last or one more), so the
  * chains have forks, pools that change certificate, and certificates introduced more than once.
  */
class OpCertReuseSuite extends ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(400)

  private val SlotsPerKesPeriod = 10

  private def get[A](e: Either[Any, A]): A = e.fold(why => fail(why.toString), identity)

  private val pools: Vector[KeyHash[BlockIssuer]] =
    Vector.tabulate(3)(i => get(KeyHash.fromBytes[BlockIssuer](Bytes(Vector.fill(28)(i.toByte)))))
  private val hotKeys: Vector[Bytes] = Vector.tabulate(3)(i => Bytes(Vector.fill(32)(i.toByte)))

  private enum Form:
    case Introducing, Reusing

  private final case class Proposal(
      parent: Int,
      gap: Int,
      pool: Int,
      hot: Int,
      counterStep: Int,
      periodBack: Int,
      form: Form,
      source: Source
  )

  /** Where a proposal's certificate comes from: its own fields, or the certificate of the pool's
    * nearest block among the ancestors where there is one, so that reuse is often valid.
    */
  private enum Source:
    case Own, PoolsLast

  /** A block of the tree: `parent` is its index, none for a block on the genesis. */
  private final case class Block(
      parent: Option[Int],
      slot: Int,
      pool: KeyHash[BlockIssuer],
      cert: Header.OpCert,
      after: Praos2.State
  )

  private def cert(hot: Bytes, sequence: BigInt, period: BigInt, form: Form): Header.OpCert =
    Header.OpCert(
      hot,
      sequence,
      period,
      form match
        case Form.Introducing => Header.OpCert.Auth.Introduced(Bytes.empty, Bytes.empty)
        case Form.Reusing     => Header.OpCert.Auth.Reused
    )

  private val genesis: Praos2.State =
    Praos2.State(
      PraosState(
        WithOrigin.Origin,
        SortedMap.empty(using cats.Order[KeyHash[BlockIssuer]].toOrdering),
        Nonce.Neutral,
        Nonce.Neutral,
        Nonce.Neutral,
        Nonce.Neutral,
        Nonce.Neutral,
        Nonce.Neutral
      ),
      None
    )

  /** `introduced` of Dingo: from the parent back to the nearest block of the pool, which must hold
    * exactly the certificate, giving up below the first slot of the certificate's start period.
    */
  private def walk(
      tree: Vector[Block],
      parent: Option[Int],
      pool: KeyHash[BlockIssuer],
      c: Header.OpCert
  ): Boolean =
    val floor = c.kesPeriod * SlotsPerKesPeriod
    @annotation.tailrec
    def go(at: Option[Int]): Boolean = at match
      case None => false
      case Some(i) =>
        val ancestor = tree(i)
        if ancestor.slot < floor then false
        else if ancestor.pool == pool then
          ancestor.cert.sequence == c.sequence && ancestor.cert.kesPeriod == c.kesPeriod &&
          ancestor.cert.hotVkey == c.hotVkey
        else go(ancestor.parent)
    go(parent)

  private def word(n: BigInt): Word64 = get(Word64.fromBigInt(VocabError.Kind.OcertCounter, n))

  /** The state after a block of `pool` with `c` on `before`, as `Praos2.reupdate` leaves the two
    * maps.
    */
  private def applied(
      before: Praos2.State,
      pool: KeyHash[BlockIssuer],
      c: Header.OpCert
  ): Praos2.State =
    before.copy(
      praos = before.praos
        .copy(ocertCounters = before.praos.ocertCounters.updated(pool, word(c.sequence))),
      lastOpCerts = get(Praos2.recordedCert(before.lastOpCerts, pool, c))
    )

  private val proposal: Gen[Proposal] =
    for
      parent <- Gen.choose(-1, 1000)
      gap <- Gen.choose(1, 12)
      pool <- Gen.choose(0, pools.size - 1)
      hot <- Gen.choose(0, hotKeys.size - 1)
      counterStep <- Gen.frequency(6 -> 0, 3 -> 1, 1 -> 2, 1 -> -1)
      periodBack <- Gen.frequency(6 -> 0, 3 -> 1, 1 -> 2, 1 -> -1)
      form <- Gen.frequency(1 -> Form.Introducing, 2 -> Form.Reusing)
      source <- Gen.frequency(1 -> Source.Own, 2 -> Source.PoolsLast)
    yield Proposal(parent, gap, pool, hot, counterStep, periodBack, form, source)

  /** What a run over proposals saw: the tree, and the reusing headers accepted and refused. */
  private final case class Grown(tree: Vector[Block], reused: Int, refused: Int)

  /** Each proposal judged by the state's rule and by the walk, which must agree, and added to the
    * tree where the model of the rules accepts it.
    */
  private def grow(proposals: List[Proposal]): Grown =
    proposals.foldLeft(Grown(Vector.empty, 0, 0)) { (grown, p) =>
      val tree = grown.tree
      val parent = if tree.isEmpty || p.parent < 0 then None else Some(p.parent % tree.size)
      val before = parent.fold(genesis)(tree(_).after)
      val slot = parent.fold(0)(tree(_).slot) + p.gap
      val pool = pools(p.pool)
      val stored = before.praos.ocertCounters.get(pool).fold(BigInt(0))(_.toBigInt)
      val sequence = (stored + p.counterStep).max(0)
      val period = (BigInt(slot / SlotsPerKesPeriod) - p.periodBack).max(0)
      @annotation.tailrec
      def poolsLast(at: Option[Int]): Option[Header.OpCert] = at match
        case None                            => None
        case Some(i) if tree(i).pool == pool => Some(tree(i).cert)
        case Some(i)                         => poolsLast(tree(i).parent)
      val own = cert(hotKeys(p.hot), sequence, period, p.form)
      val c = p.source match
        case Source.Own => own
        case Source.PoolsLast =>
          poolsLast(parent).fold(own)(last =>
            cert(last.hotVkey, last.sequence, last.kesPeriod, p.form)
          )
      val byState = get(Praos2.reuse(before, pool, word(c.sequence), c)) == Praos2.Reuse.Shown
      val byWalk = p.form match
        case Form.Introducing => true
        case Form.Reusing     => walk(tree, parent, pool, c)
      assertEquals(byState, byWalk, s"$p on $parent in a tree of ${tree.size}")
      val started = c.kesPeriod <= slot / SlotsPerKesPeriod
      val counted = stored <= c.sequence && c.sequence <= stored + 1
      val reusing = p.form == Form.Reusing
      if byState && started && counted then
        Grown(
          tree :+ Block(parent, slot, pool, c, applied(before, pool, c)),
          grown.reused + (if reusing then 1 else 0),
          grown.refused
        )
      else grown.copy(refused = grown.refused + (if reusing && !byState then 1 else 0))
    }

  property("the state's rule agrees with the walk over the ancestors, on every proposed header") {
    // the agreement is asserted on each proposal as the tree grows; a run in which both refuse
    // every proposal agrees too, and what the generated trees cover is the next test's
    forAll(Gen.listOfN(60, proposal)) { proposals =>
      val grown = grow(proposals)
      assert(grown.reused + grown.refused <= proposals.size)
    }
  }

  test("the generated trees fork, and reuse is both accepted and refused in them") {
    val runs = (1L to 40L).map(seed =>
      grow(Gen.listOfN(60, proposal).pureApply(Gen.Parameters.default, Seed(seed)))
    )
    val forks = runs.map(g => g.tree.count(b => g.tree.count(_.parent == b.parent) > 1)).sum
    assert(runs.map(_.reused).sum > 200, runs.map(_.reused).sum)
    assert(runs.map(_.refused).sum > 200, runs.map(_.refused).sum)
    assert(forks > 200, forks)
  }

  private val pool = pools(0)
  private val introduced = cert(hotKeys(0), 3, 2, Form.Introducing)
  private val after = applied(genesis, pool, introduced)
  private def shown(state: Praos2.State, c: Header.OpCert): Boolean =
    get(Praos2.reuse(state, pool, word(c.sequence), c)) == Praos2.Reuse.Shown

  test("a header reuses the certificate its pool's last block held, and no other") {
    assert(shown(after, cert(hotKeys(0), 3, 2, Form.Reusing)))
    assert(!shown(after, cert(hotKeys(1), 3, 2, Form.Reusing)), "another hot key")
    assert(!shown(after, cert(hotKeys(0), 4, 2, Form.Reusing)), "another counter")
    assert(!shown(after, cert(hotKeys(0), 3, 1, Form.Reusing)), "another start period")
  }

  test("a certificate nobody introduced on the chain is not reused") {
    assert(!shown(genesis, cert(hotKeys(0), 0, 0, Form.Reusing)))
    // a counter alone, as a state read from a database that held no certificate has it
    val counted = genesis.copy(praos =
      genesis.praos.copy(ocertCounters = genesis.praos.ocertCounters.updated(pool, word(3)))
    )
    assert(!shown(counted, cert(hotKeys(0), 3, 2, Form.Reusing)))
    // another pool's introduction of the same certificate
    val other = applied(genesis, pools(1), introduced)
    assert(!shown(other, cert(hotKeys(0), 3, 2, Form.Reusing)))
  }

  test("the pool's next certificate replaces the last, which is then no longer reused") {
    val next = applied(after, pool, cert(hotKeys(1), 4, 5, Form.Introducing))
    assert(shown(next, cert(hotKeys(1), 4, 5, Form.Reusing)))
    assert(!shown(next, cert(hotKeys(0), 3, 2, Form.Reusing)))
    // a block that reuses keeps it, and a header in the signed form records nothing
    assertEquals(applied(next, pool, cert(hotKeys(1), 4, 5, Form.Reusing)), next)
    assertEquals(
      get(
        Praos2.recordedCert(next.lastOpCerts, pool, Header.OpCert(hotKeys(2), 9, 9, Bytes.empty))
      ),
      next.lastOpCerts
    )
  }
