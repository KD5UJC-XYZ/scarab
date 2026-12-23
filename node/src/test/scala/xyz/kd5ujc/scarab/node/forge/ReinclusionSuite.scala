// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{ChainSelection, SelectView, VolatileChain}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  Header,
  MempoolProblem,
  NodeError,
  PosixClock,
  StorageError,
  TestLedger,
  TxIn
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayBbodyPredFailure,
  ConwayLedgerPredFailure,
  ConwayUtxoPredFailure,
  ConwayUtxowPredFailure,
  ShelleyLedgersPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{Conway, NewEpochState, PoolDistr}
import xyz.kd5ujc.scarab.node.Follower
import xyz.kd5ujc.scarab.node.mempool.{
  ConwayPoolLedger,
  ConwayPools,
  Entry,
  Held,
  MempoolEnv,
  Rejection,
  Source,
  TxKit
}
import xyz.kd5ujc.scarab.node.read.ConwayView
import xyz.kd5ujc.scarab.plutus.ScarabEvaluator
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era, ReferenceBuild}

/** A transaction already on the chain is never forged again, in the shape of the slot battle that
  * split the post-quantum devnet on 2026-12-22: a transaction `t` in our pool; a block `first` of
  * the contested slot holding `t`, adopted; a competing block `second` of the same slot, also
  * holding `t`, which chain selection prefers, so the node rolls `first` back and applies `second`
  * in one switch; then our pool leads the next slot and forges on `second`.
  *
  * Every block is made by a pool's own forger on its own chain, and judged by the real block rules;
  * our node is a whole forger, follower and pool ([[ForgeFixture.harness]]). The pool is
  * revalidated where the node's watcher would have revalidated it ([[syncedTo]]), or left behind
  * the chain, as it is while the watcher has not run yet. Each case runs under a release build and
  * under the Leios build, whose snapshot reuses the pool's own transactions when the pool is at the
  * block's parent and slot (`SnapshotCachePolicy.UseCache`), which `next` being the slot after the
  * contested one reaches.
  */
class ReinclusionSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ForgeFixture:

  private val third = BigInt(1000000)

  /** Our pool and the two pools whose blocks hold the contested slot, a third of the stake each. */
  private final case class Pools(ours: Pool, first: Pool, second: Pool):
    def all: Vector[Pool] = Vector(ours, first, second)

  private def pools: Pools =
    Pools(pool(kesStart = 50, seed = 31), pool(kesStart = 50, seed = 32), pool(50, seed = 33))

  private def ledgerOf(ps: Pools): NewEpochState[Conway] =
    TxKit
      .native(2)
      .copy(layout =
        NewEpochState.Layout.Node11_1(
          PoolDistr.of(
            ForgedChain.snapshotOf(ps.all.map(x => (x.stake.credential, x.creds, third)))
          )
        )
      )

  /** What chain selection compares of `x` 's block of height `blockNo` in `slot`, if it leads it.
    */
  private def view(x: Pool, slot: BigInt, blockNo: BigInt): Option[SelectView] =
    Leadership
      .check(slot, epochNonce, x.creds.vrf, third, 3 * third, config.activeSlotsCoeff)
      .toOption
      .map(c =>
        SelectView(blockNo, slot, Some(x.creds.coldVkey), x.creds.opCert.sequence, Some(c.output))
      )

  /** The slots of the case: our pool's block on genesis in `parent`; the contested slot both other
    * pools lead, `second` 's block preferred to `first` 's; and the slot after it, which our pool
    * leads.
    */
  private final case class Battle(parent: BigInt, contested: BigInt):
    def next: BigInt = contested + 1

  private def battleOf(ps: Pools): Option[Battle] =
    val tiebreaker = ChainSelection.tiebreakerFor(Era.Conway)
    val slots = (5001 until 5900).map(BigInt(_))
    for
      parent <- slots.find(s => view(ps.ours, s, 0).isDefined)
      contested <- slots.find(s =>
        s > parent && view(ps.ours, s + 1, 2).isDefined &&
          (view(ps.first, s, 1), view(ps.second, s, 1))
            .mapN(ChainSelection.prefers(tiebreaker, _, _))
            .getOrElse(false)
      )
    yield Battle(parent, contested)

  private def envOf(build: ReferenceBuild): MempoolEnv =
    MempoolEnv(
      globals.copy(referenceBuild = build),
      geometry,
      ScarabEvaluator.default,
      ScarabEvaluator.defaultDecoder
    )

  /** The pool of `h` revalidated at the tip of `chain`, as the node's watcher revalidates it
    * (`MempoolSync`, `Main.mempoolTarget`): the chain's state ticked to the slot after its tip,
    * `adopted` the transactions of the blocks the pool has not seen.
    */
  private def syncedTo(
      h: Harness,
      chain: VolatileChain[MirrorState],
      build: ReferenceBuild,
      adopted: Set[Bytes]
  )(using Handle[IO, NodeError]): IO[Vector[(Entry, Rejection)]] =
    Raise[IO, NodeError]
      .fromEither(
        ConwayView(chain.state, chain.tipRef)
          .traverse(ConwayPools.ticked(_, chain.tipRef.map(_.slot), envOf(build)))
          .leftMap(_.stop(chain.tipRef.fold(BigInt(0))(_.slot + 1)))
      )
      .flatMap(
        h.mempool.sync(_, chain.tipRef.fold(BigInt(0))(_.slot), adopted, chain.tipRef.map(_.hash))
      )

  /** Conway snapshots of the pool with the transactions `extra` holds put first: a forger made to
    * take a transaction its pool's snapshot would not take.
    */
  private def forcing(extra: Ref[IO, Vector[ConwayHeld]])(
      pooled: ConwaySnapshots[IO]
  ): ConwaySnapshots[IO] = new ConwaySnapshots[IO]:
    def forSlot(ticked: ConwayPoolLedger, tip: ChainSync.Point, slot: BigInt, clock: PosixClock)(
        using Raise[IO, StorageError]
    ) =
      (pooled.forSlot(ticked, tip, slot, clock), extra.get).mapN { (snapshot, more) =>
        val ids = more.map(_.admitted.read.id).toSet
        ConwaySnapshot(more ++ snapshot.held.filterNot(h => ids(h.admitted.read.id)), Map.empty)
      }

  private def headerOf(raw: Bytes, build: ReferenceBuild): IO[Header] =
    IO.fromEither(
      Block.decodeShelley(raw, build).bimap(e => new AssertionError(e.toString), _.header)
    )

  /** The block `h` forged in `slot`, its header and bytes. */
  private def made(h: Harness, slot: BigInt, build: ReferenceBuild): IO[(Header, Bytes)] =
    for
      forged <- forgedIn(h).map(_.filter(_.slot == slot))
      f <- IO.fromOption(forged.headOption)(new AssertionError(s"nothing forged in $slot"))
      raw <- h.raws.get.flatMap(r =>
        IO.fromOption(r.get(f.hash))(new AssertionError(s"no bytes of ${f.hash}"))
      )
      header <- headerOf(raw, build)
    yield (header, raw)

  /** The chain of the split, up to the adoption of `first` by our node: the pools, the slots, our
    * harness, `t` with what our pool held of it, the two blocks of the contested slot and our chain
    * before them, at the parent.
    */
  private final case class Split(
      battle: Battle,
      ours: Harness,
      t: Bytes,
      tId: Bytes,
      held: ConwayHeld,
      atParent: VolatileChain[MirrorState],
      first: (Header, Bytes),
      second: (Header, Bytes),
      extra: Ref[IO, Vector[ConwayHeld]]
  )

  private def split(build: ReferenceBuild)(using Handle[IO, NodeError]): IO[Split] =
    val ps = pools
    val ledger = ledgerOf(ps)
    val (t, tId) = TxKit.pay(1)
    for
      battle <- IO.fromOption(battleOf(ps))(new AssertionError("no slot battle in the range"))
      extra <- Ref.of[IO, Vector[ConwayHeld]](Vector.empty)
      ours <- harness(ps.ours, ledger, build = build, conwaySnapshots = Some(forcing(extra)))
      firstPool <- harness(ps.first, ledger, build = build)
      secondPool <- harness(ps.second, ledger, build = build)
      // our pool's block on genesis, the parent of both blocks of the contested slot
      _ <- ours.forger.step(battle.parent)
      parent <- made(ours, battle.parent, build)
      atParent <- ours.chain
      // each of the other pools holds the parent and `t`, and forges its block of the slot
      contesting = (h: Harness) =>
        for
          adopted <- h.follower.adoptForged(parent._1, parent._2)
          _ <- IO(assert(adopted.isInstanceOf[Follower.Adoption.Adopted], adopted.toString))
          added <- h.mempool.add(t, Source.Local)
          _ <- IO(assertEquals(added, Right(tId)))
          _ <- h.forger.step(battle.contested)
          block <- made(h, battle.contested, build)
        yield block
      first <- contesting(firstPool)
      second <- contesting(secondPool)
      // our pool takes `t` from a peer at the parent, then adopts `first`
      added <- ours.mempool.add(t, Source.Remote)
      pool <- ours.mempool.snapshot
      held <- IO.fromOption(pool.entries.collectFirst {
        case e @ Entry(Held.InConway(admitted), _, _, _) if e.id == tId =>
          ConwayHeld(admitted, e.measure)
      })(new AssertionError("t is not held"))
      adoptedFirst <- ours.follower.adoptForged(first._1, first._2)
    yield
      assertEquals(added, Right(tId))
      assertEquals(atParent.tipRef.map(_.hash), Some(parent._1.hash))
      Vector(first, second).foreach { (header, _) =>
        assertEquals(header.slot, battle.contested)
        assertEquals(header.prevHash, Some(parent._1.hash))
      }
      assertNotEquals(first._1.hash, second._1.hash)
      assert(adoptedFirst.isInstanceOf[Follower.Adoption.Adopted], adoptedFirst.toString)
      Split(battle, ours, t, tId, held, atParent, first, second, extra)

  /** The failures of a Conway refusal of the pool. */
  private def refusalOfPool(r: Either[Rejection, Bytes]): Vector[ConwayLedgerPredFailure[Conway]] =
    r match
      case Left(Rejection.ConwayRefused(_, failures)) => failures.toChain.toVector
      case other => fail(s"not a Conway refusal of the pool: $other")

  /** MEMPOOL's refusal of a transaction none of whose inputs is unspent, after which it checks
    * nothing else (`Conway/Rules/Mempool.hs` 112-121, cardano-ledger f649f975).
    */
  private val allSpent = Vector(
    ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](MempoolProblem.AllInputsSpent)
  )

  /** The inputs Conway's BBODY refused a block for as UTXO's `BadInputsUTxO`. */
  private def badInputsOfBlock(failure: BlockFailure): Vector[Set[TxIn]] = failure match
    case BlockFailure.ConwayBbody(refusal) =>
      refusal.failures.toChain.toVector.collect {
        case ConwayBbodyPredFailure.LedgersFailure(
              ShelleyLedgersPredFailure.LedgerFailure(
                ConwayLedgerPredFailure.ConwayUtxowFailure(
                  ConwayUtxowPredFailure.UtxoFailure(ConwayUtxoPredFailure.BadInputsUTxO(ins))
                )
              )
            ) =>
          ins.toSortedSet.toSet
      }
    case other => fail(s"not Conway's BBODY refusal: $other")

  /** After the switch to `second` and our block in the slot after it: the block is on `second`,
    * does not hold `t`, and was adopted; the pool holds `t` no more once it has caught up; a peer
    * that offers `t` again is refused as one whose inputs are all spent.
    */
  private def forgedWithout(s: Split, build: ReferenceBuild)(using
      Handle[IO, NodeError]
  ): IO[Unit] =
    for
      _ <- s.ours.forger.step(s.battle.next)
      forged <- forgedIn(s.ours).map(_.filter(_.slot == s.battle.next))
      chain <- s.ours.chain
      caughtUp <- syncedTo(s.ours, chain, build, Set.empty)
      pool <- s.ours.mempool.snapshot
      again <- s.ours.mempool.add(s.t, Source.Remote)
      stats <- s.ours.forger.stats.total
    yield
      assertEquals(
        forged.map(f => (f.prev, f.blockNo, f.txs.contains(s.tId))),
        Vector((Some(s.second._1.hash), BigInt(2), false)),
        "one block, on the second block of the slot, without t"
      )
      assertEquals(chain.tipRef.map(_.hash), forged.headOption.map(_.hash), "adopted")
      assertEquals(
        chain.blocks.map(_._1.hash).takeRight(2),
        Vector(s.second._1.hash) ++ forged.map(_.hash)
      )
      assertEquals(stats.forgedInvalid, 0L)
      assertEquals(caughtUp.map(_._1.id).filter(_ == s.tId), Vector.empty, "nothing left to drop")
      assertEquals(pool.entries.map(_.id), Vector.empty, "the pool holds nothing")
      assertEquals(refusalOfPool(again), allSpent, "offered again")

  private val builds = Vector(ReferenceBuild.Release11_1, ReferenceBuild.Leios)

  builds.foreach { build =>
    test(s"$build: the pool revalidated at each chain change holds t no more after the switch") {
      withHandle {
        for
          s <- split(build)
          atFirst <- s.ours.chain
          leftAtFirst <- syncedTo(s.ours, atFirst, build, Set(s.tId))
          poolAtFirst <- s.ours.mempool.snapshot
          switched <- s.ours.follower.adoptForged(s.second._1, s.second._2)
          atSecond <- s.ours.chain
          _ <- syncedTo(s.ours, atSecond, build, Set(s.tId))
          poolAtSecond <- s.ours.mempool.snapshot
          _ <- forgedWithout(s, build)
        yield
          // `t` leaves the pool as adopted with `first`, not as refused
          assertEquals(leftAtFirst, Vector.empty)
          assertEquals(poolAtFirst.entries.map(_.id), Vector.empty)
          assert(switched.isInstanceOf[Follower.Adoption.Adopted], switched.toString)
          assertEquals(
            atSecond.blocks.map(_._1.hash),
            s.atParent.blocks.map(_._1.hash) :+ s.second._1.hash,
            "first rolled back, second applied"
          )
          // the switch gives nothing back to the pool
          assertEquals(poolAtSecond.entries.map(_.id), Vector.empty)
      }
    }

    test(
      s"$build: a pool behind the chain, still holding t, gives the block on second none of it"
    ) {
      withHandle {
        for
          s <- split(build)
          switched <- s.ours.follower.adoptForged(s.second._1, s.second._2)
          // the watcher has run for neither block: the pool is at the parent and holds `t`
          lagging <- s.ours.mempool.snapshot
          _ <- forgedWithout(s, build)
        yield
          assert(switched.isInstanceOf[Follower.Adoption.Adopted], switched.toString)
          assertEquals(lagging.tipHash, s.atParent.tipRef.map(_.hash))
          assertEquals(lagging.entries.map(_.id), Vector(s.tId))
      }
    }

    test(s"$build: a pool at first when the switch comes refuses t again, and forges none of it") {
      withHandle {
        for
          s <- split(build)
          atFirst <- s.ours.chain
          _ <- syncedTo(s.ours, atFirst, build, Set(s.tId))
          switched <- s.ours.follower.adoptForged(s.second._1, s.second._2)
          // the pool has not seen the switch: a peer's `t` is judged on `first`
          offered <- s.ours.mempool.add(s.t, Source.Remote)
          behind <- s.ours.mempool.snapshot
          _ <- forgedWithout(s, build)
        yield
          assert(switched.isInstanceOf[Follower.Adoption.Adopted], switched.toString)
          assertEquals(behind.tipHash, Some(s.first._1.hash))
          assertEquals(refusalOfPool(offered), allSpent)
      }
    }

    test(
      s"$build: t offered again by a peer between the rollback and second is not forged on second"
    ) {
      withHandle {
        for
          s <- split(build)
          atFirst <- s.ours.chain
          _ <- syncedTo(s.ours, atFirst, build, Set(s.tId))
          // the pool back at the parent, as a watcher that saw the rollback before the block
          // that follows it would leave it, and `t` offered again there, where it applies
          _ <- syncedTo(s.ours, s.atParent, build, Set.empty)
          offered <- s.ours.mempool.add(s.t, Source.Remote)
          switched <- s.ours.follower.adoptForged(s.second._1, s.second._2)
          held <- s.ours.mempool.snapshot
          _ <- forgedWithout(s, build)
        yield
          assertEquals(offered, Right(s.tId))
          assert(switched.isInstanceOf[Follower.Adoption.Adopted], switched.toString)
          assertEquals(held.tipHash, s.atParent.tipRef.map(_.hash))
          assertEquals(held.entries.map(_.id), Vector(s.tId))
      }
    }

    test(
      s"$build: a block forced to hold t again is refused by our own rules, never served, and " +
        "its transactions leave the pool"
    ) {
      val (u, uId) = TxKit.pay(2)
      withHandle {
        for
          s <- split(build)
          switched <- s.ours.follower.adoptForged(s.second._1, s.second._2)
          atSecond <- s.ours.chain
          _ <- syncedTo(s.ours, atSecond, build, Set(s.tId))
          addedU <- s.ours.mempool.add(u, Source.Local)
          // the forger is made to take `t`, as admitted at the parent, before what the pool gives
          _ <- s.extra.set(Vector(s.held))
          _ <- s.ours.forger.step(s.battle.next)
          forged <- forgedIn(s.ours).map(_.filter(_.slot == s.battle.next))
          traces <- tracesIn(s.ours)
          events <- s.ours.seen
          after <- s.ours.chain
          served <- s.ours.raws.get
          pool <- s.ours.mempool.snapshot
          stats <- s.ours.forger.stats.total
        yield
          assert(switched.isInstanceOf[Follower.Adoption.Adopted], switched.toString)
          assertEquals(addedU, Right(uId))
          assertEquals(
            forged.map(f => (f.prev, f.txs)),
            Vector((Some(s.second._1.hash), Vector(s.tId, uId))),
            "the forced block, on second, holding t then u"
          )
          val hash = forged.map(_.hash)
          val refused = traces.collect {
            case ForgeTrace.ForgedInvalidBlock(slot, h, e) if slot == s.battle.next => (h, e)
          }
          assertEquals(refused.map(_._1), hash, "refused by our own rules")
          assertEquals(
            refused.flatMap((_, e) => badInputsOfBlock(e.failure)),
            Vector(Set(TestLedger.txIn(1))),
            "for t's spent input"
          )
          assertEquals(after.tipRef.map(_.hash), Some(s.second._1.hash), "the chain is unchanged")
          assertEquals(
            hash.filter(served.contains),
            Vector.empty,
            "never handed to the chain served"
          )
          assertEquals(
            events.collect { case ForgeEvent.Adopted(ref, _) if hash.contains(ref.hash) => ref },
            Vector.empty
          )
          assertEquals(stats.forgedInvalid, 1L)
          // the block's transactions leave the pool, valid or not (`removeTxsEvenIfValid`)
          assertEquals(pool.entries.map(_.id), Vector.empty)
      }
    }
  }
