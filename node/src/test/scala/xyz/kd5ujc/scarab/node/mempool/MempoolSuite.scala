// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.data.NonEmptyVector
import xyz.kd5ujc.scarab.ledger.state.Network
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.node.assertions.{Assertions, Collecting, Property}
import xyz.kd5ujc.scarab.network.Settled
import xyz.kd5ujc.scarab.node.mempool.LocalSubmission.message
import xyz.kd5ujc.scarab.ledger.TestGeometry
import cats.effect.{IO, Ref}
import java.time.Instant
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.EpochGeometry
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.codec.Rational
import munit.{CatsEffectSuite, ScalaCheckSuite}
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{Conway, NewEpochState}
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure

import TestLedger.*
import Capacity.fits

/** Real transaction bytes over a synthetic Conway ledger. */
object TxKit:
  /** `n` as a `MempoolCapacityBytesOverride`, which is a `Word32`. */
  def word32(n: Long): xyz.kd5ujc.scarab.network.Word32 =
    xyz.kd5ujc.scarab.network.Word32
      .fromLong(n)
      .getOrElse(munit.Assertions.fail(s"$n is not a Word32"))

  // the same keys on every run: `EraMempoolSuite` holds the states its payments leave to a
  // recording (`fixtures/pre-conway-flat-rules`), and a state holds the keys' addresses
  val alice: Key = key(0x61.toByte)
  val bob: Key = key(0x62.toByte)
  val ada: BigInt = 1000000

  val env: MempoolEnv =
    MempoolEnv(
      LedgerGlobals(
        Supply,
        1000,
        Rational(1, 20),
        network = Network.Testnet,
        systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
        updateQuorum = xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(2L),
        alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
        kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
      ),
      EpochGeometry(
        Instant.EPOCH,
        1000,
        epochLength = TestGeometry.slots(1000),
        securityParam = TestGeometry.k(5),
        activeSlotsCoeff = TestGeometry.f("0.5")
      ),
      xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
      xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
    )

  def head(major: Int, n: BigInt): Vector[Byte] =
    if n < 24 then Vector(((major << 5) | n.toInt).toByte)
    else if n < 256 then Vector(((major << 5) | 24).toByte, n.toByte)
    else if n < 65536 then Vector(((major << 5) | 25).toByte, (n >> 8).toByte, n.toByte)
    else if n < (BigInt(1) << 32) then
      ((major << 5) | 26).toByte +: Vector(24, 16, 8, 0).map(s => (n >> s).toByte)
    else
      ((major << 5) | 27).toByte +: Vector(56, 48, 40, 32, 24, 16, 8, 0).map(s => (n >> s).toByte)
  def bstr(b: Bytes): Vector[Byte] = head(2, b.size) ++ b.value

  /** A signed Conway transaction `[body, witnesses, true, null]` and its id.
    *
    * @param bootstraps
    *   bootstrap witnesses `[vkey, signature, chain code, attributes]`: each key signs the body,
    *   with the chain code and attributes given.
    * @param invalidBootstraps
    *   the indexes of `bootstraps` whose key signs other bytes than the body's hash, so that the
    *   signature does not verify.
    */
  def tx(
      inputs: Vector[TxIn],
      outputs: Vector[(Address, BigInt)],
      fee: BigInt,
      signers: Vector[Key],
      valid: Boolean = true,
      votes: Vector[Byte] = Vector.empty,
      referenceScript: Option[(ScriptKind, Bytes)] = None,
      expires: Option[BigInt] = None,
      exUnits: Option[(BigInt, BigInt)] = None,
      certificates: Vector[Byte] = Vector.empty,
      referenceInputs: Vector[TxIn] = Vector.empty,
      bootstraps: Vector[(Key, Bytes, Bytes)] = Vector.empty,
      invalidBootstraps: Set[Int] = Set.empty
  ): (Bytes, Bytes) =
    def inputList(of: Vector[TxIn]): Vector[Byte] =
      head(4, of.size) ++ of.flatMap(i => head(4, 2) ++ bstr(i.id) ++ head(0, i.index))
    val ins = inputList(inputs)
    val outs =
      head(4, outputs.size) ++ outputs.flatMap { (a, c) =>
        referenceScript.fold(head(4, 2) ++ bstr(a.raw) ++ head(0, c)) { (kind, code) =>
          val script = Bytes(head(4, 2) ++ head(0, kind.tag) ++ bstr(code))
          head(5, 3) ++ head(0, 0) ++ bstr(a.raw) ++ head(0, 1) ++ head(0, c) ++
            head(0, 3) ++ head(6, 24) ++ bstr(script)
        }
      }
    val body = Bytes(
      head(
        5,
        3 + (if votes.isEmpty then 0 else 1) + expires.size + (if certificates.isEmpty then 0
                                                               else 1) +
          (if referenceInputs.isEmpty then 0 else 1)
      ) ++ Vector(
        0x00.toByte
      ) ++ ins ++ Vector(
        0x01.toByte
      ) ++ outs ++ Vector(0x02.toByte) ++ head(0, fee) ++
        expires.fold(Vector.empty[Byte])(slot => Vector(0x03.toByte) ++ head(0, slot)) ++
        (if certificates.isEmpty then Vector.empty else Vector(0x04.toByte) ++ certificates) ++
        (if referenceInputs.isEmpty then Vector.empty
         else Vector(0x12.toByte) ++ inputList(referenceInputs)) ++
        (if votes.isEmpty then Vector.empty else Vector(0x13.toByte) ++ votes)
    )
    val id = Blake2b.hash256.hash(body)
    val vkeys = head(4, signers.size) ++ signers.flatMap { k =>
      head(4, 2) ++ bstr(k.vkey) ++ bstr(k.sign(id))
    }
    // one spending redeemer `[0, 0, 0, [mem, steps]]` (no script runs: the measure is read first)
    val redeemers = exUnits.fold(Vector.empty[Byte]) { (mem, steps) =>
      Vector(0x05.toByte) ++ head(4, 1) ++ head(4, 4) ++ head(0, 0) ++ head(0, 0) ++ head(0, 0) ++
        head(4, 2) ++ head(0, mem) ++ head(0, steps)
    }
    val bootstrapWitnesses =
      if bootstraps.isEmpty then Vector.empty[Byte]
      else
        Vector(0x02.toByte) ++ head(4, bootstraps.size) ++ bootstraps.zipWithIndex.flatMap {
          case ((k, code, attrs), i) =>
            val signed = if invalidBootstraps(i) then Blake2b.hash256.hash(id) else id
            head(4, 4) ++ bstr(k.vkey) ++ bstr(k.sign(signed)) ++ bstr(code) ++ bstr(attrs)
        }
    val witnesses =
      head(5, 1 + (if bootstraps.isEmpty then 0 else 1) + exUnits.size) ++ Vector(0x00.toByte) ++
        vkeys ++ bootstrapWitnesses ++ redeemers
    (
      Bytes(
        head(4, 4) ++ body.value ++ witnesses ++ Vector(
          if valid then 0xf5.toByte else 0xf4.toByte,
          0xf6.toByte
        )
      ),
      id
    )

  /** The Conway state of the rule suites ([[NativeRules.stateIn]], protocol version 10) with `n`
    * outputs of `value` for alice, at txIn(1..n).
    */
  def native(n: Int, value: BigInt = 100 * ada): NewEpochState[Conway] =
    NativeRules
      .stateIn[Conway](10, (1 to n).toVector.map(i => txIn(i) -> out(alice.address(), value)))

  /** The pool's Conway ledger of a new-epoch state. */
  def conway(nes: NewEpochState[Conway]): ConwayPoolLedger = ConwayPools.of(nes)

  /** The pool's Conway ledger with `n` outputs of `value` for alice, at txIn(1..n). */
  def ledger(n: Int, value: BigInt = 100 * ada): ConwayPoolLedger = conway(native(n, value))

  extension (l: ConwayPoolLedger)
    /** The ledger with the protocol version changed (the rules read the version in force). */
    def withProtocol(major: Int): ConwayPoolLedger = withParams(_.copy(protocolMajor = major))

    /** The ledger with its protocol parameters changed, read into Conway's again. */
    def withParams(f: ProtocolParams => ProtocolParams): ConwayPoolLedger =
      val gov = l.ls.utxo.gov
      ConwayPoolLedger
        .of(
          l.ls.copy[Conway](utxo = l.ls.utxo.copy(gov = gov.copy(curPParams = f(gov.curPParams)))),
          l.account,
          l.epoch,
          l.layout
        )
        .fold(e => munit.Assertions.fail(s"parameters that are not Conway's: $e"), identity)

    /** The ledger after the transaction `raw`, which the test knows to be valid, applied with every
      * check in the slot after `slot`, as a block on the tip at `slot` that holds it leaves it.
      */
    def applied(raw: Bytes, slot: BigInt = 1000): ConwayPoolLedger =
      l.admit(l.readOf(raw), ConwayPoolEnv.of(env, slot + 1), Source.Local)
        .fold(r => munit.Assertions.fail(r.message), _._1)

  /** Alice pays `value - fee` to bob from `txIn(i)`. */
  def pay(i: Int, fee: BigInt = ada, value: BigInt = 100 * ada): (Bytes, Bytes) =
    tx(Vector(txIn(i)), Vector(bob.address() -> (value - fee)), fee, Vector(alice))

class MempoolSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ScalaCheckSuite:
  private given Assertions[IO] = Assertions.noop[IO]
  private given cats.mtl.Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] = IO(fail(error.message))

  private given cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError] with
    def functor = cats.effect.IO.asyncForIO
    def raise[E <: xyz.kd5ujc.scarab.network.NetworkError, A](error: E): IO[A] =
      IO(fail(error.message))
  import TxKit.*

  private def pool(ledger: ConwayPoolLedger, capacityOverride: Option[Long] = None) =
    MempoolState.empty(Right(ledger), 1000, capacityOverride.map(word32))

  private def add(s: MempoolState, raw: Bytes): Either[Rejection, MempoolState] =
    s.add(raw, env, Source.Local).map(_._1)

  private def reasonItem(rejection: Rejection): Bytes =
    LocalSubmission
      .reasonItem(rejection, Some(Era.Conway))
      .fold(error => fail(error.message), identity)

  test("the next-slot view applies the full epoch transition before transaction validation") {
    import xyz.kd5ujc.scarab.ledger.state.{DeltaCoin, FuturePParams, PulsingRewUpdate, RewardUpdate}
    val before = native(1)
    val nextParams = before.es.ls.utxo.gov.curPParams.copy(maxTxSize = 1)
    val pending = RewardUpdate.empty.copy(deltaT = DeltaCoin(123), deltaR = DeltaCoin(-123))
    val scheduled = before.copy(
      ru = Some(PulsingRewUpdate.Complete(pending)),
      es = before.es.copy(ls =
        before.es.ls.copy[Conway](utxo =
          before.es.ls.utxo.copy(
            gov = before.es.ls.utxo.gov
              .copy(futurePParams = FuturePParams.DefinitePParamsUpdate(nextParams))
          )
        )
      )
    )
    val (raw, _) = pay(1)
    val old = ConwayPools.of(scheduled)
    assert(MempoolState.empty(Right(old), 5999, None).add(raw, env, Source.Local).isRight)
    val ticked =
      ConwayPools.ticked(scheduled, Some(5999), env).fold(e => fail(e.toString), identity)
    assertEquals(ticked.epoch, BigInt(6))
    assertEquals(ticked.params, nextParams)
    assertEquals(ticked.account.treasury.value, BigInt(123))
    MempoolState.empty(Right(ticked), 5999, None).add(raw, env, Source.Local) match
      case refused @ Left(Rejection.ConwayRefused(id, _)) =>
        val parsed = MempoolState
          .read(
            xyz.kd5ujc.scarab.node.mempool
              .Submission(xyz.kd5ujc.scarab.protocol.Era.Conway.index, raw),
            xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
          )
          .fold(
            e => fail(e.message),
            {
              case MempoolState.Read.Decoded(InEra.InConway(r)) => r
              case other                                        => fail(s"unexpected read: $other")
            }
          )
        val expected = ConwayRefusals.refused(
          id,
          ConwayRefusals.utxo(
            xyz.kd5ujc.scarab.ledger.era.rules.ConwayUtxoPredFailure.MaxTxSizeUTxO(
              xyz.kd5ujc.scarab.ledger.era.Mismatch(BigInt(parsed.size), BigInt(1))
            )
          )
        )
        assertEquals(answered(refused), Left(ConwayRefusals.sent(expected)))
      case other => fail(s"expected the adopted maximum-size rejection, received $other")
    val held = MempoolState
      .empty(Right(old), 5999, None)
      .add(raw, env, Source.Local)
      .fold(e => fail(e.message), _._1)
    // a held transaction is applied again without the static checks (`reapplyTx`), and the size
    // check is one (`runTestOnSignal`, `Babbage/Rules/Utxo.hs` 406): it stays in the pool
    val (synced, dropped) = held.sync(Right(ticked), 5999, env)
    assertEquals(synced.entries.map(_.raw), Vector(raw))
    assertEquals(dropped, Vector.empty)
    assertEquals(scheduled.ru, Some(PulsingRewUpdate.Complete(pending)))
  }

  test("next-slot tick handles origin and preserves a typed overflow failure") {
    val before =
      native(1).copy(epoch = xyz.kd5ujc.scarab.ledger.state.EpochNo.fromUnsigned(0))
    val origin = ConwayPools.ticked(before, None, env).fold(e => fail(e.toString), identity)
    assertEquals(origin.epoch, BigInt(0))
    val overflow = ConwayPools.ticked(before, Some((BigInt(1) << 64) - 1), env)
    assert(overflow.left.exists {
      case PoolLedger.Failure.Tick(_: xyz.kd5ujc.scarab.ledger.rules.TickFailure.Vocab) => true
      case _                                                                            => false
    })
  }

  private def ledgerSize(raw: Bytes): Long =
    MempoolState
      .read(
        Submission(Era.Conway.index, raw),
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
      )
      .fold(
        r => fail(r.message),
        {
          case MempoolState.Read.Decoded(InEra.InConway(r)) => r.size
          case other                                        => fail(s"unexpected read: $other")
        }
      )

  test("rollback exposes adopted and invalidated IDs for ordered parent-child re-offers") {
    val base = ledger(2)
    val (parent, parentId) = pay(1)
    val (child, childId) = tx(
      Vector(TxIn(parentId, 0)),
      Vector(alice.address() -> (98 * ada)),
      ada,
      Vector(bob)
    )
    for
      ev <- events
      pool <- Mempool.create[IO](Right(base), 1000, env, None, ev._1)
      sink = pool.sink(failure => IO(fail(s"unexpected fatal: $failure")))
      _ <- pool.add(parent, Source.Local)
      _ <- pool.add(child, Source.Local)
      first <- pool.source.after(0, 10)
      _ <- pool.sync(Right(base.applied(parent)), 1001, Set(parentId))
      adoptedKnown <- sink.known(parentId)
      retained <- pool.source.bodies(Vector(childId -> first(1).ticket)).map(_.headOption)
      _ <- pool.sync(Right(base), 1000)
      invalidKnown <- sink.known(childId)
      rolledBack <- pool.snapshot
      accepted <- sink.submit(
        Vector(parent, child, parent).map(
          xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx(xyz.kd5ujc.scarab.protocol.Era.Conway, _)
        )
      )
      offered <- pool.source.after(first.last.ticket, 10)
      log <- ev._2.get
    yield
      assert(!adoptedKnown)
      assertEquals(retained.map(_.original), Some(child))
      assert(!invalidKnown)
      assertEquals(rolledBack.entries, Vector.empty)
      assertEquals(offered.map(e => e.id), Vector(parentId, childId))
      assertEquals(offered.map(_.ticket), Vector(3L, 4L))
      assertEquals(accepted, 2, "the parent's second copy is refused: the pool holds it")
      // one for each synchronisation that removed something, also what a block took; the first
      // leaves the child, whose measure is its ledger size (`sizeTxF`), not the submitted bytes,
      // and the overhead of a transaction (`isMempoolSize`)
      assertEquals(
        log.collect { case e: MempoolEvent.Invalidated => e },
        Vector(
          MempoolEvent.Invalidated(
            NonEmptyVector.one(parentId),
            1,
            ledgerSize(child) + Capacity.PerTxOverhead
          ),
          MempoolEvent.Invalidated(NonEmptyVector.one(childId), 0, 0L)
        )
      )
  }

  test("the pool keeps the hash of the tip it was synchronised with, also across a removal") {
    val base = ledger(2)
    val (first, firstId) = pay(1)
    val (second, _) = pay(2)
    val tip = Bytes(Vector.fill(32)(7.toByte))
    for
      pool <- Mempool.create[IO](Right(base), 1000, env, None, MempoolEvents.none[IO])
      initial <- pool.snapshot
      _ <- pool.add(first, Source.Local)
      _ <- pool.add(second, Source.Local)
      _ <- pool.sync(Right(base), 1001, Set.empty, Some(tip))
      synced <- pool.snapshot
      _ <- pool.removeTxsEvenIfValid(Set(firstId))
      removed <- pool.snapshot
    yield
      assertEquals(initial.tipHash, None)
      assertEquals((synced.tipSlot, synced.tipHash), (BigInt(1001), Some(tip)))
      assertEquals((removed.tipSlot, removed.tipHash), (BigInt(1001), Some(tip)))
      assertEquals(removed.entries.size, 1)
  }

  test("expiry removes a held ID and a rollback permits the same original bytes again") {
    val base = ledger(1)
    val (raw, id) = tx(
      Vector(txIn(1)),
      Vector(bob.address() -> (99 * ada)),
      ada,
      Vector(alice),
      expires = Some(1002)
    )
    for
      pool <- Mempool.create[IO](Right(base), 1000, env, None, MempoolEvents.none[IO])
      admitted <- pool.add(raw, Source.Local)
      dropped <- pool.sync(Right(base), 1002)
      known <- pool.sink(failure => IO(fail(s"unexpected fatal: $failure"))).known(id)
      _ <- pool.sync(Right(base), 1000)
      retried <- pool.add(raw, Source.Local)
      offered <- pool.source.after(0L, 10)
      body <- pool.source.bodies(offered.map(h => h.id -> h.ticket)).map(_.headOption)
    yield
      assertEquals(admitted, Right(id))
      assertEquals(dropped.map(_._1.raw), Vector(raw))
      assert(!known)
      assertEquals(retried, Right(id))
      assertEquals(body, Some(xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx(Era.Conway, raw)))
  }

  test("a refused conflicting transaction remains requestable after a fork frees its input") {
    val base = ledger(1)
    val (accepted, _) = pay(1)
    val (refused, refusedId) = pay(1, fee = 2 * ada)
    for
      pool <- Mempool.create[IO](Right(base), 1000, env, None, MempoolEvents.none[IO])
      _ <- pool.add(accepted, Source.Local)
      first <- pool.add(refused, Source.Local)
      known <- pool.sink(failure => IO(fail(s"unexpected fatal: $failure"))).known(refusedId)
      empty = base.withUtxo(Utxo.empty)
      _ <- pool.sync(Right(empty), 1001)
      _ <- pool.sync(Right(base), 1000)
      retried <- pool.add(refused, Source.Local)
    yield
      assert(first match {
        case Left(Rejection.ConwayRefused(_, _)) => true
        case _                                   => false
      })
      assert(!known)
      assertEquals(retried, Right(refusedId))
  }

  test(
    "a valid transaction is admitted; duplicates, double spends and bad bytes are typed rejections"
  ) {
    val s0 = pool(ledger(3))
    val (t1, id1) = pay(1)
    val s1 = add(s0, t1).fold(r => fail(r.message), identity)
    assertEquals(s1.entries.map(_.id), Vector(id1))
    assertEquals(add(s1, t1), Left(Rejection.AlreadyHeld(id1)))
    // the same input spent again, differently (another fee) conflicts with the held one
    val (clash, _) = pay(1, fee = 2 * ada)
    assert(
      add(s1, clash).left.exists(_.isInstanceOf[Rejection.ConwayRefused]),
      add(s1, clash).toString
    )
    assert(add(s0, Bytes(Vector(0x80.toByte))).left.exists(_.isInstanceOf[Rejection.Malformed]))
    assert(add(s0, Bytes(Vector(1, 2, 3))).left.exists(_.isInstanceOf[Rejection.Malformed]))
    // not signed by the owner of the input
    val (forged, _) = tx(Vector(txIn(2)), Vector(bob.address() -> (99 * ada)), ada, Vector(bob))
    assert(
      add(s0, forged).left.exists(_.isInstanceOf[Rejection.ConwayRefused]),
      add(s0, forged).toString
    )
    // an input that does not exist
    val (ghost, _) = pay(9)
    assert(add(s0, ghost).left.exists(_.isInstanceOf[Rejection.ConwayRefused]))
  }

  test("refusals are sent as the ledger's ApplyTxErr: the MEMPOOL rule first, then the rule") {
    val s0 = pool(ledger(3))
    // none of the inputs is unspent: the MEMPOOL rule's failure, whatever else is wrong
    val (ghost, ghostId) = pay(9, fee = 1)
    val spent = add(s0, ghost).left.getOrElse(fail("accepted"))
    assertEquals(
      reasonItem(spent).hex,
      "8182068182077844416c6c20696e7075747320617265207370656e742e205472616e73616374696f6e206861732070726f6261626c7920616c7265616479206265656e20696e636c75646564"
    )
    // an unspent input and a fee below the minimum: FeeTooSmallUTxO, the minimum first
    val (cheap, _) = pay(1, fee = 1)
    val refused = add(s0, cheap).left.getOrElse(fail("accepted"))
    val reason = reasonItem(refused).hex
    assert(reason.startsWith("81820681820182008305"), reason)
    // a transaction already held is, for the ledger, one whose inputs are spent
    val (t1, _) = pay(1)
    val s1 = add(s0, t1).fold(r => fail(r.message), identity)
    assertEquals(
      reasonItem(add(s1, t1).left.getOrElse(fail("accepted"))).hex,
      reasonItem(spent).hex
    )
    // a transaction of another era is the combinator's era mismatch
    assertEquals(
      reasonItem(Rejection.WrongEra(5, Era.Conway)).hex,
      "8282056742616262616765820666436f6e776179"
    )
    assert(ghostId.size == 32)
  }

  test(
    "a vote by an unelected committee hot key is refused by the mempool before protocol version 11 and by the GOV rule from it"
  ) {
    val hot = key()
    val action = Blake2b.hash256.hash(Bytes(Vector(7)))
    // { [0, hot]: { [action, 0]: [1, null] } }
    val votes = head(5, 1) ++ head(4, 2) ++ head(0, 0) ++ bstr(hot.hash) ++ head(5, 1) ++
      head(4, 2) ++ bstr(action) ++ head(0, 0) ++ head(4, 2) ++ head(0, 1) ++ Vector(0xf6.toByte)
    val (raw, id) = tx(
      Vector(txIn(1)),
      Vector(bob.address() -> (99 * ada)),
      ada,
      Vector(alice, hot),
      votes = votes
    )
    def attempt(protocol: Int) =
      val l = ledger(1)
      add(pool(l.withProtocol(protocol)), raw).map(_ => ())
    // MEMPOOL records the unelected voter and runs LEDGER, whose GOV does not know the voter; the
    // root's failures come out reversed, LEDGER's after MEMPOOL's own
    import xyz.kd5ujc.scarab.ledger.era.rules.{ConwayGovPredFailure, ConwayLedgerPredFailure}
    val unknown = ConwayRefusals.gov(
      ConwayGovPredFailure.VotersDoNotExist[Conway](
        cats.data.NonEmptyList.one(Voter.CommitteeHot(hot.credential))
      )
    )
    val unelected = ConwayRefusals.gov(
      ConwayGovPredFailure.UnelectedCommitteeVoters[Conway](
        cats.data.NonEmptyList.one(hot.credential)
      )
    )
    val beforeEleven = ConwayRefusals.refused(
      id,
      unknown,
      ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](
        MempoolProblem.UnelectedCommittee(Vector(hot.credential))
      )
    )
    assertEquals(answered(attempt(10)), Left(ConwayRefusals.sent(beforeEleven)))
    // from 11 GOV refuses the unelected voter, and goes on to find it is not known either
    val fromEleven = ConwayRefusals.refused(id, unknown, unelected)
    assertEquals(answered(attempt(11)), Left(ConwayRefusals.sent(fromEleven)))
    // applied again (`reapplyTx`, by revalidation and block production), the refusal holds every
    // failure as well, in the same order (`applySTSNonStatic`; issue 412)
    val l = ledger(1).withProtocol(11)
    val at = ConwayPoolEnv.of(env, 1)
    val reapplied = l.reapply(l.heldAsValidated(l.readOf(raw), at), at).map(_ => ())
    assertEquals(reapplied, Left(fromEleven))
  }

  test("capacity is counted in the measure of a transaction and refuses what does not fit") {
    val (t1, _) = pay(1)
    val (t2, _) = pay(2)
    val measure = (t: Bytes) =>
      MempoolState
        .read(
          xyz.kd5ujc.scarab.node.mempool
            .Submission(xyz.kd5ujc.scarab.protocol.Era.Conway.index, t),
          xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
        )
        .fold(
          r => fail(r.message),
          {
            case MempoolState.Read.Decoded(InEra.InConway(r)) => r.size
            case other                                        => fail(s"unexpected read: $other")
          }
        ) + 4L
    // a block whose body leaves room for 3/4 of a transaction: the two blocks hold one
    val unit = measure(t1) * 3 / 4 + 1
    val s0 = pool(ledger(3).withParams(_.copy(maxBlockBodySize = 1024 + unit)))
    assertEquals(s0.capacity.bytes, 2 * unit)
    val s1 = add(s0, t1).fold(r => fail(r.message), identity)
    assertEquals(s1.bytes, t1.size.toLong)
    assertEquals(s1.used.bytes, measure(t1))
    add(s1, t2) match
      case Left(full @ Rejection.Full(needed, free)) =>
        assertEquals(needed.bytes, measure(t2))
        assertEquals(free, s1.free)
        assertEquals(full.dimension, CapacityDimension.Bytes)
      case other => fail(s"expected a full pool, received $other")
  }

  test("a transaction may spend the outputs of one held before it, and only in that order") {
    val s0 = pool(ledger(2))
    val (t1, id1) = pay(1)
    val (child, _) =
      tx(Vector(TxIn(id1, 0)), Vector(alice.address() -> (98 * ada)), ada, Vector(bob))
    assert(
      add(s0, child) match {
        case Left(Rejection.ConwayRefused(_, _)) => true
        case _                                   => false
      },
      "the parent is not held yet"
    )
    val s2 = add(s0, t1).flatMap(add(_, child)).fold(r => fail(r.message), identity)
    assertEquals(s2.entries.size, 2)
    assertEquals(s2.entries.map(_.ticket), Vector(1L, 2L))
  }

  test("sync drops the transactions a block contains and keeps the ones that still apply") {
    val l0 = ledger(3)
    val (t1, id1) = pay(1)
    val (child, idChild) =
      tx(Vector(TxIn(id1, 0)), Vector(alice.address() -> (98 * ada)), ada, Vector(bob))
    val (t2, id2) = pay(2)
    val s = List(t1, child, t2).foldLeft(pool(l0))((s, t) =>
      add(s, t).fold(r => fail(r.message), identity)
    )
    // a block adopts t1 and t2
    val l1 = List(t1, t2).foldLeft(l0)((l, raw) => l.applied(raw))
    val (synced, dropped) = s.sync(Right(l1), 1001, env)
    assertEquals(dropped.map(_._1.id).toSet, Set(id1, id2))
    assertEquals(synced.entries.map(_.id), Vector(idChild))
    assertEquals(synced.bytes, child.size.toLong)
    // a rollback of that block: the child no longer has its parent and is dropped, nothing is added back
    val (back, droppedAgain) = synced.sync(Right(l0), 1000, env)
    assertEquals(back.entries, Vector.empty)
    assertEquals(droppedAgain.map(_._1.id), Vector(idChild))
  }

  test("remove revalidates the rest: removing a parent removes its dependants") {
    val (t1, id1) = pay(1)
    val (child, idChild) =
      tx(Vector(TxIn(id1, 0)), Vector(alice.address() -> (98 * ada)), ada, Vector(bob))
    val (t2, id2) = pay(2)
    val s = List(t1, child, t2).foldLeft(pool(ledger(3)))((s, t) =>
      add(s, t).fold(r => fail(r.message), identity)
    )
    val (rest, dropped) = s.remove(Set(id1), env)
    assertEquals(rest.entries.map(_.id), Vector(id2))
    assertEquals(dropped.map(_._1.id), Vector(idChild))
  }

  test("forBlock takes the longest prefix within the byte budget") {
    val txs = (1 to 3).map(pay(_)._1)
    val s = txs.foldLeft(pool(ledger(3)))((s, t) => add(s, t).fold(r => fail(r.message), identity))
    val each = txs.head.size
    assertEquals(s.forBlock(each * 2L).map(_.raw), Vector(txs(0), txs(1)))
    assertEquals(s.forBlock(each - 1L), Vector.empty)
    assertEquals(s.forBlock(1000000L).size, 3)
  }

  // ---- property: whatever happens, what is held applies in order to the tip state

  enum Op:
    case Add(candidate: Int)
    case Block(take: Int) // a block adopts the first `take` held transactions
    case Rollback // the chain returns to the state before the last block
    case Remove(candidate: Int)

  /** Candidates: spends of the 6 outputs (two per output conflict), plus children of the first. */
  private val candidates: Vector[(Bytes, Bytes)] =
    val firsts = (1 to 6).toVector.flatMap(i => Vector(pay(i), pay(i, fee = 2 * ada)))
    val parent = pay(1)._2
    val children = (1 to 2).toVector.map(f =>
      tx(Vector(TxIn(parent, 0)), Vector(alice.address() -> (98 * ada - f)), ada, Vector(bob))
    )
    firsts ++ children

  private val opGen: Gen[List[Op]] = Gen.listOf(
    Gen.frequency(
      6 -> Gen.choose(0, candidates.size - 1).map(Op.Add(_)),
      2 -> Gen.choose(0, 4).map(Op.Block(_)),
      1 -> Gen.const(Op.Rollback),
      1 -> Gen.choose(0, candidates.size - 1).map(Op.Remove(_))
    )
  )

  private def conwayBase(s: MempoolState): ConwayPoolLedger =
    s.base.fold(
      u => sys.error(u.toString),
      {
        case conway: ConwayPoolLedger => conway
        case other @ (_: EarlierPoolLedger[?] | _: DijkstraLedger) =>
          sys.error(s"not a Conway ledger: ${other.era}")
      }
    )

  private def replay(s: MempoolState): Either[Rejection, ConwayPoolLedger] =
    s.entries.foldLeft[Either[Rejection, ConwayPoolLedger]](Right(conwayBase(s))) {
      case (Right(l), e) =>
        e.held match
          case Held.InConway(held) => l.reapply(held, ConwayPoolEnv.of(env, s.tipSlot + 1))
          case other @ (Held.InEarlier(_) | Held.InDijkstra(_)) =>
            sys.error(s"not a Conway transaction: ${other.era}")
      case (left, _) => left
    }

  property("held transactions always apply in order to the tip state; accounting stays exact") {
    forAll(opGen) { script =>
      val l0 = ledger(6)
      var s = pool(l0.withParams(_.copy(maxBlockBodySize = 1024 + 1500)))
      var history = List.empty[ConwayPoolLedger]
      script.foreach {
        case Op.Add(i) =>
          s.add(candidates(i)._1, env, Source.Local).foreach { case (next, _) => s = next }
        case Op.Remove(i) =>
          s = s.remove(Set(candidates(i)._2), env)._1
        case Op.Block(n) =>
          val adopted = s.entries.take(n)
          val base = conwayBase(s)
          val l1 = adopted.foldLeft(base)((l, e) => l.adopted(e, s.tipSlot, env))
          history = base :: history
          s = s.sync(Right(l1), s.tipSlot + 1, env)._1
        case Op.Rollback =>
          history match
            case previous :: rest =>
              history = rest
              s = s.sync(Right(previous), s.tipSlot - 1, env)._1
            case Nil => ()
      }
      assertEquals(replay(s).map(_.utxo), Right(s.current.toOption.get.utxo))
      assertEquals(s.entries.map(_.id).distinct.size, s.entries.size)
      assertEquals(s.bytes, s.entries.map(_.size.toLong).sum)
      // the kept sum of measures and the kept ids are the entries' own, after every operation
      assertEquals(s.used, s.entries.foldLeft(TxMeasure.zero)(_ + Capacity.measure(_)))
      assert(candidates.forall((_, id) => s.contains(id) == s.entries.exists(_.id == id)))
      assert(s.used.fits(s.capacity), s"${s.used} over ${s.capacity}")
      // the tickets strictly increase, and the ticket split is the filter it stands for at every
      // cursor: each held ticket and its neighbours (gaps where transactions left), below the
      // oldest, and at and past the next ticket, on an empty pool too
      val tickets = s.entries.map(_.ticket)
      assert(tickets.zip(tickets.drop(1)).forall(_ < _), tickets.toString)
      val cursors = tickets.flatMap(t => Vector(t - 1, t, t + 1)) ++
        Vector(-1L, 0L, s.nextTicket - 1, s.nextTicket, s.nextTicket + 1)
      cursors.distinct.foreach { t =>
        val expected = s.entries.filter(_.ticket > t)
        assertEquals(s.after(t), expected, s"after $t")
        assertEquals(s.hasAfter(t), expected.nonEmpty, s"hasAfter $t")
        assertEquals(s.holds(t), tickets.contains(t), s"holds $t")
      }
    }
  }

  // ---- the effectful interpreter

  private def events: IO[(MempoolEvents[IO], Ref[IO, Vector[MempoolEvent]])] =
    Ref
      .of[IO, Vector[MempoolEvent]](Vector.empty)
      .map(r => ((e: MempoolEvent) => r.update(_ :+ e), r))

  test("Mempool[F]: add, offer to peers by ticket, collect from peers, sync") {
    Settled { settle =>
      for
        ev <- events
        mempool <- Mempool.create[IO](Right(ledger(4)), 1000, env, None, ev._1)
        (t1, id1) = pay(1)
        (t2, id2) = pay(2)
        first <- mempool.add(t1, Source.Local)
        dup <- mempool.add(t1, Source.Local)
        // as a TxSubmission2 server we collect from a peer; known ids are not fetched
        knownBefore <- mempool.sink(failure => IO(fail(s"unexpected fatal: $failure"))).known(id1)
        knownOther <- mempool.sink(failure => IO(fail(s"unexpected fatal: $failure"))).known(id2)
        _ <- mempool
          .sink(failure => IO(fail(s"unexpected fatal: $failure")))
          .submit(
            Vector(t2, Bytes(Vector(1, 2))).map(
              xyz.kd5ujc.scarab.protocol.TxSubmission2
                .EraTx(xyz.kd5ujc.scarab.protocol.Era.Conway, _)
            )
          )
        // as a client we offer what we hold, once per peer cursor
        offered <- mempool.source.after(0L, 10)
        later <- mempool.source.after(offered.head.ticket, 10)
        body <- mempool.source.bodies(Vector(id2 -> offered(1).ticket)).map(_.headOption)
        waiting <- mempool.source.awaitAfter(offered.last.ticket).start
        (t3, id3) = pay(3)
        // the client waits for a transaction after the last it was offered
        _ <- settle
        _ <- mempool.add(t3, Source.Local)
        _ <- waiting.joinWithNever
        log <- ev._2.get
      yield
        assertEquals(first, Right(id1))
        assertEquals(dup, Left(Rejection.AlreadyHeld(id1)))
        assert(knownBefore && !knownOther)
        assertEquals(offered.map(_.id), Vector(id1, id2))
        assertEquals(later.map(_.id), Vector(id2))
        assertEquals(body.map(_.original), Some(t2))
        assert(log.exists { case MempoolEvent.Added(`id3`, _, 3, _, _) => true; case _ => false })
        assert(log.exists {
          case MempoolEvent.Rejected(_, _: Rejection.Malformed, _, _, _) => true; case _ => false
        })
    }
  }

  test("Mempool[F]: each admission and refusal names who offered it, a peer by its connection") {
    import com.comcast.ip4s.{SocketAddress, ip, port}
    import xyz.kd5ujc.scarab.network.ConnectionId
    import xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx
    val fatal = (failure: xyz.kd5ujc.scarab.node.Fatal) => IO(fail(s"unexpected fatal: $failure"))
    val (t1, id1) = pay(1)
    val (t2, id2) = pay(2)
    for
      connection <- IO.fromEither(
        ConnectionId
          .fromSocketAddresses(
            SocketAddress(ip"172.18.0.4", port"3001"),
            SocketAddress(ip"172.18.0.5", port"41234")
          )
          .left
          .map(e => new AssertionError(e.toString))
      )
      ev <- events
      mempool <- Mempool.create[IO](Right(ledger(4)), 1000, env, None, ev._1)
      peer = mempool.sink(fatal).on(Some(connection))
      _ <- peer.submit(Vector(EraTx(Era.Conway, t1)))
      // the same transaction again from the same peer: held already
      _ <- peer.submit(Vector(EraTx(Era.Conway, t1)))
      _ <- mempool.sink(fatal).on(None).submit(Vector(EraTx(Era.Conway, t2)))
      local <- mempool.add(t2, Source.Local)
      log <- ev._2.get
    yield
      assertEquals(local, Left(Rejection.AlreadyHeld(id2)))
      assertEquals(
        log.collect {
          case MempoolEvent.Added(id, _, _, _, origin)               => (id, None, origin)
          case MempoolEvent.Rejected(Some(id), reason, _, _, origin) => (id, Some(reason), origin)
        },
        Vector(
          (id1, None, TxOrigin.Peer(connection.remote)),
          (id1, Some(Rejection.AlreadyHeld(id1)), TxOrigin.Peer(connection.remote)),
          (id2, None, TxOrigin.UnaddressedPeer),
          (id2, Some(Rejection.AlreadyHeld(id2)), TxOrigin.LocalClient)
        )
      )
  }

  test(
    "removeTxsEvenIfValid drops a parent's dependant, keeps the rest in order and wakes awaiters"
  ) {
    val (t1, id1) = pay(1)
    val (child, idChild) =
      tx(Vector(TxIn(id1, 0)), Vector(alice.address() -> (98 * ada)), ada, Vector(bob))
    val (t2, id2) = pay(2)
    val (t3, id3) = pay(3)
    for
      ev <- events
      mempool <- Mempool.create[IO](Right(ledger(4)), 1000, env, None, ev._1)
      _ <- List(t1, child, t2, t3).foldLeft(IO.unit)((done, t) =>
        done *> mempool.add(t, Source.Local).void
      )
      before <- mempool.snapshot
      waiting <- mempool.awaitChange(_.entries.size == 4).start
      dependants <- mempool.removeTxsEvenIfValid(Set(id1))
      woken <- waiting.joinWithNever
      after <- mempool.snapshot
      log <- ev._2.get
      reoffered <- mempool.add(t1, Source.Local)
    yield
      assertEquals(dependants.map(_._1.id), Vector(idChild))
      assertEquals(woken.entries.map(_.id), Vector(id2, id3))
      assertEquals(after.entries.map(_.id), Vector(id2, id3))
      assertEquals(
        after.entries.map(_.ticket),
        before.entries.filter(e => Set(id2, id3)(e.id)).map(_.ticket)
      )
      assertEquals(log.collect { case MempoolEvent.Removed(id) => id }, Vector(id1))
      assertEquals(
        log.collect { case MempoolEvent.Dropped(id, _, cause) => (id, cause) },
        Vector(idChild -> DropCause.Revalidation)
      )
      assertEquals(reoffered, Right(id1))
  }

  // #1032: the pool asserts a drop on revalidation from the drop's typed cause
  test("a transaction dropped on revalidation is asserted from its typed cause (#1032)") {
    val (t1, id1) = pay(1)
    val (child, idChild) =
      tx(Vector(TxIn(id1, 0)), Vector(alice.address() -> (98 * ada)), ada, Vector(bob))
    for
      collected <- Collecting.create
      (assertions, made) = collected
      mempool <- {
        given Assertions[IO] = assertions
        Mempool.create[IO](Right(ledger(4)), 1000, env, None, MempoolEvents.none[IO])
      }
      _ <- mempool.add(t1, Source.Local)
      _ <- mempool.add(child, Source.Local)
      _ <- mempool.removeTxsEvenIfValid(Set(id1))
      asserted <- made
    yield assertEquals(
      asserted.map(m => (m.property, m.condition, m.details("tx"), m.details("cause"))),
      Vector(
        (
          Property.Sometimes.MempoolDropsOnRevalidation,
          true,
          Some(io.circe.Json.fromString(idChild.hex)),
          Some(io.circe.Json.fromString("Revalidation"))
        )
      )
    )
  }

  test("removeTxsEvenIfValid of ids that are not held changes nothing") {
    val (t1, id1) = pay(1)
    val (_, unknown) = pay(2)
    for
      ev <- events
      mempool <- Mempool.create[IO](Right(ledger(2)), 1000, env, None, ev._1)
      _ <- mempool.add(t1, Source.Local)
      before <- mempool.snapshot
      dependants <- mempool.removeTxsEvenIfValid(Set(unknown))
      after <- mempool.snapshot
      log <- ev._2.get
    yield
      assertEquals(dependants, Vector.empty)
      assertEquals(after, before)
      assertEquals(after.entries.map(_.id), Vector(id1))
      assert(!log.exists(_.isInstanceOf[MempoolEvent.Removed]))
  }

  test("an unavailable add is retried after decoder recovery; revalidation does not decode") {
    val fixture = xyz.kd5ujc.scarab.ledger.PlutusCase
      .load(java.nio.file.Path.of("fixtures/preprod/plutus/tx-2edd684f.json"))
    val conwayTx = fixture.conwayTx
    val script =
      (conwayTx.wits.scripts.values.flatMap(s =>
        xyz.kd5ujc.scarab.ledger.era.EraScript.conway
          .toPlutusScript(s)
          .map(p => xyz.kd5ujc.scarab.ledger.Script.plutus(p.kind, p.binary))
      ) ++ fixture.references.values.flatMap(_.referenceScript))
        .find(_.kind.isPlutus)
        .getOrElse(fail("fixture has no Plutus script"))
    val code = script.plutus.getOrElse(fail("fixture discarded script bytes"))
    val (raw, id) = tx(
      Vector(txIn(1)),
      Vector(bob.address() -> (99 * ada)),
      ada,
      Vector(alice),
      referenceScript = Some(script.kind -> code)
    )
    val stopped: xyz.kd5ujc.scarab.plutus.ScriptDecoder[cats.Id] = (_, _, _) =>
      Left(
        xyz.kd5ujc.scarab.plutus.ScriptDecodeFailure
          .Unavailable(xyz.kd5ujc.scarab.plutus.BackendFailure.StackExhausted)
      )
    val unavailableEnv = env.copy(decoder = stopped)
    val base = ledger(2)
    for
      context <- Ref.of[IO, MempoolEnv](unavailableEnv)
      ask = new cats.mtl.Ask[IO, MempoolEnv]:
        val applicative = summon[cats.Applicative[IO]]
        def ask[E >: MempoolEnv]: IO[E] = context.get.map(value => value: E)
      mempool <- Mempool
        .create[IO](
          Right(base),
          1000,
          env,
          None,
          MempoolEvents.none[IO],
          environment = Some(ask)
        )
      first <- mempool.add(raw, Source.Local)
      knownAfterUnavailableAdd <- mempool
        .sink(failure => IO(fail(s"unexpected fatal: $failure")))
        .known(id)
      _ <- context.set(env)
      retried <- mempool.add(raw, Source.Local)
      _ <- context.set(unavailableEnv)
      dropped <- mempool.sync(Right(base), 1000)
      knownAfterUnavailableSync <- mempool
        .sink(failure => IO(fail(s"unexpected fatal: $failure")))
        .known(id)
    yield
      first match
        case Left(Rejection.Ledger(_: LedgerFailure.Unavailable)) => ()
        case other => fail(s"unexpected first validation $other")
      assert(!knownAfterUnavailableAdd)
      assertEquals(retried, Right(id))
      // well-formed scripts are a static check (`Babbage/Rules/Utxow.hs` 379): applied again, the
      // held transaction does not reach the decoder that is unavailable now
      assertEquals(dropped, Vector.empty)
      assert(knownAfterUnavailableSync)
  }

/** The pool reads inputs from the UTxO store, like the block path does. */
class MempoolStoreSuite extends CatsEffectSuite:
  private given Assertions[IO] = Assertions.noop[IO]
  import TxKit.*
  import xyz.kd5ujc.scarab.ledger.StorageError
  import xyz.kd5ujc.scarab.storage.{MemoryUtxoStore, UtxoStore}

  private given cats.mtl.Raise[IO, StorageError] = new cats.mtl.Raise[IO, StorageError]:
    def functor = cats.Functor[IO]
    def raise[E2 <: StorageError, A](e: E2): IO[A] = IO(fail(e.message))

  // The ordinary forging query in ouroboros-consensus d6856cd1 Mempool/Query.hs:38-177.
  test(
    "Leios Conway snapshots distinguish an exact hit, an expired budget, and a finished chunk; releases keep reapplying"
  ) {
    import scala.concurrent.duration.*
    import xyz.kd5ujc.scarab.node.forge.{ConwaySnapshots, ForgingSnapshot}
    import xyz.kd5ujc.scarab.protocol.{ChainSync, ReferenceBuild}
    import cats.syntax.all.*
    val base = ledger(1)
    val (payment, id) = pay(1)
    val hash = Bytes.wrap(Array(1.toByte))
    val tip = ChainSync.Point.Block(ChainSync.UInt64.saturating(1000), hash)
    val clock = PosixClock.total(env.globals.systemStart, env.geometry)
    def exercise(build: ReferenceBuild) =
      val config = env.copy(globals = env.globals.copy(referenceBuild = build))
      for
        log <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
        events = new MempoolEvents[IO]:
          def emit(event: MempoolEvent) = log.update(_ :+ event)
        pool <- Mempool
          .create[IO](Right(base), 1000, config, None, MempoolEvents.none[IO], tipHash = Some(hash))
        accepted <- pool.add(payment, Source.Local)
        source = ConwaySnapshots.ofPool(pool, None, IO.pure(config), Duration.Zero, Some(events))
        exact <- source.forSlot(base, tip, 1001, clock)
        later <- source.forSlot(base, tip, 1002, clock)
        fork <- source.forSlot(base, ChainSync.Point.Origin, 1001, clock)
        finished <- ConwaySnapshots
          .ofPool(pool, None, IO.pure(config), 1.day, Some(events))
          .forSlot(base, tip, 1002, clock)
        heard <- log.get
      yield
        assertEquals(accepted, Right(id))
        assertEquals(exact.held.map(_.admitted.read.id), Vector(id))
        assertEquals(finished, exact)
        assertEquals(later, fork)
        build match
          case ReferenceBuild.Leios =>
            assertEquals(later.held, Vector.empty)
            val trace = heard.collect { case e: MempoolEvent.GetSnapshotFor => e }
            assertEquals(trace.map(_.slot), Vector[BigInt](1001, 1002, 1001, 1002))
            assertEquals(trace.map(_.tip), Vector(Some(hash), Some(hash), None, Some(hash)))
            assertEquals(
              trace.map(_.limit),
              Vector(Duration.Zero, Duration.Zero, Duration.Zero, 1.day)
            )
            assert(trace.forall(_.duration >= Duration.Zero))
            assertEquals(
              trace.map(_.computed),
              Vector(
                None,
                Some(0 -> TimeBoundedLoop.Done.TimeoutReached),
                Some(0 -> TimeBoundedLoop.Done.TimeoutReached),
                Some(1 -> TimeBoundedLoop.Done.EndReached)
              )
            )
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            assertEquals(later, exact)
            assertEquals(heard, Vector.empty)
    assertEquals(ForgingSnapshot.snapshotTimeLimit(None), 100.millis)
    assertEquals(ForgingSnapshot.snapshotTimeLimit(Some(MempoolTimeouts.default)), 500.millis)
    ReferenceBuild.values.toList.traverse_(exercise)
  }

  test("add and sync fetch the inputs a ledger state does not hold from the store") {
    val full = ledger(3)
    val bare = full.withUtxo(Utxo.empty)
    for
      store <- MemoryUtxoStore[IO]
      _ <- store.write(full.utxo.toVector.map((i, o) => i -> Some(o)), 0L)
      mempool <- Mempool.create[IO](
        Right(bare),
        1000,
        env,
        None,
        MempoolEvents.none[IO],
        utxoStore = Some(store: UtxoStore[IO])
      )
      (t1, id1) = pay(1)
      added <- mempool.add(t1, Source.Local)
      _ <- IO(assertEquals(added, Right(id1)))
      dropped <- mempool.sync(Right(bare), 1001)
      _ <- IO(assertEquals(dropped, Vector.empty))
      held <- mempool.contains(id1)
      _ <- IO(assert(held))
    yield ()
  }
