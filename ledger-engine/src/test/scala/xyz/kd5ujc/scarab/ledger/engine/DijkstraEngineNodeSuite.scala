// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.{MirrorClock, MirrorState, MirrorStep, Placement}
import xyz.kd5ujc.scarab.ledger.{Block, PlutusReleases, PosixClock, Verdicts}
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.ledger.era.IsPhase2Valid
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Globals, Hfc}
import xyz.kd5ujc.scarab.ledger.state.{
  Dijkstra,
  LedgerState,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo,
  TxIx
}
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraPoolEnv, DijkstraRead, DijkstraState, Rejection}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** The engine against the node in Dijkstra: the pool's judgment of each submission of
  * [[DijkstraVectors]], before the pool's measures and its second try of a peer's transaction; and
  * the one payment of `fixtures/dijkstra-devnet-w49`, whose block the reference's chain holds. Both
  * sides run the same rules, so what they agree on is no evidence about the reference but for that
  * payment's acceptance.
  */
class DijkstraEngineNodeSuite extends FunSuite:
  import DijkstraVectors.{Judged, WholeState, right}

  Judged.values.foreach { of =>
    test(s"${of.build.name}: the pool answers as the engine on every submission") {
      val globals = DijkstraVectors.globals(of.build)
      val backend = PlutusReleases.unsized(of.build)
      for
        group <- of.groups
        pool = DijkstraState.of(
          group.session.state(EngineEra.InDijkstra).getOrElse(fail("another era"))
        )
        env = DijkstraPoolEnv(
          group.slot.toBigInt,
          globals,
          globals.ledger.network,
          PosixClock.Forecast(globals.systemStart, group.history),
          backend.evaluator,
          backend.decoder,
          Verdicts.Direct
        )
        c <- group.cases
      do
        val engine = LedgerEngine.submit(group.session, c.submission)
        DijkstraRead.submitted(c.submission, of.build).map(pool.applyFull(_, env)) match
          case Left(_) =>
            engine match
              case Right(TxVerdict.Malformed(_)) => ()
              case other                         => fail(s"${c.name}: $other")
          case Right(Left(Rejection.DijkstraRefused(_, failures, _))) =>
            engine match
              case Right(TxVerdict.Refused(Failures.DijkstraMempool(found))) =>
                // a script's machine error has no equality but its own
                assertEquals(found.map(_.toString), failures.map(_.toString), c.name)
              case other => fail(s"${c.name}: $other")
          case Right(Right((next, _))) =>
            engine match
              case Right(TxVerdict.Accepted(after, _)) =>
                assertEquals(
                  after.state(EngineEra.InDijkstra).map(_.es.ls),
                  Some(next.ls),
                  c.name
                )
              case other => fail(s"${c.name}: $other")
          case Right(Left(other)) => fail(s"${c.name}: $other")
    }
  }

  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")
  private def hex(s: String): Bytes = right(Bytes.fromHex(s))

  test("the payment in block 40 of the devnet is accepted, to the state that block leaves") {
    val setup = right(NodeSetup.fromDirectory(ReferenceBuild.Leios)(devnet.resolve("genesis")))
    val globals = Globals(setup.globals, setup.geometry)
    val blocks = Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.nonEmpty)
      .map(l => hex(l.split('\t')(4)))
      .map(raw => right(Block.decode(raw, setup.geometry.byron.epochSlots)).header -> raw)
    def applied(state: MirrorState, n: Int): MirrorState =
      val (header, raw) = blocks(n)
      MirrorSteps
        .block(setup, state, header, raw, Some(setup.praos))
        .fold(f => fail(s"block $n: ${f.reason}"), identity)
    def dijkstra(nes: EraNes): NewEpochState[Dijkstra] = nes match
      case i: EraNes.InEra[e] =>
        i.era match
          case ShelleyBasedEra.SDijkstra => i.nes
          case other                     => fail(s"in $other")
    def inDijkstra(state: MirrorState): NewEpochState[Dijkstra] =
      MirrorStep.nesOf(state).map(dijkstra).getOrElse(fail("no Shelley-based ledger"))
    val before = (0 until 40).foldLeft(setup.mirrorStart)(applied)
    val slot = right(SlotNo.fromBigInt(blocks(40)._1.slot))
    val ticked = dijkstra(
      right(
        Hfc.tick(globals, setup.praos.forks.transition(setup.geometry.k))(
          EraNes.InEra(ShelleyBasedEra.SDijkstra, inDijkstra(before)),
          MirrorStep.afterVotingOf(before),
          slot
        )
      )
    )
    val history = MirrorClock.horizon(
      before,
      Placement(setup.geometry, setup.byronHistory, setup.praos.forks),
      Era.Dijkstra,
      slot.toBigInt
    )
    val session =
      right(Session.at(EngineEra.InDijkstra, ticked, slot, LedgerContext.of(globals, history)))
    val submitted = hex(
      right(
        parser
          .parse(Files.readString(devnet.resolve("transaction.json")))
          .flatMap(_.hcursor.get[String]("cborHex"))
      )
    )
    // the block's form: the same three parts and the flag
    val held = hex("84") ++ submitted.drop(1) ++ hex("f5")
    assert(blocks(40)._2.hex.contains(held.hex))
    val after = inDijkstra(applied(before, 40)).es.ls
    // as the reference writes it: the table of outputs also counts the blocks applied to it
    def written(nes: NewEpochState[Dijkstra], ls: LedgerState[Dijkstra]): WholeState =
      Judged.Leios.written(nes.copy[Dijkstra](es = nes.es.copy[Dijkstra](ls = ls)))
    Vector(
      LedgerEngine.submit(session, submitted),
      LedgerEngine.inBlock(session, held, TxIx.minBound)
    ).foreach {
      case Right(TxVerdict.Accepted(next, IsPhase2Valid.Phase2Valid)) =>
        // the block's own rule records its announcement after its transactions
        val found = next.state(EngineEra.InDijkstra).getOrElse(fail("another era"))
        val announced =
          found.es.ls.copy[Dijkstra](lastEbAnnouncement = after.lastEbAnnouncement)
        assertEquals(written(found, announced), written(found, after))
      case other => fail(s"$other")
    }
  }
