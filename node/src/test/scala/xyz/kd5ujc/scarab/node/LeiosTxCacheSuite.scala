// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Ref}
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  EbClosureVerdict,
  OnTxValidated,
  TxState,
  ValidationInfo,
  VersionWord16,
  WhetherContinue
}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.rbHash
import xyz.kd5ujc.scarab.ledger.{
  EbAnnouncement as ReferencesAnnouncement,
  StorageError,
  TxIn,
  TxOut,
  Unsigned,
  WitnessCheck
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  DijkstraClosure,
  DijkstraLedgerPredFailure,
  DijkstraUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.era.{BothLevels, EraTx, Mismatch, PParams, Tx, TxLevel, Version}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, EbAnnouncement, Hash32, NewEpochState, SlotNo}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraState, Rejection}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosEb, MemoryUtxoStore, UtxoReadView}

/** The closure check with the node's LeiosTxCache (`validateEbClosure`, `LeiosVoting.hs:446-565` at
  * ouroboros-consensus 2416493b), on the testnet's recorded closure of 323 transactions
  * ([[RecordedLeiosClosure]]): a transaction the cache holds validated under the state's major
  * version (rc-2026w49's key, ouroboros-consensus a65b396b `Shelley/Leios.hs:221-223`) is
  * reapplied, without the static checks, and any other applied in full, as the reference's `decide`
  * takes them; what it validates in full is recorded, also the valid prefix of a closure that does
  * not apply; an evicted transaction is a miss again; and with every transaction cached the check
  * takes a fraction of the cold one. Its cases of the cold and warm checks, of another version and
  * of a closure that does not apply are the reference's own properties of `validateEbClosure`
  * (`prop_freshClosureFullyApplied`, `prop_secondLookReapplies`, `prop_otherProtVerRevalidates`,
  * `prop_recordsValidatedBeforeFailure`, `prop_stopsAtFirstFailure`,
  * `ouroboros-consensus/test/consensus-test/Test/LeiosVoting.hs:86-145` at 2416493b), and of what a
  * check validates and records, the reference's voting cases (`ouroboros-consensus-diffusion/
  * test/consensus-test/Test/Consensus/Leios/Voting.hs:113-222` at ee9649b0), here on the chain's
  * own transactions.
  */
class LeiosTxCacheSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: Duration = 5.minutes

  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] = IO(fail(error.message))

  private val r = RecordedLeiosClosure

  private lazy val state: DijkstraState = tickedOf(r.seeded)

  /** `nes` ticked to the recorded closure's slot. */
  private def tickedOf(nes: NewEpochState[Dijkstra]): DijkstraState =
    LeiosClosureCheck
      .ticked(
        r.env.rules,
        nes,
        SlotNo.fromBigInt(r.slot).fold(e => fail(e.toString), identity)
      )
      .fold(e => fail(e.toString), identity)

  // The W49 state and W44 payments are independent captures. Each replay announces the
  // exact test body, including a body whose witness a negative case deliberately alters.
  private def announced(on: DijkstraState, refs: Bytes): (EbPoint, DijkstraState) =
    val hash = EbHash.fromBytes(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(refs))
    val slot = SlotNo.fromBigInt(r.slot).fold(e => fail(e.toString), identity)
    val header = Hash32.fromBytes(rbHash(1).bytes).fold(e => fail(e.toString), identity)
    val record = EbAnnouncement(ReferencesAnnouncement(hash, refs.size.toLong), slot, header, false)
    EbPoint(Word64.clamped(r.slot), hash) -> on.withAnnouncement(record)

  private lazy val protVer: VersionWord16 = LeiosClosureCheck.protVerOf(state)

  /** Another major version of the same protVer, two below: a key of its own at rc-2026w49. */
  private def other(v: VersionWord16): VersionWord16 =
    VersionWord16.toVersionWord16(Version.mkVersion(v.value - 2).getOrElse(fail(s"$v")))

  test("the cache's key is the major version: a tag under another of the same protVer is a miss") {
    val v10 = VersionWord16.toVersionWord16(Version.lit(10))
    val v12 = VersionWord16.toVersionWord16(Version.lit(12))
    // `== SJust (TxValidated protocolVersion)`, `Leios/Voting.hs:513-515` at ouroboros-consensus
    // ee9649b0, where 2416493b compared the protVer
    assertEquals(
      LeiosClosureCheck.Step.of(Some(TxState.Validated(v12)), v12),
      LeiosClosureCheck.Step.Reapply
    )
    assertEquals(
      LeiosClosureCheck.Step.of(Some(TxState.Validated(v10)), v12),
      LeiosClosureCheck.Step.Apply
    )
    assertEquals(
      LeiosClosureCheck.Step.of(Some(TxState.Inserted(())), v12),
      LeiosClosureCheck.Step.Apply
    )
    assertEquals(LeiosClosureCheck.Step.of(None, v12), LeiosClosureCheck.Step.Apply)
  }

  /** Transaction 6 of the closure (no auxiliary data, so its bytes end with its one key witness's
    * signature, then `null` and `true`) with the signature's last byte flipped: its body, and so
    * its balance and inputs, unchanged, only its witness wrong, which is a static check.
    */
  private lazy val forged: (LeiosTxHash, Bytes) =
    val raw = r.stored(6)._2
    assertEquals(raw.drop(raw.size - 2), Bytes.fromArray(Array(0xf6.toByte, 0xf5.toByte)))
    val at = raw.size - 3
    val flipped = raw.lift(at).fold(fail("no signature byte"))(b => (b ^ 1).toByte)
    val altered = raw.take(at) ++ Bytes.fromArray(Array(flipped)) ++ raw.drop(at + 1)
    LeiosEb.hashTx(altered) -> altered

  private def withForged: Vector[(LeiosTxHash, Bytes)] = r.stored.updated(6, forged)

  /** A cache that holds the body of `closure` at the recorded point, and those of its transactions
    * in `applied` landed there, validated under `under`.
    */
  private def cacheOf(
      closure: Vector[(LeiosTxHash, Bytes)],
      applied: Vector[LeiosTxHash],
      under: VersionWord16
  ): IO[LeiosTxCache[IO]] =
    val body = LeiosEb.of(NonEmptyVector.fromVectorUnsafe(closure.map(_._2)))
    for
      cache <- LeiosTxCache.create[IO]
      _ <- cache.insertBody(pointOf(closure), body)
      _ <- cache.insertLandedTxs(
        pointOf(closure),
        offsets(closure).filter((_, h) => applied.contains(h)),
        TxState.Validated(under)
      )
    yield cache

  /** The point of the endorser block that lists `closure`, at the recorded closure's slot. */
  private def pointOf(closure: Vector[(LeiosTxHash, Bytes)]): EbPoint =
    announced(state, EbReferencesOf(closure))._1

  /** The transactions of `closure`, each with its offset in the body that lists them. */
  private def offsets(closure: Vector[(LeiosTxHash, Bytes)]): Vector[(Int, LeiosTxHash)] =
    closure.zipWithIndex.map { case ((h, _), off) => off -> h }

  /** The check of `closure` with `cache`; with `witnesses`, its witness signatures verified in
    * parallel first and handed to the rules by that cache, as the node runs it; telling
    * `onTxValidated` of each transaction that validated, on the state `on`.
    */
  private def check(
      closure: Vector[(LeiosTxHash, Bytes)],
      cache: LeiosTxCache[IO],
      witnesses: Option[VerificationCache] = None,
      onTxValidated: OnTxValidated[IO] = _ => IO.pure(WhetherContinue.ContinueValidating),
      on: DijkstraState = state
  ): IO[EbClosureVerdict[Rejection | EbRefusal, Nothing]] =
    val refs = EbReferencesOf(closure)
    val (point, announcingState) = announced(on, refs)
    LeiosClosureCheck.validateEbClosure[IO](
      refs,
      closure,
      None,
      cache,
      witnesses.fold((_: Vector[WitnessCheck]) => IO.unit)(_.warmWitnesses[IO]),
      point,
      announcingState,
      witnesses.fold(r.env)(w => r.env.copy(verdicts = w)),
      onTxValidated
    )

  private def validated(cache: LeiosTxCache[IO], closure: Vector[(LeiosTxHash, Bytes)]) =
    cache.lookup.map(look => closure.map(e => look(e._1)))

  private def refusedWitness(v: EbClosureVerdict[Rejection | EbRefusal, ?]): Unit = v match
    case EbClosureVerdict.Invalid(EbRefusal.TxInvalid(_, failures)) =>
      assert(
        failures.exists {
          case DijkstraLedgerPredFailure.DijkstraUtxowFailure(
                DijkstraUtxowPredFailure.InvalidWitnessesUTXOW(_)
              ) =>
            true
          case _ => false
        },
        s"$failures"
      )
    case other => fail(s"not a refused witness: $other")

  test(
    "a cold check validates every transaction in full and records them; the next reapplies all"
  ) {
    for
      cache <- cacheOf(r.stored, Vector.empty, protVer)
      cold <- check(r.stored, cache)
      held <- validated(cache, r.stored)
      warm <- check(r.stored, cache)
    yield
      assertEquals(cold, EbClosureVerdict.Valid(0, 323))
      assertEquals(held, Vector.fill(323)(Some(TxState.Validated(protVer))))
      assertEquals(warm, EbClosureVerdict.Valid(323, 0))
  }

  test("tags under another major version send every transaction back through the full check") {
    cacheOf(r.stored, r.stored.map(_._1), other(protVer))
      .flatMap(check(r.stored, _))
      .map(v => assertEquals(v, EbClosureVerdict.Valid(0, 323)))
  }

  test(
    "a hit is reapplied without the static checks; a miss, or a hit of another version, is not"
  ) {
    val all = withForged.map(_._1)
    for
      hit <- cacheOf(withForged, all, protVer).flatMap(check(withForged, _))
      // the forged one untagged, every other one a hit
      miss <- cacheOf(withForged, all.filterNot(_ == forged._1), protVer)
        .flatMap(check(withForged, _))
      otherVersion <- cacheOf(withForged, all, other(protVer)).flatMap(check(withForged, _))
    yield
      // reapplyTx checks no witness: the reference's verdict on a closure its cache holds whole
      assertEquals(hit, EbClosureVerdict.Valid(323, 0))
      refusedWitness(miss)
      refusedWitness(otherVersion)
  }

  test("a closure that does not apply records the valid prefix it validated, and no more") {
    for
      cache <- cacheOf(withForged, Vector.empty, protVer)
      verdict <- check(withForged, cache)
      held <- validated(cache, withForged)
    yield
      refusedWitness(verdict)
      assertEquals(held.take(6), Vector.fill(6)(Some(TxState.Validated(protVer))))
      assertEquals(held.drop(6), Vector.fill(317)(None))
  }

  test(
    "a check tells of each transaction once it validated, and told to stop records that one too"
  ) {
    // `next` (ouroboros-consensus ee9649b0 `ouroboros-consensus-cardano/src/shelley/Ouroboros/
    // Consensus/Shelley/Leios.hs:290-294`): `onTxValidated` after each transaction, with how it
    // validated, the summary of a stop holding it; `recordTxCache` on any end (`Leios/Voting.hs:
    // 455-457`)
    def telling(stopAt: Int): IO[(Ref[IO, Vector[ValidationInfo]], OnTxValidated[IO])] =
      Ref
        .of[IO, Vector[ValidationInfo]](Vector.empty)
        .map(told =>
          told -> (info =>
            told
              .updateAndGet(_ :+ info)
              .map(so =>
                if so.size < stopAt then WhetherContinue.ContinueValidating
                else WhetherContinue.StopValidating
              )
          )
        )
    val hashes = r.stored.map(_._1)
    for
      (all, goOn) <- telling(Int.MaxValue)
      whole <- cacheOf(r.stored, Vector.empty, protVer).flatMap(check(r.stored, _, None, goOn))
      wholeTold <- all.get
      (told, stop) <- telling(10)
      // the first three held already: reapplied, then seven validated in full to the stop
      cache <- cacheOf(r.stored, hashes.take(3), protVer)
      stopped <- check(r.stored, cache, None, stop)
      stoppedTold <- told.get
      held <- validated(cache, r.stored)
      again <- check(r.stored, cache)
      // told to stop after the last of a valid closure: no verdict, and all of it recorded
      (_, atLast) <- telling(323)
      last <- cacheOf(r.stored, Vector.empty, protVer)
      lastStopped <- check(r.stored, last, None, atLast)
      lastHeld <- validated(last, r.stored)
    yield
      assertEquals(whole, EbClosureVerdict.Valid(0, 323))
      assertEquals(wholeTold, hashes.map(ValidationInfo.Applied(_)))
      assertEquals(stopped, EbClosureVerdict.Stopped)
      assertEquals(
        stoppedTold,
        hashes.take(3).map(ValidationInfo.Reapplied(_)) ++
          hashes.slice(3, 10).map(ValidationInfo.Applied(_))
      )
      assertEquals(held.take(10), Vector.fill(10)(Some(TxState.Validated(protVer))))
      assertEquals(held.drop(10), Vector.fill(313)(None))
      // validating it again reapplies what the stopped check validated
      assertEquals(again, EbClosureVerdict.Valid(10, 313))
      assertEquals(lastStopped, EbClosureVerdict.Stopped)
      assertEquals(lastHeld, Vector.fill(323)(Some(TxState.Validated(protVer))))
  }

  test("a closure declared past the bytes' limit is refused where its bytes pass it, not before") {
    // no `EbReBuilderInitError` of the declared sizes (`ReBuilder.hs:129-136`, cardano-ledger
    // 8261c3ff): `validateBlockLimits` refuses the fourth transaction, and the three before it are
    // recorded. The reference's case is "an endorser block whose transactions take more than one
    // may hold" (`Test/Consensus/Leios/Voting.hs`, ouroboros-consensus ee9649b0)
    val sizes = r.stored.map(_._2.size.toLong)
    val limit = sizes.take(3).sum
    val dp = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraEraPParams.dijkstra
    val lowered = PParams
      .lensHKD[Dijkstra]
      .andThen(dp.hkdMaxEndorserBlockTxsSizeL[cats.Id])
      .replace(Unsigned.wrapping[Unsigned.Width.W32](BigInt(limit)))
    val ls = r.seeded.es.ls
    val gov = ls.utxo.gov.copy[Dijkstra](cgsCurPParams = lowered(ls.utxo.gov.cgsCurPParams))
    val nes = r.seeded.copy[Dijkstra](es =
      r.seeded.es.copy[Dijkstra](ls = ls.copy[Dijkstra](utxo = ls.utxo.copy[Dijkstra](gov = gov)))
    )
    for
      cache <- cacheOf(r.stored, Vector.empty, protVer)
      verdict <- check(r.stored, cache, on = tickedOf(nes))
      held <- validated(cache, r.stored)
    yield
      assertEquals(
        verdict,
        EbClosureVerdict.Invalid(EbRefusal.TxsSizeTooBig(Mismatch(sizes.take(4).sum, limit)))
      )
      assertEquals(held.take(3), Vector.fill(3)(Some(TxState.Validated(protVer))))
      assertEquals(held.drop(3), Vector.fill(320)(None))
  }

  // "the node validates no transaction of an endorser block with one that does not decode"
  // (`Test/Consensus/Leios/Voting.hs`, ouroboros-consensus ee9649b0)
  test("a closure with a last transaction that does not decode validates and records none") {
    val garbage = Bytes.fromArray(Array.fill(40)(0xff.toByte))
    val closure = r.stored.take(5) :+ (LeiosEb.hashTx(garbage) -> garbage)
    for
      told <- Ref[IO].of(0)
      cache <- cacheOf(closure, Vector.empty, protVer)
      verdict <- check(
        closure,
        cache,
        onTxValidated = _ => told.update(_ + 1).as(WhetherContinue.ContinueValidating)
      )
      held <- validated(cache, closure)
      times <- told.get
    yield
      verdict match
        case EbClosureVerdict.Invalid(EbRefusal.UndecodableTx(tx, _)) =>
          assertEquals(tx, closure.last._1)
        case other => fail(s"not undecodable: $other")
      assertEquals(held, Vector.fill(6)(None))
      assertEquals(times, 0)
  }

  test(
    "witnesses verified in parallel ahead of the application: the same verdicts, each one taken"
  ) {
    VerificationCache.resource[IO](xyz.kd5ujc.scarab.protocol.StateLayout.Leios, 4).use {
      witnesses =>
        for
          parallel <- cacheOf(r.stored, Vector.empty, protVer).flatMap(
            check(r.stored, _, Some(witnesses))
          )
          taken = (witnesses.witnessStats.hits.sum, witnesses.witnessStats.misses.sum)
          forgedParallel <- cacheOf(withForged, Vector.empty, protVer).flatMap(
            check(withForged, _, Some(witnesses))
          )
          forgedSerial <- cacheOf(withForged, Vector.empty, protVer).flatMap(check(withForged, _))
          // a hit is reapplied and checks no witness: none of its signatures is verified ahead
          before = witnesses.warmedStats.misses.sum
          _ <- cacheOf(r.stored, r.stored.map(_._1), protVer).flatMap(
            check(r.stored, _, Some(witnesses))
          )
          after = witnesses.warmedStats.misses.sum
        yield
          assertEquals(parallel, EbClosureVerdict.Valid(0, 323))
          // every one of the 323 key witnesses the rules asked for was there, none computed again
          assertEquals(taken, (323L, 0L))
          refusedWitness(forgedParallel)
          assertEquals(forgedParallel, forgedSerial)
          assertEquals(after, before)
    }
  }

  /** The recorded state without the outputs of it the closure spends, and those outputs. */
  private lazy val split: (DijkstraState, Map[TxIn, TxOut]) =
    val txs = DijkstraClosure
      .resolveLeiosClosure(r.point.hash, Some(r.stored))
      .fold(e => fail(e.toString), _.map(_._2))
    val inputs = MirrorDijkstra.inputs(txs)
    val held = state.utxo
    // the closure also spends outputs earlier transactions of it make, which no state holds
    val spent = inputs.iterator.flatMap(i => held.get(i).map(i -> _)).toMap
    assert(spent.nonEmpty, "the state holds outputs the closure spends")
    (
      state.withUtxo(
        held.copy(diff = held.diff -- spent.keySet, resident = held.resident -- spent.keySet)
      ),
      spent
    )

  /** A storage error raised as an exception, so that a test can tell the check's own failure. */
  private final case class Stopped(error: StorageError) extends Exception

  /** `under`, whose reads signal `reading` and then wait for `release`. */
  private final class Gated(
      under: UtxoReadView[IO],
      reading: Deferred[IO, Unit],
      release: Deferred[IO, Unit]
  ) extends UtxoReadView[IO]:
    def read(keys: Iterable[TxIn])(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] =
      reading.complete(()) *> release.get *> under.read(keys)
    def stamp(using Raise[IO, StorageError]): IO[Long] = under.stamp
    def all(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] = under.all
    def select(keep: TxOut => Boolean)(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] =
      under.select(keep)
    def selectAddresses(addresses: Set[Bytes])(using
        Raise[IO, StorageError]
    ): IO[Map[TxIn, TxOut]] = under.selectAddresses(addresses)

  test(
    "the steps are decided on the cache as it is once the outputs are read, as the reference reads it"
  ) {
    val (stripped, spent) = split
    val (point, announcingState) = announced(stripped, EbReferencesOf(r.stored))
    VerificationCache.resource[IO](xyz.kd5ujc.scarab.protocol.StateLayout.Leios, 4).use {
      witnesses =>
        for
          store <- MemoryUtxoStore[IO]
          _ <- store.write(spent.view.mapValues(Some(_)).toMap, 0L)
          reading <- Deferred[IO, Unit]
          release <- Deferred[IO, Unit]
          cache <- cacheOf(r.stored, Vector.empty, protVer)
          running <- LeiosClosureCheck
            .validateEbClosure[IO](
              EbReferencesOf(r.stored),
              r.stored,
              Some(Gated(store, reading, release)),
              cache,
              witnesses.warmWitnesses[IO],
              point,
              announcingState,
              r.env.copy(verdicts = witnesses),
              _ => IO.pure(WhetherContinue.ContinueValidating)
            )
            .start
          _ <- IO.race(reading.get, running.joinWithNever).flatMap {
            case Left(()) => IO.unit
            case Right(verdict) =>
              IO(fail(s"closure check ended before reading the UTxO: $verdict"))
          }
          // tagged while the outputs are read, after the warming chose what to verify ahead
          _ <- cache.insertLandedTxs(
            pointOf(r.stored),
            offsets(r.stored).take(1),
            TxState.Validated(protVer)
          )
          _ <- release.complete(())
          verdict <- running.joinWithNever
        yield assertEquals(verdict, EbClosureVerdict.Valid(1, 322))
    }
  }

  test("a failed read of the outputs ends the check while other warming holds every permit") {
    given Raise[IO, StorageError] with
      def functor = cats.Functor[IO]
      def raise[E <: StorageError, A](error: E): IO[A] = IO.raiseError(Stopped(error))
    val (stripped, _) = split
    val (point, announcingState) = announced(stripped, EbReferencesOf(r.stored))
    // the cache's one permit, whose waits trip a latch: a warming chunk has come to wait for it
    val waiting = new java.util.concurrent.CountDownLatch(1)
    val permits = new java.util.concurrent.Semaphore(1):
      override def acquire(): Unit =
        waiting.countDown()
        super.acquire()
    val witnesses = VerificationCache.unsafe(1, running = Some(permits))
    // fails only once the check's warming waits behind the held permit
    val failing = new UtxoReadView[IO]:
      def read(keys: Iterable[TxIn])(using
          raise: Raise[IO, StorageError]
      ): IO[Map[TxIn, TxOut]] =
        IO.blocking(waiting.await()) *> raise.raise(StorageError.DatabaseInUse("the test's store"))
      def stamp(using Raise[IO, StorageError]): IO[Long] = IO.pure(0L)
      def all(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] = IO.pure(Map.empty)
      def select(keep: TxOut => Boolean)(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] =
        IO.pure(Map.empty)
      def selectAddresses(addresses: Set[Bytes])(using
          Raise[IO, StorageError]
      ): IO[Map[TxIn, TxOut]] = IO.pure(Map.empty)
    for
      ended <- IO
        .delay(assert(permits.tryAcquire(), "the test holds the permit"))
        .bracket { _ =>
          cacheOf(r.stored, Vector.empty, protVer).flatMap(cache =>
            LeiosClosureCheck
              .validateEbClosure[IO](
                EbReferencesOf(r.stored),
                r.stored,
                Some(failing),
                cache,
                witnesses.warmWitnesses[IO],
                point,
                announcingState,
                r.env.copy(verdicts = witnesses),
                _ => IO.pure(WhetherContinue.ContinueValidating)
              )
              .attempt
          )
        }(_ => IO.delay(permits.release()))
      free <- IO.delay(permits.availablePermits())
    yield
      ended match
        case Left(Stopped(StorageError.DatabaseInUse(_))) => ()
        case other                                        => fail(s"not the store's error: $other")
      // the cancelled wait took no permit: the cache warms at its full parallelism again
      assertEquals(free, 1)
  }

  /** The recorded closure decoded. */
  private lazy val decoded: Vector[(Int, LeiosTxHash, Tx[TxLevel.Top, Dijkstra])] =
    DijkstraClosure
      .resolveLeiosClosure(r.point.hash, Some(r.stored))
      .fold(e => fail(e.toString), _.zipWithIndex.map { case ((h, tx), off) => (off, h, tx) })

  /** Pre-validation of `closure` on the recorded state at the closure's slot, with `cache`, after
    * the cache records its transactions as fetched, as the arrival does before it offers them; the
    * events it traced.
    */
  private def prevalidated(
      closure: Vector[(LeiosTxHash, Bytes)],
      cache: LeiosTxCache[IO],
      store: Option[UtxoReadView[IO]] = None,
      on: DijkstraState = state
  ): IO[Vector[LeiosKernelEvent[Nothing]]] =
    Ref
      .of[IO, Vector[LeiosKernelEvent[Nothing]]](Vector.empty)
      .flatMap(events =>
        cache.insertLandedTxs(
          pointOf(closure),
          offsets(closure),
          TxState.Inserted(())
        ) *> LeiosPrevalidation
          .prevalidateOn[IO](
            LeiosPrevalidation.Work(store, cache, 4, e => events.update(_ :+ e)),
            LeiosPrevalidation.Arrived(
              pointOf(closure),
              closure.zipWithIndex.map { case ((h, raw), off) => (off, h, raw) }
            ),
            LeiosPrevalidation.Base(on, r.env, protVer),
            Duration.Zero
          ) *> events.get
      )

  test("the recorded closure's independent transactions: 296 of 323, 27 spend another's output") {
    // the fixture's own structure: 27 transactions spend an output of an earlier one of the closure,
    // which an input names by its body's id, not by the hash an endorser block lists it by
    val ids = decoded
      .map((_, _, tx) =>
        EraTx.dijkstra.bodyOf
          .id[TxLevel.Top](EraTx.dijkstra.body[TxLevel.Top](tx)(using BothLevels.Top))(using
            EraTx.dijkstra.bodyOf.top
          )
      )
      .toSet
    val dependent =
      decoded.filter((_, _, tx) => MirrorDijkstra.inputs(Vector(tx)).exists(i => ids(i.id)))
    assertEquals(dependent.size, 27)
    assertEquals(LeiosPrevalidation.independent(decoded, state.utxo).size, 296)
    assert(
      LeiosPrevalidation.independent(dependent, state.utxo).isEmpty,
      "no transaction fed by the closure is independent"
    )
  }

  test(
    "pre-validation tags the independent transactions that pass; the check reapplies those, same verdict"
  ) {
    for
      cache <- cacheOf(r.stored, Vector.empty, protVer)
      events <- prevalidated(r.stored, cache)
      held <- validated(cache, r.stored)
      verdict <- check(r.stored, cache)
    yield
      assertEquals(held.count(_.contains(TxState.Validated(protVer))), 296)
      // the 27 fed by the closure are left as they were, for the check to validate in full
      assertEquals(verdict, EbClosureVerdict.Valid(296, 27))
      events match
        case Vector(LeiosKernelEvent.TxsPrevalidated(p, offered, independent, tagged, _)) =>
          assertEquals((p, offered, independent, tagged), (pointOf(r.stored), 323, 296, 296))
        case other => fail(s"not one TxsPrevalidated: $other")
  }

  test("a forged transaction is not tagged, and the check refuses the closure as it does without") {
    for
      cache <- cacheOf(withForged, Vector.empty, protVer)
      _ <- prevalidated(withForged, cache)
      look <- cache.lookup
      verdict <- check(withForged, cache)
      plain <- cacheOf(withForged, Vector.empty, protVer).flatMap(check(withForged, _))
    yield
      // its signature fails, so pre-validation leaves it as the cache held it: not validated
      assert(
        !look(forged._1).contains(TxState.Validated(protVer)),
        "the forged transaction is not tagged"
      )
      refusedWitness(verdict)
      assertEquals(verdict, plain)
  }

  test("a reply whose endorser block was evicted while it waited is not validated at all") {
    for
      cache <- cacheOf(r.stored, Vector.empty, protVer)
      _ <- cache.evictOlderThan(Word64.clamped(r.slot + 1))
      events <- prevalidated(r.stored, cache)
      held <- validated(cache, r.stored)
    yield
      assertEquals(held, Vector.fill(323)(None))
      events match
        case Vector(LeiosKernelEvent.TxsPrevalidated(_, offered, independent, tagged, _)) =>
          assertEquals((offered, independent, tagged), (323, 0, 0))
        case other => fail(s"not one TxsPrevalidated: $other")
  }

  test("tags count only what the cache newly holds: none once evicted, none already held") {
    val (p, txs) = (pointOf(r.stored), offsets(r.stored))
    for
      cache <- cacheOf(r.stored, Vector.empty, protVer)
      first <- cache.insertValidatedCounted(p, txs.take(10), protVer)
      again <- cache.insertValidatedCounted(p, txs.take(20), protVer)
      // evicted between the validation and the tagging
      _ <- cache.evictOlderThan(Word64.clamped(r.slot + 1))
      evicted <- cache.insertValidatedCounted(p, txs, protVer)
    yield assertEquals((first, again, evicted), (10, 10, 0))
  }

  test("a failed read of the outputs pre-validates nothing and says why") {
    val (stripped, _) = split
    val failing = new UtxoReadView[IO]:
      def read(keys: Iterable[TxIn])(using
          raise: Raise[IO, StorageError]
      ): IO[Map[TxIn, TxOut]] = raise.raise(StorageError.DatabaseInUse("the test's store"))
      def stamp(using Raise[IO, StorageError]): IO[Long] = IO.pure(0L)
      def all(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] = IO.pure(Map.empty)
      def select(keep: TxOut => Boolean)(using Raise[IO, StorageError]): IO[Map[TxIn, TxOut]] =
        IO.pure(Map.empty)
      def selectAddresses(addresses: Set[Bytes])(using
          Raise[IO, StorageError]
      ): IO[Map[TxIn, TxOut]] = IO.pure(Map.empty)
    for
      cache <- cacheOf(r.stored, Vector.empty, protVer)
      events <- prevalidated(r.stored, cache, Some(failing), stripped)
      held <- validated(cache, r.stored)
    yield
      assertEquals(held.count(_.contains(TxState.Validated(protVer))), 0)
      events match
        case Vector(
              LeiosKernelEvent.PrevalidationSkipped(_, LeiosPrevalidation.Skip.Store(_))
            ) =>
          ()
        case other => fail(s"not a store skip: $other")
  }

  test("only a block of the tip's epoch is pre-validated, at its slot or the tip's") {
    val g = r.env.rules.geometry
    val epoch = g.epochOf(r.slot)
    val first = g.firstSlot(epoch)
    val last = g.firstSlot(epoch + 1) - 1
    // the tip before the block or at it: the block's slot; the tip past it: the tip's
    assertEquals(LeiosPrevalidation.slotFor(g, first, first + 10), Right(first + 10))
    assertEquals(LeiosPrevalidation.slotFor(g, first + 10, first + 10), Right(first + 10))
    assertEquals(LeiosPrevalidation.slotFor(g, first + 20, first + 10), Right(first + 20))
    // a block announced at the epoch's last slot, by the tip
    assertEquals(LeiosPrevalidation.slotFor(g, last, last), Right(last))
    // a tip of the epoch before and a tip of the epoch after
    assertEquals(
      LeiosPrevalidation.slotFor(g, first - 1, first + 10),
      Left(LeiosPrevalidation.Skip.OtherEpoch(epoch - 1, epoch))
    )
    assertEquals(
      LeiosPrevalidation.slotFor(g, last + 1, first + 10),
      Left(LeiosPrevalidation.Skip.OtherEpoch(epoch + 1, epoch))
    )
  }

  test("a transaction only the mempool held and a fetched one: applied and unapplied") {
    for
      cache <- cacheOf(r.stored, Vector(r.stored(0)._1), protVer)
      _ <- cache.insertLandedTxs(
        pointOf(r.stored),
        offsets(r.stored).slice(1, 2),
        TxState.Inserted(())
      )
      look <- cache.lookup
    yield
      assertEquals(look(r.stored(0)._1), Some(TxState.Validated(protVer)))
      assertEquals(look(r.stored(1)._1), Some(TxState.Inserted(())))
      assertEquals(look(r.stored(2)._1), None)
      assertEquals(
        LeiosClosureCheck.Step.of(look(r.stored(1)._1), protVer),
        LeiosClosureCheck.Step.Apply
      )
  }

  test("a transaction recorded as applied stays so when a write lands it again") {
    for
      cache <- cacheOf(r.stored, Vector(r.stored(0)._1), protVer)
      _ <- cache.insertLandedTxs(
        pointOf(r.stored),
        offsets(r.stored).take(2),
        TxState.Inserted(())
      )
      look <- cache.lookup
    yield assertEquals(
      r.stored.take(2).map(t => look(t._1)),
      Vector(Some(TxState.Validated(protVer)), Some(TxState.Inserted(())))
    )
  }

  test("evicting the point prunes the cache: its transactions are misses again") {
    for
      cache <- cacheOf(r.stored, r.stored.map(_._1), protVer)
      _ <- cache.evictOlderThan(Word64.clamped(r.slot + 1))
      held <- validated(cache, r.stored)
      index <- cache.snapshot
      verdict <- check(r.stored, cache)
    yield
      assertEquals(held, Vector.fill(323)(None))
      assertEquals(index.pointState.size, 0)
      // evicted past the endorser block's slot: the check records nothing it cannot track
      assertEquals(verdict, EbClosureVerdict.Valid(0, 323))
  }

  test("benchmark: the recorded closure's check with a warm cache takes well under a second") {
    val runs = 5
    def timed[A](io: IO[A]): IO[(FiniteDuration, A)] =
      IO.monotonic.flatMap(t0 => io.flatMap(a => IO.monotonic.map(t1 => (t1 - t0, a))))
    def best(io: IO[EbClosureVerdict[Rejection | EbRefusal, Nothing]]) =
      (1 to runs).toVector.traverse(_ => timed(io)).map(rs => (rs.map(_._1).min, rs.map(_._2)))
    for
      (cold, coldVerdicts) <- best(
        cacheOf(r.stored, Vector.empty, protVer).flatMap(check(r.stored, _))
      )
      (warm, warmVerdicts) <- best(
        cacheOf(r.stored, r.stored.map(_._1), protVer).flatMap(check(r.stored, _))
      )
      (parallel, parallelVerdicts) <- VerificationCache
        .resource[IO](xyz.kd5ujc.scarab.protocol.StateLayout.Leios, 4)
        .use(w =>
          best(cacheOf(r.stored, Vector.empty, protVer).flatMap(check(r.stored, _, Some(w))))
        )
      _ <- IO.println(
        f"LeiosTxCacheSuite: 323 transactions, cold ${cold.toMicros / 1000.0}%.1f ms, " +
          f"cold with witnesses on 4 threads ${parallel.toMicros / 1000.0}%.1f ms, " +
          f"warm ${warm.toMicros / 1000.0}%.1f ms, ${cold.toNanos.toDouble / warm.toNanos}%.1fx"
      )
    yield
      assertEquals(coldVerdicts.distinct, Vector(EbClosureVerdict.Valid(0, 323)))
      assertEquals(parallelVerdicts.distinct, Vector(EbClosureVerdict.Valid(0, 323)))
      assertEquals(warmVerdicts.distinct, Vector(EbClosureVerdict.Valid(323, 0)))
      assert(warm < 1.second, s"warm $warm")
      assert(warm < cold, s"warm $warm, cold $cold")
  }
