// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.IO
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import io.circe.parser
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import xyz.kd5ujc.scarab.ledger.{
  Block,
  Header,
  NodeError,
  PosixClock,
  ProviderDefect,
  StorageError,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.LedgerFailure.Unverifiable
import xyz.kd5ujc.scarab.ledger.era.{EraPParams, Version}
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraRuleDefect
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Hfc}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, SlotNo}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.{MirrorDijkstra, MirrorRules, NodeSetup}
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.node.mempool.TxKit.withProtocol
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era, ReferenceBuild}

/** What a selection prepared ahead of a Conway or a Dijkstra slot withholds, the transactions the
  * rules have no verdict on, leaves the pool by admission ticket once the attempt counts
  * ([[PreparedForging.Filled.withdrawal]]): a transaction that left the pool and was admitted again
  * after preparation judged it is another admission, never judged, and keeps its place.
  */
class PreparedWithdrawalSuite extends FailsOnUncaught:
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

  /** A witness verifier with a defect: no verdict on any signature. */
  private val defective: Verdicts = new Verdicts:
    export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, tpraosVrf}
    def witness(vkey: Bytes, signature: Bytes, message: Bytes) =
      Left(
        ProviderDefect.Ed25519(
          VerificationError.ImplementationFailure(IllegalStateException("test verifier"))
        )
      )

  /** Preparation from `pool` with the verifier that has no verdict. */
  private def preparing(pool: Mempool[IO], env: MempoolEnv): IO[PreparedForging[IO]] =
    val judging = IO.pure(env.copy(verdicts = defective))
    DijkstraSnapshots
      .ofPool[IO](pool, None, judging)
      .map(new PreparedForging[IO](ConwaySnapshots.ofPool[IO](pool, None, judging), _))

  private def offer(pool: Mempool[IO], raw: Bytes, id: Bytes): IO[Unit] =
    pool.add(raw, Source.Local).map(added => assertEquals(added, Right(id)))

  test(
    "a Conway preparation's withheld transactions leave by ticket: one admitted again since stays"
  ) {
    val ledger = TxKit.ledger(2)
    val (first, firstId) = TxKit.pay(1)
    val (second, secondId) = TxKit.pay(2)
    for
      pool <- Mempool.create[IO](Right(ledger), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, first, firstId) *> offer(pool, second, secondId)
      judged <- pool.snapshot
      // the slot's ledger is of another protocol version than the admissions': the Leios build
      // validates each transaction in full again, and the verifier has no verdict on a witness
      preparation <- preparing(pool, env)
      prepared <- preparation.conway(
        1001,
        ChainSync.Point.Origin,
        ledger.withProtocol(11),
        clock,
        IO.pure(1.hour)
      )
      // before the attempt counts, the first leaves the pool and is admitted again
      _ <- pool.removeTxsEvenIfValid(Set(firstId))
      _ <- offer(pool, first, firstId)
      again <- pool.snapshot
      filled = prepared._2
      _ <- filled.withdrawal.withdrawFrom(pool)
      after <- pool.snapshot
    yield
      val admitted = judged.entries.map(Mempool.Ticket.of)
      val readmitted = again.entries.filter(_.id == firstId).map(Mempool.Ticket.of)
      filled match
        case PreparedForging.Filled.Ahead(_, count, withheld) =>
          assertEquals(count, 0, "no transaction kept")
          assertEquals(withheld.keySet, admitted.toSet, "both admissions withheld by ticket")
          withheld.toVector.foreach {
            case (ticket, Rejection.Ledger(Unverifiable(id, ProviderDefect.Ed25519(_)))) =>
              assertEquals(id, ticket.id, "the verifier's defect is the withheld transaction's")
            case other => fail(s"not withheld for the verifier's defect: $other")
          }
        case other => fail(s"not a selection prepared ahead of the slot: $other")
      assertEquals(readmitted.size, 1, "the first admitted again")
      assert(readmitted.forall(!admitted.contains(_)), "the admission made again has a new ticket")
      assertEquals(
        after.entries.map(Mempool.Ticket.of),
        readmitted,
        "only the admission made since preparation is left"
      )
  }

  // the devnet's chain (`fixtures/dijkstra-devnet-w49`), whose block 40 holds its one Dijkstra
  // transaction: the only Dijkstra transaction whose inputs a recorded state holds
  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private lazy val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Leios)(devnet.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private def geometry = setup.praos.geometry

  private def transition = setup.praos.forks.transition(geometry.k)

  /** The devnet chain up to its block 40. */
  private lazy val chain: Vector[(Header, Bytes)] =
    Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.nonEmpty)
      .map(_.split('\t'))
      .take(41)
      .map { r =>
        val raw = hex(r(4))
        Block.decode(raw, geometry.byron.epochSlots).fold(e => fail(e.message), _.header) -> raw
      }

  /** The state before block 40, after the devnet's blocks up to 39. */
  private lazy val before40: IO[MirrorState] =
    val rules = new MirrorRules[IO](
      setup.praos,
      setup.globals,
      setup.byronRules,
      setup.handOver,
      setup.byronHistory,
      PlutusBackend.default
    )
    chain.take(40).foldLeftM(setup.mirrorStart) { case (state, (header, raw)) =>
      Handle
        .allow[NodeError](rules(state, header, raw))
        .rescue(e => IO(fail(s"block ${header.blockNo}: ${e.message}")))
    }

  private def tipOf(i: Int): BlockRef =
    val h = chain(i)._1
    BlockRef(h.slot, h.hash, h.blockNo)

  /** The transaction the devnet's wallet submitted, in its mempool form. */
  private lazy val submitted: Bytes =
    val json = parser.parse(Files.readString(devnet.resolve("transaction.json")))
    hex(json.flatMap(_.hcursor.get[String]("cborHex")).fold(e => fail(e.getMessage), identity))

  private def dijkstraEnv(state: MirrorState, tip: BlockRef): MempoolEnv =
    MempoolEnv(
      setup.globals,
      geometry,
      PlutusBackend.default.evaluator,
      PlutusBackend.default.decoder,
      clock = Some(era => setup.txClock.at(state, era, tip.slot + 1))
    )

  /** The state ticked to `slot`, Dijkstra's. */
  private def tickedAt(state: MirrorState, slot: BigInt): NewEpochState[Dijkstra] =
    Hfc
      .tick(Globals(setup.globals, geometry), transition)(
        MirrorStep.nesOf(state).getOrElse(fail("no ledger")),
        MirrorStep.afterVotingOf(state),
        SlotNo.fromBigInt(slot).fold(e => fail(e.toString), identity)
      )
      .map(MirrorDijkstra.inDijkstra)
      .fold(e => fail(e.toString), _.getOrElse(fail("not in Dijkstra")))

  private val versionOf = EraPParams.dijkstra.ppProtocolVersionL

  /** `nes` with the major protocol version of its parameters in force `major`. */
  private def underMajor(nes: NewEpochState[Dijkstra], major: Version): NewEpochState[Dijkstra] =
    val ls = nes.es.ls
    val gov = ls.utxo.gov
    nes.copy[Dijkstra](es =
      nes.es.copy[Dijkstra](ls =
        ls.copy[Dijkstra](utxo =
          ls.utxo.copy[Dijkstra](gov =
            gov.copy(cgsCurPParams = versionOf.modify(_.copy(pvMajor = major))(gov.cgsCurPParams))
          )
        )
      )
    )

  /** What a selection prepared ahead of `slot` on `ticked` from `pool` fills, with the verifier
    * that has no verdict.
    */
  private def preparedDijkstra(
      pool: Mempool[IO],
      env: MempoolEnv,
      ledger: DijkstraLedger,
      state: MirrorState,
      tip: BlockRef,
      ticked: NewEpochState[Dijkstra],
      slot: BigInt
  ): IO[PreparedForging.Filled] =
    for
      preparation <- preparing(pool, env)
      prepared <- preparation
        .dijkstra(
          slot,
          DijkstraParent((), Some(tip), ticked, ticked, None),
          ticked,
          setup.txClock.at(state, Era.Dijkstra, slot),
          Certification.Declined(CertifyDecision.NothingAnnounced),
          Capacity.dijkstraBlockUnit(ledger.params),
          _ => IO.pure(Capacity.endorserBlockCapacity(ledger.params)),
          IO.pure(1.hour)
        )
    yield prepared._2

  /** The tickets a selection prepared ahead of the slot withholds, each for the verifier's defect.
    */
  private def withheldTickets(filled: PreparedForging.Filled): Set[Mempool.Ticket] =
    filled match
      case PreparedForging.Filled.Ahead(_, count, withheld) =>
        assertEquals(count, 0, "no transaction kept")
        withheld.toVector.foreach {
          case (
                ticket,
                Rejection.DijkstraUnjudged(
                  Some(unjudged),
                  DijkstraUnjudged.Rules(
                    DijkstraRuleDefect.Ledger(Unverifiable(_, ProviderDefect.Ed25519(_)))
                  )
                )
              ) =>
            assertEquals(unjudged, ticket.id, "the verifier's defect is the withheld transaction's")
          case other => fail(s"not withheld for the verifier's defect: $other")
        }
        withheld.keySet
      case other => fail(s"not a selection prepared ahead of the slot: $other")

  test(
    "a Dijkstra preparation's withheld transaction leaves by ticket: the one admitted again since stays"
  ) {
    for
      state <- before40
      tip = tipOf(39)
      env = dijkstraEnv(state, tip)
      ledger <- PoolLedger.at(state, Some(tip), env, transition) match
        case Right(Right(d: DijkstraLedger)) => IO.pure(d)
        case other                           => IO(fail(s"not a Dijkstra ledger: $other"))
      pool <- Mempool.create[IO](Right(ledger), tip.slot, env, None, MempoolEvents.none[IO])
      id <- pool.add(submitted, Source.Local).map(_.fold(r => fail(r.message), identity))
      judged <- pool.snapshot
      admittedUnder = judged.entries.map(_.held) match
        case Vector(Held.InDijkstra(admitted)) => admitted.validated.protocolVersion.pvMajor
        case other                             => fail(s"not one Dijkstra admission: $other")
      slot = chain(40)._1.slot
      // the slot's ledger is of another major protocol version than the admission's: the Leios
      // build validates the transaction in full again, and the verifier has no verdict on a witness
      ticked = underMajor(tickedAt(state, slot), Version.lit(13))
      _ = assertNotEquals(versionOf.get(ticked.es.ls.utxo.gov.cgsCurPParams).pvMajor, admittedUnder)
      filled <- preparedDijkstra(pool, env, ledger, state, tip, ticked, slot)
      // before the attempt counts, it leaves the pool and is admitted again
      _ <- pool.removeTxsEvenIfValid(Set(id))
      _ <- offer(pool, submitted, id)
      again <- pool.snapshot
      _ <- filled.withdrawal.withdrawFrom(pool)
      after <- pool.snapshot
      // prepared again, the admission made since is withheld in turn, and leaves the pool
      refilled <- preparedDijkstra(pool, env, ledger, state, tip, ticked, slot)
      _ <- refilled.withdrawal.withdrawFrom(pool)
      emptied <- pool.snapshot
    yield
      val admitted = judged.entries.map(Mempool.Ticket.of)
      val readmitted = again.entries.map(Mempool.Ticket.of)
      assertEquals(withheldTickets(filled), admitted.toSet, "the admission withheld by ticket")
      assertEquals(readmitted.map(_.id), Vector(id), "the transaction admitted again")
      assert(readmitted.forall(!admitted.contains(_)), "the admission made again has a new ticket")
      assertEquals(
        after.entries.map(Mempool.Ticket.of),
        readmitted,
        "only the admission made since preparation is left"
      )
      assertEquals(
        withheldTickets(refilled),
        readmitted.toSet,
        "prepared again, the admission made since withheld by ticket"
      )
      assertEquals(
        emptied.entries.map(Mempool.Ticket.of),
        Vector.empty,
        "the withheld admission left the pool"
      )
  }
