// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Id
import cats.effect.{IO, Ref}
import cats.mtl.Raise
import io.circe.Decoder
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Rational}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageScriptBlocks
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Build}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalResult, ExUnits, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.MemoryUtxoStore

class PreparedTablesSuite extends FailsOnUncaught:
  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](e: E): IO[A] = IO(fail(e.message))

  private val env =
    TxKit.env.copy(globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios))
  private val clock = PosixClock.total(env.globals.systemStart, env.geometry)

  // The release UTXO rules and consensus diff run on these exact signed bytes in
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
    yield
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
