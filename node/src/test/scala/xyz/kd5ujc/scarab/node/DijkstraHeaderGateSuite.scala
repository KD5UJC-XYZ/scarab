// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import cats.mtl.{Ask, Stateful, Tell}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  Anchor,
  BlockRef,
  ChainSelection,
  Compute,
  PraosConfig,
  SelectView,
  VolatileChain
}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{
  GenesisInternalProblem,
  Header,
  HeaderDefect,
  PeerError,
  Praos2Defect
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.selection.FailureClass
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era, NtNHeader, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile

/** The canonical header gate ([[HeaderCheck.forNodeChain]], the gate every peer session of the node
  * runs) on the public Leios testnet's headers under `--reference-build leios-rc-2026w51`, built
  * from the testnet's configuration by [[NodeSetup]] with nothing overridden (its maximum major
  * version is the configured 12, #54): from the chain's genesis, in Conway, its first headers
  * (`fixtures/leios/testnet-w49/headers-from-origin.tsv`), and from the testnet's ledger state at
  * slot 505,431 (`fixtures/leios/state-w49/testnet-505431`) the eight headers that follow it on
  * that chain (`fixtures/leios/testnet-w49/headers-after-505431.tsv`).
  */
class DijkstraHeaderGateSuite extends FailsOnUncaught:
  private given Tell[IO, GenesisInternalProblem] with
    val functor = summon[cats.Functor[IO]]
    def tell(problem: GenesisInternalProblem): IO[Unit] =
      IO.raiseError(new AssertionError(problem.message))

  private val testnet = Path.of("fixtures", "leios")
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)
  private lazy val setup = RecordedLeiosSetup
    .fromConfigFile(testnet.resolve("testnet-w49/config/config.json"))
    .fold(e => fail(e.message), identity)
  private lazy val praos: PraosConfig = setup.praos
  private lazy val anchor: MirrorState =
    val raw = Bytes.wrap(Files.readAllBytes(testnet.resolve("state-w49/testnet-505431/state")))
    val file =
      HaskellLedgerFile.decode(raw, StateLayout.Leios).fold(e => fail(e.render), identity)
    setup.mirrorStart.copy(ext = file.ext.getOrElse(fail("no Shelley-based ledger")))
  private val anchorTip = BlockRef(
    BigInt(505431),
    hex("f84c073be19118a95d48bd7a9997e1f1b65fc68b144c7bf29eca510388cc5176"),
    BigInt(24189)
  )
  private lazy val headers: Vector[Header] = read("headers-after-505431.tsv")

  /** The headers of a capture of `fixtures/leios/testnet`, each read from its ChainSync envelope.
    */
  private def read(file: String): Vector[Header] =
    Files
      .readAllLines(testnet.resolve("testnet-w49").resolve(file))
      .asScala
      .toVector
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map { line =>
        NtNHeader.codec
          .decode(hex(line.split('\t')(4)))
          .left
          .map(_.toString)
          .flatMap(Header.fromNtN(_, setup.geometry.byron.epochSlots).left.map(_.message))
          .fold(e => fail(e), identity)
      }

  /** A session of the canonical gate from the anchor's block, with `config` 's header rules: the
    * outcome of offering it every header, and its counts.
    */
  private def session(
      config: PraosConfig,
      from: Anchor[MirrorState] = Anchor(Some(anchorTip), anchor),
      offered: Vector[Header] = headers
  ) =
    val chain = VolatileChain[MirrorState](setup.geometry.k.toInt, from, Vector.empty)
    val selection = ChainSelection.Local(
      chain.anchor.point,
      from.block.fold(SelectView(-1, 0, None, 0, None))(b =>
        SelectView(b.blockNo, b.slot, None, 0, None)
      ),
      Vector.empty
    )
    for
      state <- Ref.of[IO, VolatileChain[MirrorState]](chain)
      given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = Ask.const[IO, ChainSelection.Local](selection)
      gate <- HeaderCheck
        .forNodeChain[IO, MirrorState](
          NodeHeaderRules(config, setup.globals, setup.byronRules, setup.handOver),
          Compute.inline[IO],
          10000
        )
        .start(chain.anchor.point)
      outcome <- Fault.fiber(
        gate.accept(offered.map(h => SyncEvent.RollForward(h, ChainSync.Tip.Origin)))
      )
      counts <- gate.counts
    yield (outcome, counts)

  test("the W49 network starts in Conway and the captured ledger is in Dijkstra") {
    assertEquals(praos.forks.maxMajorProtVer, 12)
    assertEquals(setup.mirrorStart.era, Era.Conway)
    assertEquals(anchor.era, Era.Dijkstra)
  }

  test("the gate validates the testnet's first headers from its genesis") {
    val first = read("headers-from-origin.tsv").take(50)
    session(praos, Anchor(None, setup.mirrorStart), first).map { (outcome, counts) =>
      assertEquals(outcome, Right(()))
      assertEquals(counts.validated, 50L)
    }
  }

  test("the gate validates the testnet's headers after its ledger state, every one") {
    session(praos).map { (outcome, counts) =>
      assertEquals(outcome, Right(()))
      assertEquals(counts.validated, headers.size.toLong)
    }
  }

  test("a defect of the node's own configuration ends the session uncharged, not as unsettled") {
    // a KES period of no slots: Praos2 reaches no verdict on the first header
    session(praos.copy(slotsPerKesPeriod = 0)).map { (outcome, counts) =>
      val expected = PeerError.HeaderUndecided(
        headers.head.point,
        HeaderDefect.Praos2(Praos2Defect.NonPositiveKesPeriod(0))
      )
      assertEquals(outcome, Left(Fault.Failed(expected)))
      assertEquals(FailurePolicy.classify(expected), FailureClass.NotThePeers)
      assertEquals(counts.validated, 0L)
    }
  }
