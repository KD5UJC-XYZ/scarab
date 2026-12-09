// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Id
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.mtl.{Handle, Raise}
import io.circe.Decoder
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Rational}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageScriptBlocks
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Build, Shelley}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalResult, ExUnits, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{MemoryUtxoStore, UtxoPinnedReadView, UtxoStore}

class PreparedTablesSuite extends FailsOnUncaught:
  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](e: E): IO[A] = IO(fail(e.message))

  private val env =
    TxKit.env.copy(
      globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios),
      leiosPreparation = LeiosPreparation.W49
    )
  private val clock = PosixClock.total(env.globals.systemStart, env.geometry)

  // The W49 ledger UTXO rules and consensus diff run on these exact signed bytes in
  // scripts/oracle/prepared-table-diffs/Main.hs. Each implementation is given the two phase-two
  // results; both execute the table updates. The native comparison isolates the next chunk's reads.
  private val reference = Path.of("scripts/oracle/prepared-table-diffs")
  private val native = parse(Files.readString(reference.resolve("result.json"))).toOption.get
  private def verdict[A: Decoder](field: String): A = native.hcursor.get[A](field).toOption.get

  test(
    "each chunk reads its pinned predecessor and carries the admission-time collateral spend across an Alonzo to Babbage rematch"
  ) {
    val recorded = parse(
      Files.readString(Path.of("fixtures/reference/script-results/aggregation.json"))
    ).toOption.get.asArray.get
      .map(ContextReferenceCases.Recorded(_))
      .find(_.name == "api-v1-passpasspass")
      .get
    val params = recorded.params.copy(
      protocolMajor = 8,
      minFeeA = 0,
      minFeeB = 0,
      coinsPerUTxOByte = 0,
      priceMem = Rational.zero,
      priceSteps = Rational.zero
    )
    val minted = BabbageScriptBlocks.minting(recorded.original, recorded.tx, params, valid = true)
    val parent = Block.decode(minted.raw, 21600).toOption.get match
      case b: Block.Shelley => b.transactions.head
      case other            => fail(s"unexpected block: ${other.era}")
    val normal = TxIn(Bytes(Vector.fill(32)(11.toByte)), 0)
    val collateral = TxIn(Bytes(Vector.fill(32)(12.toByte)), 0)
    val key = TestLedger.key(0x3b.toByte)
    val output = TestLedger.out(key.address(), 10 * TxKit.ada)
    val funds = Map(normal -> output, collateral -> output)
    val alonzo = EarlierPools.ledger(
      LedgerMempoolEra.SAlonzo,
      Build.funded(Build.nes[Alonzo](0, params.copy(protocolMajor = 6)), funds)
    )
    val babbage = EarlierPools.ledger(
      LedgerMempoolEra.SBabbage,
      Build.funded(Build.nes[Babbage](0, params), funds)
    )
    val target = babbage.withUtxo(babbage.utxo.settled(0, force = true))
    val (raw, _) = TxKit.tx(
      Vector(normal),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(key)
    )
    val child = TxEnvelope.parts(Cbor.decode(raw).toOption.get, Era.Conway).toOption.get
    assertEquals(
      Files.readAllLines(reference.resolve("transactions.hex")).asScala.toVector,
      Vector(parent, child).map(tx => EraInjection.envelope(tx, Era.Alonzo).hex)
    )
    val failScripts: ScriptEvaluator[Id] =
      _ => EvalResult.Failure(EvalFailure.OutOfBudget, ExUnits(0, 0), Vector.empty)
    val passScripts: ScriptEvaluator[Id] = _ => EvalResult.Success(ExUnits(0, 0), Vector.empty)
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(funds.map((k, v) => k -> Some(v)), 0)
      pool <- Mempool.create[IO](
        Right(alonzo),
        1000,
        env.copy(evaluator = failScripts),
        None,
        MempoolEvents.none
      )
      offered <- pool.add(EraInjection.envelope(parent, Era.Alonzo), Source.Remote)
      _ = assertEquals(offered, Right(parent.id), offered.toString)
      source <- pool.snapshot
      admission = source.entries.head.held.tableDiff
      _ = assertEquals(admission, Map(collateral -> Option.empty[TxOut]))
      _ = assertEquals(admission.values.count(_.isEmpty), verdict[Int]("admissionDeletes"))
      _ = assertEquals(admission.values.count(_.isDefined), verdict[Int]("admissionInserts"))
      rematched = MempoolState
        .empty(Right(babbage), 1001, None)
        .add(
          EraInjection.envelope(parent, Era.Babbage),
          env.copy(evaluator = passScripts),
          Source.Remote
        )
        .fold(r => fail(r.message), identity)
      reapplied = rematched._2.held.tableDiff
      _ = assertEquals(reapplied.values.count(_.isEmpty), verdict[Int]("rematchDeletes"))
      _ = assertEquals(reapplied.values.count(_.isDefined), verdict[Int]("rematchInserts"))
      _ = assertEquals(
        rematched._1.current.toOption.get.utxo.contains(normal),
        verdict[Boolean]("childWithRematch")
      )
      turns <- Ref.of[IO, Int](0)
      selected <- new EarlierSnapshots(
        pool,
        Some(backing),
        IO.pure(env.copy(evaluator = passScripts))
      ).prepare(
        target,
        1002,
        clock,
        turns.getAndUpdate(_ + 1).flatMap {
          case 0 => IO.pure(None)
          case 1 =>
            backing.write(Vector(normal -> None), 1) *>
              pool.add(EraInjection.envelope(child, Era.Alonzo), Source.Remote).map { result =>
                assertEquals(result, Right(child.id), result.toString)
                None
              }
          case 2 => IO.pure(None)
          case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
        },
        IO.never
      )
      onset <- Ref.of[IO, Boolean](false)
      together <- new EarlierSnapshots(pool, None, IO.pure(env.copy(evaluator = passScripts)))
        .prepare(
          babbage,
          1002,
          clock,
          onset.getAndSet(true).map(done => Option.when(done)(PreparedTxs.Boundary.Slot)),
          IO.never
        )
    yield
      assertEquals(together.get.transactions.map(_.id), Vector(parent.id))
      assertEquals(together.get.lastTicket, 2L)
      assertEquals(
        together.get.transactions.exists(_.id == child.id),
        verdict[Boolean]("childWithRematch")
      )
      assert(target.utxo.diff.isEmpty && target.utxo.resident.isEmpty)
      assertEquals(
        selected.get.transactions.map(t => t.id -> t.isValid),
        Vector(parent.id -> true, child.id -> true)
      )
      assertEquals(
        selected.get.transactions.exists(_.id == child.id),
        verdict[Boolean]("childWithAdmission")
      )
      assertEquals(selected.get.lastTicket, 2L)
  }

  test("a rejected chunk releases its fetched rows and preserves the predecessor's resident rows") {
    val key = TestLedger.txIn(1)
    val original = TestLedger.txIn(2)
    val out = TestLedger.out(TxKit.alice.address(), TxKit.ada)
    val before = Utxo.empty.withResident(Map(original -> out))
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(key -> Some(out)), 0)
      after <- backing.readView.use {
        case Left(e) => IO(fail(e.message))
        case Right(view) =>
          view
            .read(before.missing(Vector(key)))
            .map(_.fold(e => fail(e.message), before.withResident))
      }
      carried = EarlierSnapshots.carryTables(before, after, Vector.empty)
      following <- backing.read(carried.missing(Vector(key)))
    yield
      assert(after.resident.contains(key))
      assertEquals(carried, before)
      assertEquals(
        carried.withResident(following).contains(key),
        verdict[Boolean]("childWithRejectedChunk")
      )
  }

  private def trackReads(
      store: UtxoStore[IO],
      reads: Ref[IO, Vector[Set[TxIn]]],
      released: Ref[IO, Int],
      failure: Option[StorageError] = None
  ): UtxoStore[IO] = new UtxoStore[IO]:
    export store.{
      write,
      flushed,
      stamp,
      read,
      all,
      select,
      selectAddresses,
      scan,
      entries,
      size,
      checkpoint,
      restore,
      reset,
      memory
    }
    def readView: Resource[IO, Either[StorageError, UtxoPinnedReadView[IO]]] =
      store.readView
        .map(_.map { pinned =>
          new UtxoPinnedReadView[IO]:
            export pinned.{stamp, all, select, selectAddresses}
            def read(keys: Iterable[TxIn]): IO[Either[StorageError, Map[TxIn, TxOut]]] =
              reads
                .update(_ :+ keys.toSet) *> failure.fold(pinned.read(keys))(e => IO.pure(Left(e)))
        })
        .onFinalize(released.update(_ + 1))

  private val spendKey = TestLedger.txIn(1)
  private val funding = TestLedger.out(TxKit.alice.address(), 10 * TxKit.ada)
  private val source = EarlierPools.ledger(
    LedgerMempoolEra.SShelley,
    xyz.kd5ujc.scarab.ledger.rules.NativeRules.stateIn[Shelley](2, Vector(spendKey -> funding))
  )
  private val target = source.withUtxo(source.utxo.settled(0, force = true))

  private def payment(expiry: BigInt): Bytes =
    val (raw, _) = TxKit.tx(
      Vector(spendKey),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(TxKit.alice),
      expires = Some(expiry)
    )
    val tx = TxEnvelope.parts(Cbor.decode(raw).toOption.get, Era.Conway).toOption.get
    EraInjection.envelope(tx, Era.Shelley)

  test(
    "an entirely refused chunk releases the fetched row and the next ticket reads it again through the same pinned view"
  ) {
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(spendKey -> Some(funding)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      released <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(source), 1000, env, None, MempoolEvents.none)
      old <- pool.add(payment(1001), Source.Local).map(_.fold(e => fail(e.message), identity))
      turns <- Ref.of[IO, Int](0)
      selected <- new EarlierSnapshots(
        pool,
        Some(trackReads(backing, reads, released)),
        IO.pure(env)
      ).prepare(
        target,
        1002,
        clock,
        turns.getAndUpdate(_ + 1).flatMap {
          case 0 => IO.pure(None)
          case 1 =>
            pool.removeTxsEvenIfValid(Set(old)) *> pool
              .add(payment(1005), Source.Local)
              .map(r => { assert(r.isRight, r.toString); None })
          case 2 => IO.pure(None)
          case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
        },
        IO.never
      )
      requests <- reads.get
      closed <- released.get
    yield
      assertEquals(selected.get.transactions.size, 1)
      assertNotEquals(selected.get.transactions.head.id, old)
      assertEquals(selected.get.lastTicket, 2L)
      assertEquals(requests, Vector(Set(spendKey), Set(spendKey)))
      assertEquals(closed, 1)
  }

  test(
    "a typed read error and cancellation of an empty preparation each release the acquired backing view"
  ) {
    val error = StorageError.Io("UTxO read", new java.io.IOException("test read failure"))
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(spendKey -> Some(funding)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      releases <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(source), 1000, env, None, MempoolEvents.none)
      tx <- pool.add(payment(1005), Source.Local).map(_.fold(e => fail(e.message), identity))
      snapshots = new EarlierSnapshots(
        pool,
        Some(trackReads(backing, reads, releases, Some(error))),
        IO.pure(env)
      )
      result <- Handle
        .allow[StorageError] {
          snapshots
            .prepare(target, 1002, clock, IO.pure(None), IO.never)
            .map(_ => Option.empty[StorageError])
        }
        .rescue(e => IO.pure(Some(e)))
      closedAfterError <- releases.get
      _ <- pool.removeTxsEvenIfValid(Set(tx))
      waiting <- Deferred[IO, Unit]
      worker <- snapshots
        .prepare(target, 1002, clock, IO.pure(None), waiting.complete(()) *> IO.never)
        .start
      _ <- waiting.get.guarantee(worker.cancel)
      closedAfterCancel <- releases.get
    yield
      assertEquals(result, Some(error))
      assertEquals(closedAfterError, 1)
      assertEquals(closedAfterCancel, 2)
  }

  test(
    "release profiles select ordinary snapshots while W49 records admission tables in its own pool"
  ) {
    import cats.syntax.all.*
    val ordinary = TxKit.env
    val release11_1 =
      env.copy(globals = env.globals.copy(referenceBuild = ReferenceBuild.Release11_1))
    val release11_2 =
      env.copy(globals = env.globals.copy(referenceBuild = ReferenceBuild.Release11_2))
    val leiosOrdinary = ordinary.copy(
      globals = ordinary.globals.copy(referenceBuild = ReferenceBuild.Leios),
      leiosPreparation = LeiosPreparation.Ordinary
    )
    val cases =
      Vector(release11_1 -> false, release11_2 -> false, leiosOrdinary -> false, env -> true)
    cases
      .traverse { (profile, recordsTables) =>
        for
          pool <- Mempool.create[IO](Right(source), 1000, profile, None, MempoolEvents.none)
          id <- pool.add(payment(1005), Source.Local).map(_.fold(e => fail(e.message), identity))
        yield (profile, recordsTables, pool, id)
      }
      .flatMap(_.traverse_ { (profile, recordsTables, pool, id) =>
        for
          state <- pool.snapshot
          selected <- new EarlierSnapshots(pool, None, IO.pure(profile))
            .forSlot(source, 1002, clock)
        yield
          assertEquals(
            state.entries.head.held.tableDiff.nonEmpty,
            recordsTables,
            profile.globals.referenceBuild.toString
          )
          assertEquals(selected._1.map(_.id), Vector(id))
          assertEquals(selected._2, Map.empty[Bytes, Rejection])
      })
  }
