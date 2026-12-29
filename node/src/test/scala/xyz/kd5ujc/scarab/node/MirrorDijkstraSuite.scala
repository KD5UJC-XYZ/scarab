// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.mtl.Handle
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value}
import xyz.kd5ujc.scarab.consensus.BlockNoVerdict
import xyz.kd5ujc.scarab.consensus.leios.{LeiosCertification, LeiosValidClaims, TipCommittee}
import xyz.kd5ujc.scarab.consensus.state.{
  EraLedgerState,
  MirrorState,
  MirrorStep,
  RestoredParams,
  ShelleyLedgerState,
  StateMirror
}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, MinSig, RbHash, SeatId}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  ChainError,
  DijkstraBlockDefect,
  EbAnnouncement,
  Header,
  LeiosCertRejection,
  NodeError,
  ProtocolParams,
  TxIn
}
import xyz.kd5ujc.scarab.ledger.era.Proposals as EraProposals
import xyz.kd5ujc.scarab.ledger.era.rules.{DijkstraClosure, LeiosClosureDefect}
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, LeiosSeat}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{
  DijkstraNotYet,
  EbHash,
  EbPoint,
  Era,
  LeiosTxHash,
  ReferenceBuild
}
import xyz.kd5ujc.scarab.storage.MemoryUtxoStore

/** Dijkstra blocks applied by the node's block rules (`MirrorRules`, [[MirrorDijkstra]]) in the
  * Leios build, as `Forker.applyBlock` applies them (ouroboros-consensus 2416493b
  * `Storage/LedgerDB/Forker.hs:624-687`):
  *   - the captured blocks with a reachable state, from it: the devnet chain from Origin (36 Conway
  *     blocks, then the 13 Dijkstra blocks, one with a transaction) and the public testnet's first
  *     two blocks from its genesis, each adopted as the reference adopted it;
  *   - a release build refuses a Dijkstra block as before ([[BlockFailure.NotYet]]);
  *   - a crafted certifying block on the devnet's states: a closure the store lacks stops the node
  *     ([[DijkstraBlockDefect.Closure]]); an invalid certificate, or one with no announcement, is
  *     the block's refusal; the closure is applied to the parent unticked, and makes the state the
  *     block that held its transaction made.
  *
  * Incomplete (CNF-2): the testnet's other captured blocks (8,562, the certifying 64,850 and the
  * announcing 64,853) and the certifying 97,276 have no reachable recorded state (only the state at
  * 97,273 is recorded, and 97,274 and 97,275 only as headers), so they are not applied; no
  * recording holds a certifying block with its endorser block's closure and the state before it, so
  * the closure's application is checked on a crafted block with a recorded transaction.
  */
class MirrorDijkstraSuite extends CatsEffectSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")

  private lazy val leiosSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Leios)(devnet.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  test("a certifying slot uses the Byron boundary learned on its selected parent") {
    devnetStates.map { states =>
      val parent = MirrorSteps.withConsensus(states.last)(c =>
        c.copy(byron = c.byron.copy(firstShelleyEpoch = Some(1)))
      )
      val geometry =
        leiosSetup.geometry.copy(byron = xyz.kd5ujc.scarab.ledger.ByronSpan.derived(10, 1000))
      val slot = 10 + geometry.epochSize
      val env = MirrorDijkstra.envAt(
        parent,
        slot,
        Era.Dijkstra,
        leiosSetup.praos.copy(geometry = geometry),
        leiosSetup.globals,
        leiosSetup.byronHistory,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default
      )
      assertEquals(env.globals.ledger.firstEpoch, BigInt(1))
      assertEquals(env.globals.geometry.epochOf(slot), BigInt(2))
      assertEquals(env.config.geometry, geometry.resolved(1))
    }
  }

  /** The devnet chain from Origin: 36 Conway blocks, then 13 Dijkstra blocks. */
  private lazy val devnetChain: Vector[(Header, Bytes)] =
    Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.nonEmpty)
      .map(_.split('\t'))
      .map { r =>
        val raw = hex(r(4))
        Block
          .decode(raw, leiosSetup.geometry.byron.epochSlots)
          .fold(e => fail(e.message), _.header) -> raw
      }

  /** The node's block rules, with a store behind the UTxO set or, `stored` off, the set in the
    * state.
    */
  private def rulesOf(
      setup: NodeSetup,
      stored: Boolean = true,
      parallel: Option[ParallelPlutus[IO]] = None
  ) =
    MemoryUtxoStore[IO].map(store =>
      new MirrorRules[IO](
        setup.praos,
        setup.globals,
        setup.byronRules,
        setup.handOver,
        setup.byronHistory,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
        utxoStore = Option.when(stored)(store),
        parallelPlutus = parallel
      )
    )

  /** Each block applied in turn from `start`: the states, or the first error and its index. */
  private def applyAll(
      rules: MirrorRules[IO],
      start: MirrorState,
      blocks: Vector[(Header, Bytes)]
  ): IO[Either[(Int, NodeError), Vector[MirrorState]]] =
    blocks.zipWithIndex
      .foldLeftM[IO, Either[(Int, NodeError), Vector[MirrorState]]](Right(Vector(start))) {
        case (Left(e), _) => IO.pure(Left(e))
        case (Right(states), ((header, raw), i)) =>
          Handle
            .allow[NodeError](rules(states.last, header, raw).map(s => Right(states :+ s)))
            .rescue(e => IO.pure(Left((i, e))))
      }

  test(
    "the devnet chain from Origin, Conway into Dijkstra, is the node's chain under the Leios build"
  ) {
    for
      rules <- rulesOf(leiosSetup)
      applied <- applyAll(rules, leiosSetup.mirrorStart, devnetChain)
    yield
      val states = applied.fold((i, e) => fail(s"block $i: ${e.message}"), identity).tail
      assertEquals(states.size, 49)
      assertEquals(states.map(_.era).count(_ == Era.Dijkstra), 13)
      assertEquals(states.last.era, Era.Dijkstra)
      assertEquals(
        StateMirror.anchorOf(states.last.ext.headerState.tip).map(_.blockNo),
        Some(BigInt(48))
      )
      // block 36 takes the chain into Dijkstra, and only it
      val crossings = states.indices
        .drop(1)
        .filter(i => MirrorRules.DijkstraCrossing.of(states(i - 1), states(i)).isDefined)
      assertEquals(crossings, IndexedSeq(36))
  }
  test(
    "the testnet's first two blocks from its genesis are the node's chain under the Leios build"
  ) {
    val testnet = Path.of("fixtures", "leios", "testnet-w49")
    val setup = RecordedLeiosSetup
      .fromConfigFile(testnet.resolve("config/config.json"))
      .fold(e => fail(e.message), identity)
    val blocks = Files
      .readAllLines(testnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map(_.split('\t'))
      .take(2)
      .map { r =>
        val raw = hex(r(5))
        Block
          .decode(raw, setup.geometry.byron.epochSlots)
          .fold(e => fail(e.message), _.header) -> raw
      }
    for
      rules <- rulesOf(setup)
      applied <- applyAll(rules, setup.mirrorStart, blocks)
      // and through the node's bounded workers, one, two, four and eight: the same states (#85)
      parallel <- Vector(1, 2, 4, 8).traverse { n =>
        ParallelPlutus.Workers
          .from(n)
          .fold(e => IO(fail(s"$e")), ParallelPlutus.create[IO](_))
          .flatMap(workers => rulesOf(setup, parallel = Some(workers)))
          .flatMap(rules => applyAll(rules, setup.mirrorStart, blocks))
          .map(n -> _)
      }
    yield
      parallel.foreach((n, states) => assertEquals(states, applied, s"$n workers"))
      val states = applied.fold((i, e) => fail(s"block $i: ${e.message}"), identity).tail
      assertEquals(states.map(_.era), Vector(Era.Conway, Era.Conway))
      assertEquals(
        StateMirror.anchorOf(states.last.ext.headerState.tip).map(_.blockNo),
        Some(BigInt(1))
      )
  }

  test(
    "the devnet chain through the node's bounded workers, one, two, four and eight: each state the serial rules' (#85)"
  ) {
    for
      serialRules <- rulesOf(leiosSetup, stored = false)
      serial <- applyAll(serialRules, leiosSetup.mirrorStart, devnetChain)
      parallel <- Vector(1, 2, 4, 8).traverse { n =>
        ParallelPlutus.Workers
          .from(n)
          .fold(e => IO(fail(s"$e")), ParallelPlutus.create[IO](_))
          .flatMap(workers => rulesOf(leiosSetup, stored = false, Some(workers)))
          .flatMap(rules => applyAll(rules, leiosSetup.mirrorStart, devnetChain))
          .map(n -> _)
      }
    yield
      val expected = serial.fold((i, e) => fail(s"block $i: ${e.message}"), identity)
      assertEquals(expected.map(_.era).count(_ == Era.Dijkstra), 13)
      parallel.foreach((n, states) => assertEquals(states, Right(expected), s"$n workers"))
  }

  // a restored Dijkstra state keeps its snapshot sidecar's records through the blocks it applies,
  // so the sidecar written at a later anchor still holds the fields of the eras before it (#826)
  test("the sidecar's records a restored Dijkstra state keeps survive the next block applied") {
    for
      rules <- rulesOf(leiosSetup, stored = false)
      applied <- applyAll(rules, leiosSetup.mirrorStart, devnetChain.take(38))
      states = applied.fold((i, e) => fail(s"block $i: ${e.message}"), identity)
      before = states.last
      _ = assertEquals(before.era, Era.Dijkstra)
      kept = Some(
        RestoredParams(
          ProtocolParams.empty.copy(d = Rational.one),
          Some(ProtocolParams.empty.copy(d = Rational.one))
        )
      )
      next <- applyAll(rules, before.copy(restored = kept), devnetChain.slice(38, 39))
    yield
      val after = next.fold((i, e) => fail(s"block $i: ${e.message}"), identity).last
      assertEquals(after.era, Era.Dijkstra)
      assertEquals(after.restored, kept)
  }

  test("a release build refuses a Dijkstra block as before (NotYet), from the state it follows") {
    def encoded(v: Value): Bytes =
      Cbor.encode(v).fold(e => fail(e.message), identity)
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val conwayRoot =
      Cbor.decode(conwayRaw, Cbor.Limits.Unbounded).fold(e => fail(e.message), identity)
    val conwayHeader = conwayRoot.value match
      case Value.Arr(xs) =>
        xs(1).value match
          case Value.Arr(parts) => parts(0)
          case other            => fail(s"expected block array, got $other")
      case other => fail(s"expected envelope array, got $other")
    val headerParts = conwayHeader.value match
      case Value.Arr(ps) => ps
      case other         => fail(s"expected header array, got $other")
    val headerBodyNodes = headerParts(0).value match
      case Value.Arr(ns) => ns
      case other         => fail(s"expected header body array, got $other")

    def releaseBlock(build: ReferenceBuild): (Header.Shelley, Bytes) =
      val bodyBytes =
        if build == ReferenceBuild.Release11_1 then Bytes.fromHex("84f680f6f6").toOption.get
        else Bytes.fromHex("8380f6f6").toOption.get
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      val headerBytes = Bytes.wrap(Array(0x82.toByte, 0x8a.toByte)) ++
        (headerBodyNodes.take(6).map(_.original) ++ Vector(sizeNode, hashNode) ++
          headerBodyNodes.drop(8).map(_.original)).foldLeft(Bytes.empty)(_ ++ _) ++
        headerParts(1).original
      val h = Header
        .fromRaw(
          Era.Dijkstra,
          headerBytes,
          xyz.kd5ujc.scarab.ledger.DecoderVersion.of(Era.Dijkstra),
          build
        )
        .fold(e => fail(e.message), identity)
      val rawBlock = Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++
        headerBytes ++ bodyBytes
      (h, rawBlock)

    devnetStates.map { states =>
      Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
        val (relHeader, relRaw) = releaseBlock(build)
        assertEquals(
          MirrorRules.applyBlock(
            states(36),
            relHeader,
            relRaw,
            leiosSetup.praos,
            leiosSetup.globals.copy(referenceBuild = build),
            leiosSetup.byronRules,
            leiosSetup.handOver,
            leiosSetup.byronHistory,
            xyz.kd5ujc.scarab.plutus.PlutusBackend.default
          ),
          Right(Left(BlockFailure.NotYet(DijkstraNotYet.Rules))),
          build.name
        )
      }
      val (header, raw) = devnetChain(36)
      // the same block and state under the Leios build: applied
      assert(
        MirrorRules
          .applyBlock(
            states(36),
            header,
            raw,
            leiosSetup.praos,
            leiosSetup.globals,
            leiosSetup.byronRules,
            leiosSetup.handOver,
            leiosSetup.byronHistory,
            xyz.kd5ujc.scarab.plutus.PlutusBackend.default
          )
          .exists(_.isRight)
      )
    }
  }

  // ---- a crafted certifying ranking block on the devnet chain's last state

  private def node(raw: Bytes): Node = Cbor.decode(raw).fold(e => fail(e.toString), identity)
  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")
  private def array(parts: Vector[Bytes]): Bytes =
    val n = parts.size
    parts.foldLeft(Bytes.fromArray(Array((0x80 + n).toByte)))(_ ++ _)
  private def encoded(v: Value): Bytes = Cbor.encode(v).fold(e => fail(e.toString), identity)

  /** The states after each block of the devnet chain. */
  private lazy val devnetStates: IO[Vector[MirrorState]] =
    rulesOf(leiosSetup, stored = false).flatMap(rules =>
      applyAll(rules, leiosSetup.mirrorStart, devnetChain)
        .map(_.fold((i, e) => fail(s"block $i: ${e.message}"), identity))
    )

  /** Block 48 of the devnet chain made the child of block 48 at `slot`, certifying with `cert`:
    * number 49, previous hash block 48's, the certificate flag set, an empty transaction list, and
    * the body its header commits to. Its KES signature is block 48's, so Praos2 refuses its header,
    * after the closure.
    */
  private def certifying(
      slot: BigInt,
      cert: Certificate,
      parent: Int = devnetChain.size - 1,
      declaredSize: Option[BigInt] = None
  ): (Header.Shelley, Bytes) =
    val (parentHeader, _) = devnetChain(parent)
    val (_, lastBlock) = devnetChain.last
    val outer = items(node(lastBlock))
    val inner = items(outer(1))
    val signed = items(inner(0))
    val body = array(
      Vector(encoded(Value.Arr(Vector.empty)), cert.encode, encoded(Value.Null))
    )
    val fields = items(signed(0))
      .map(_.original)
      .updated(0, encoded(Value.UInt(BigInt(parent + 1))))
      .updated(1, encoded(Value.UInt(slot)))
      .updated(2, encoded(Value.ByteString(parentHeader.hash)))
      .updated(6, encoded(Value.UInt(declaredSize.getOrElse(BigInt(body.size)))))
      .updated(7, encoded(Value.ByteString(Blake2b.hash256.hash(body))))
      .updated(10, encoded(Value.Bool(true)))
    val header = array(Vector(array(fields), signed(1).original))
    val raw = array(Vector(outer(0).original, array(Vector(header, body))))
    val decoded =
      Block.decode(raw, leiosSetup.geometry.byron.epochSlots).fold(e => fail(e.message), identity)
    decoded.header match
      case h: Header.Shelley => (h, raw)
      case other             => fail(s"not a Shelley-based header: $other")

  private lazy val keys = Vector.tabulate(3)(i => key(400 + i))
  private lazy val committee: TipCommittee = right(
    LeiosCertification.tipCommittee(
      LeiosCommittee(keys.map((_, vk) => LeiosSeat(Rational(1, 3), Some(vk.bytes)))),
      Rational(1, 2)
    )
  )
  private def signedOver(hash: Bytes): Certificate =
    val rb = RbHash.fromBytes(hash).getOrElse(fail("not 32 bytes"))
    right(
      Certificate.aggregate(
        committee.committee,
        (0 until 3)
          .map(i => right(SeatId.fromInt(i)) -> right(MinSig.sign(keys(i)._1, rb.signable)))
          .toMap
      )
    )

  private val eb: EbHash = EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(7.toByte)))

  /** The parent's bookkeeping. */
  private def preOf(state: MirrorState): MirrorRules.Pre =
    MirrorRules.Pre(
      MirrorStep.nesOf(state).getOrElse(fail("no ledger")),
      state.protocol,
      state.consensus,
      state.plutus,
      entered = false
    )

  /** The references of an endorser block whose closure is `closure`, as the store writes its body
    * (`LeiosEb.encode`), and the announcement of them: their hash and size.
    */
  private def referencesOf(closure: Vector[(LeiosTxHash, Bytes)]): Bytes =
    xyz.kd5ujc.scarab.storage.LeiosEb
      .encode(closure.map((t, b) => t -> xyz.kd5ujc.scarab.protocol.LeiosWord.Word32.wrap(b.size)))
  private def announcementOf(references: Bytes): EbAnnouncement =
    EbAnnouncement(EbHash.fromBytes(Blake2b.hash256.hash(references)), references.size.toLong)

  /** `state` with its ledger state's last announcement `announced`, made by the header `announcer`,
    * unapplied, as BBODY records one (cardano-ledger 2db03976 `Bbody.hs:490-502`); or none.
    */
  private def announcing(
      state: MirrorState,
      announcer: Header,
      announced: Option[EbAnnouncement]
  ): MirrorState =
    val recorded = announced.map(a =>
      xyz.kd5ujc.scarab.ledger.state.EbAnnouncement(
        a,
        xyz.kd5ujc.scarab.ledger.state.SlotNo.fromUnsigned(announcer.slot.toLong),
        xyz.kd5ujc.scarab.ledger.state.Hash32
          .fromBytes(announcer.hash)
          .fold(e => fail(e.toString), identity),
        isApplied = false
      )
    )
    state.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        val field = ShelleyLedgerState
          .nes[e]
          .andThen(xyz.kd5ujc.scarab.ledger.state.NewEpochState.es[e])
          .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[e])
          .andThen(xyz.kd5ujc.scarab.ledger.state.LedgerState.lastEbAnnouncement[e])
        state.copy(ext =
          state.ext.copy(ledgerState =
            state.ext.ledgerState.withState(
              EraLedgerState.InShelleyEra(i.era, field.replace(recorded)(i.state))
            )
          )
        )
      case EraLedgerState.ByronCurrent(_) => fail("a Byron state")

  /** What the store holds for an endorser block whose closure `closure` gives: its references as
    * the store writes a body of those transactions, and the closure.
    */
  private def stored(
      closure: EbHash => Option[Vector[(LeiosTxHash, Bytes)]]
  ): EbHash => MirrorDijkstra.Stored = h =>
    val txs = closure(h)
    (txs.map(referencesOf), txs)

  /** The endorser block `block` applies on `state` (`applyEndorserBlockIfCertified`), as the store
    * holds it, its closure from `closure`.
    */
  private def readOf(
      state: MirrorState,
      block: (Header.Shelley, Bytes),
      closure: EbHash => Option[Vector[(LeiosTxHash, Bytes)]],
      rejected: Option[LeiosCertRejection] = None
  ): MirrorDijkstra.Read =
    val certifies = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlock
      .decode(block._2)
      .fold(e => fail(e.toString), _.blockBody.leiosCert.isDefined)
    MirrorDijkstra.Read(
      None,
      MirrorStep
        .nesOf(state)
        .flatMap(MirrorDijkstra.announcedPoint(_, certifies))
        .map(
          MirrorDijkstra.resolve[cats.Id](_, eb => stored(closure)(eb.hash), ReferenceBuild.Leios)
        ),
      rejected
    )

  private def applyCertifying(
      state: MirrorState,
      block: (Header.Shelley, Bytes),
      closure: EbHash => Option[Vector[(LeiosTxHash, Bytes)]],
      rejected: Option[LeiosCertRejection] = None
  ): MirrorDijkstra.Applied =
    MirrorDijkstra(
      state,
      preOf(state),
      block._1,
      block._2,
      leiosSetup.praos,
      leiosSetup.globals,
      leiosSetup.byronHistory,
      xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
      readOf(state, block, closure, rejected)
    )

  /** BBODY's failures of a refusal, or the test's. */
  private def bbodyFailures(applied: MirrorDijkstra.Applied) = applied match
    case Right(Left(BlockFailure.DijkstraBbody(failures))) => failures.toChain.toVector
    case other                                             => fail(s"not BBODY's refusal: $other")

  private def isLeiosCertFailure(
      f: xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure[
        xyz.kd5ujc.scarab.ledger.state.Dijkstra
      ]
  ): Boolean = f match
    case xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure.LeiosCertFailure(_) => true
    case _                                                                               => false

  // `applyEndorserBlockIfCertified` (ouroboros-consensus e22007791 `Forker.hs:518-545`): an endorser
  // block the store must hold (`ResolveEndorserBlock`, `:639-644`) and decode (`ExnCannotApplyEndorserBlock`,
  // `:646-650`), else the node stops
  test("a certified endorser block the store lacks stops the node, never applied as empty") {
    devnetStates.map { states =>
      val parent = announcing(states.last, devnetChain.last._1, Some(EbAnnouncement(eb, 100L)))
      val block = certifying(BigInt(272), signedOver(devnetChain.last._1.hash))
      assertEquals(
        applyCertifying(parent, block, _ => None),
        Left(
          ChainError.DijkstraBlock(
            BigInt(272),
            DijkstraBlockDefect.Closure(LeiosClosureDefect.ReferencesMissing(eb))
          )
        )
      )
      // the body held, empty: no endorser block lists no transaction (`Endorser.hs:66-69`,
      // cardano-ledger 2db03976), so its references do not decode
      applyCertifying(parent, block, h => Option.when(h == eb)(Vector.empty)) match
        case Left(
              ChainError.DijkstraBlock(
                _,
                DijkstraBlockDefect.Closure(LeiosClosureDefect.ReferencesUndecodable(`eb`, _))
              )
            ) =>
          ()
        case other => fail(s"not stopped on the empty references: $other")
    }
  }

  // the certificate is BBODY's alone (LEIOSCERT, cardano-ledger 2db03976 `Bbody.hs:464-488`)
  test("a certificate without an announcement, or an invalid one, is BBODY's refusal, not a stop") {
    devnetStates.map { states =>
      val good = certifying(BigInt(272), signedOver(devnetChain.last._1.hash))
      // no announcement in the parent's ledger: no endorser block applied, and none read
      val unannounced = announcing(states.last, devnetChain.last._1, None)
      assertEquals(readOf(unannounced, good, _ => None).certified, None)
      assert(
        bbodyFailures(applyCertifying(unannounced, good, _ => None)).contains(
          xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure
            .LeiosCertWithoutEbAnnouncement[xyz.kd5ujc.scarab.ledger.state.Dijkstra]()
        )
      )
      // announced and held: the endorser block applies, and LEIOSCERT refuses a certificate over
      // another hash than the announcing header's
      val closure = Vector(
        LeiosTxHash.fromBytes(Blake2b.hash256.hash(testnetProposal)) -> testnetProposal
      )
      val announced = announcementOf(referencesOf(closure))
      val parent = announcing(states.last, devnetChain.last._1, Some(announced))
      val forged = certifying(BigInt(272), signedOver(Bytes.fromArray(Array.fill(32)(9.toByte))))
      val failures =
        bbodyFailures(
          applyCertifying(parent, forged, h => Option.when(h == announced.hash)(closure))
        )
      assert(failures.exists(isLeiosCertFailure), failures.toString)
    }
  }

  // `checkLeiosCert` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:1503-1545`)
  // for a certifying block whose claim chain selection's check did not decide: the certificate is
  // judged before the endorser block is applied ([[LeiosClaimCheck.backstop]]), and its rejection
  // refuses the block with the arrival's failure (`ExtValidationErrorLeiosCert`, `:532-540`)
  // whatever the endorser block; a certificate that holds leaves the endorser block's stop as it was
  test(
    "a certificate judged invalid refuses its block before an endorser block that cannot apply"
  ) {
    devnetStates.map { states =>
      val block = certifying(BigInt(272), signedOver(devnetChain.last._1.hash))
      val rejection =
        LeiosCertRejection.Invalid(xyz.kd5ujc.scarab.crypto.bls.VerificationError.InvalidSignature)
      val good = Vector(
        LeiosTxHash.fromBytes(Blake2b.hash256.hash(testnetProposal)) -> testnetProposal
      )
      val goodAnnounced = announcementOf(referencesOf(good))
      // the announced size one more than the stored references' (`InvalidEndorserBlockReferences`)
      val wrongSize = EbAnnouncement(goodAnnounced.hash, goodAnnounced.size + 1)
      // a transaction of the hash and size the references give whose bytes do not decode
      val garbage = Bytes.fromArray(Array.fill(testnetProposal.size)(0xff.toByte))
      val undecodable = Vector(LeiosTxHash.fromBytes(Blake2b.hash256.hash(garbage)) -> garbage)
      val undecodableAnnounced = announcementOf(referencesOf(undecodable))
      def parentOf(announced: EbAnnouncement) =
        announcing(states.last, devnetChain.last._1, Some(announced))
      def holding(announced: EbAnnouncement, closure: Vector[(LeiosTxHash, Bytes)]) =
        (h: EbHash) => Option.when(h == announced.hash)(closure)
      // the size announced is not the references': the stop of the references the ledger refuses
      applyCertifying(parentOf(wrongSize), block, holding(wrongSize, good)) match
        case Left(
              ChainError.DijkstraBlock(
                _,
                DijkstraBlockDefect.Closure(LeiosClosureDefect.InvalidReferences(_))
              )
            ) =>
          ()
        case other => fail(s"not the stop of the references the ledger refuses: $other")
      assertEquals(
        applyCertifying(parentOf(wrongSize), block, holding(wrongSize, good), Some(rejection)),
        Right(Left(BlockFailure.LeiosCert(rejection)))
      )
      // a transaction that does not decode: the stop of the undecodable closure
      applyCertifying(
        parentOf(undecodableAnnounced),
        block,
        holding(undecodableAnnounced, undecodable)
      ) match
        case Left(
              ChainError.DijkstraBlock(
                _,
                DijkstraBlockDefect.Closure(LeiosClosureDefect.TxUndecodable(eb, tx, _))
              )
            ) =>
          assertEquals(eb, undecodableAnnounced.hash)
          assertEquals(tx, undecodable.head._1)
        case other => fail(s"not the stop of the undecodable transaction: $other")
      assertEquals(
        applyCertifying(
          parentOf(undecodableAnnounced),
          block,
          holding(undecodableAnnounced, undecodable),
          Some(rejection)
        ),
        Right(Left(BlockFailure.LeiosCert(rejection)))
      )
      // an endorser block the store lacks
      assertEquals(
        applyCertifying(parentOf(goodAnnounced), block, _ => None, Some(rejection)),
        Right(Left(BlockFailure.LeiosCert(rejection)))
      )
      // each rejection is the failure of its own kind, the arrival's
      Vector(
        LeiosCertRejection.AtGenesis,
        LeiosCertRejection.WithoutCommittee,
        rejection
      ).foreach(r =>
        assertEquals(
          applyCertifying(parentOf(goodAnnounced), block, holding(goodAnnounced, good), Some(r)),
          Right(Left(BlockFailure.LeiosCert(r)))
        )
      )
      // a certificate that holds over an endorser block that applies: BBODY's verdict as before
      // (LEIOSCERT refuses it here, as this committee is not the devnet's)
      val applied = bbodyFailures(
        applyCertifying(parentOf(goodAnnounced), block, holding(goodAnnounced, good))
      )
      assert(applied.exists(isLeiosCertFailure), applied.toString)
    }
  }

  // the public testnet's first proposal, a parameter change of keys 45 and 46 its ledger admitted
  // (`fixtures/reference/leios-testnet-chain-contexts`): the state's governance record, the era's,
  // holds it (#85)
  private lazy val testnetProposal: Bytes =
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
    DijkstraCorpus.chainContextCases
      .map(j => DijkstraCorpus.hex(DijkstraCorpus.str(j, "bytes")))
      .find { raw =>
        val tx = DijkstraClosure.deserializeTxForLeios(raw).fold(e => fail(e.toString), identity)
        xyz.kd5ujc.scarab.ledger.era.EraTxBody.dijkstra
          .proposalProcedures[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
            xyz.kd5ujc.scarab.ledger.era.EraTx.dijkstra
              .body[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](tx)(using
                xyz.kd5ujc.scarab.ledger.era.BothLevels.Top
              )
          )(using xyz.kd5ujc.scarab.ledger.era.BothLevels.Top)
          .toVector
          .nonEmpty
      }
      .getOrElse(fail("no proposal in the testnet's transactions"))

  // `foldMap snd eb <> blockTxsTotals blk` (`applyBlock`, ouroboros-consensus ee9649b0
  // `Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:515`)
  test("a certifying block's totals are its endorser block's transactions and its own") {
    import xyz.kd5ujc.scarab.ledger.TxsTotals
    import xyz.kd5ujc.scarab.ledger.state.Word64
    devnetStates.map { states =>
      val closure = RecordedLeiosClosure.stored
      val announced = announcementOf(referencesOf(closure))
      val parent = announcing(states.last, devnetChain.last._1, Some(announced))
      val certifier = certifying(BigInt(272), signedOver(devnetChain.last._1.hash))
      val certified =
        readOf(parent, certifier, h => Option.when(h == announced.hash)(closure))
      // the count is the closure's; `sizeTxF` leaves out the validity flag's byte of each stored
      // transaction (`[body, witnesses, is_valid, auxiliary data]`); payments declare no units
      val ofClosure = TxsTotals(
        Word64.fromUnsigned(323L),
        Word64.fromUnsigned(closure.map(_._2.size.toLong - 1L).sum),
        Word64.zero,
        Word64.zero
      )
      assertEquals(MirrorDijkstra.txsTotals(certified), ofClosure)
      // with a recorded block's own transaction beside them
      val own = devnetChain.map(_._2).collectFirstSome { raw =>
        xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlock
          .decode(raw)
          .toOption
          .map(b => MirrorDijkstra.Read(Some(Right(b)), None, None))
          .filter(MirrorDijkstra.txsTotals(_).txs != Word64.zero)
      }
      val withOwn = own.getOrElse(fail("no block with a transaction"))
      val alone = MirrorDijkstra.txsTotals(withOwn)
      assertEquals(alone.txs, Word64.fromUnsigned(1L))
      assertEquals(
        MirrorDijkstra.txsTotals(certified.copy(block = withOwn.block)),
        ofClosure |+| alone
      )
      assertEquals(MirrorDijkstra.txsTotals(MirrorDijkstra.Read.none).txs, Word64.zero)
    }
  }

  test("a valid proposal of a key Dijkstra adds is applied, and the state holds it (#85)") {
    devnetStates.map { states =>
      val held = LeiosTxHash.fromBytes(Blake2b.hash256.hash(testnetProposal))
      val closure = Vector(held -> testnetProposal)
      val announced = announcementOf(referencesOf(closure))
      val parent = announcing(states.last, devnetChain.last._1, Some(announced))
      val block = certifying(BigInt(272), signedOver(devnetChain.last._1.hash))
      val pre = preOf(parent)
      val env = MirrorDijkstra.envOf(
        parent,
        block._1,
        leiosSetup.praos,
        leiosSetup.globals,
        leiosSetup.byronHistory,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default
      )
      // the endorser block applied to the unticked parent: its proposal in the state's governance
      // state, and the announcement marked applied
      MirrorDijkstra
        .applyEndorserBlockIfCertified(
          env,
          parent,
          pre.nes,
          certifies = true,
          readOf(parent, block, h => Option.when(h == announced.hash)(closure)).certified
        )
        .value match
        case Right(Right(applied)) =>
          val nes = MirrorDijkstra.inDijkstra(applied).getOrElse(fail("not a Dijkstra state"))
          val keys = EraProposals
            .proposalsActions(nes.es.ls.utxo.gov.cgsProposals)
            .map(_.gasAction)
            .collect { case xyz.kd5ujc.scarab.ledger.era.GovAction.ParameterChange(_, u, _) =>
              xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraProposals.updateKeys(u).toSet
            }
          assertEquals(keys, Vector(Set(BigInt(45), BigInt(46))))
          assertEquals(nes.es.ls.lastEbAnnouncement.map(_.isApplied), Some(true))
        case other => fail(s"the endorser block not applied: $other")
    }
  }

  // the forger's certifying path (`partitionMempool`'s `resolveAndApplyLeiosClosure`,
  // `NodeKernel/Forge.hs:826-857` at ouroboros-consensus 2416493b) on a closure that holds the
  // testnet's keys-45/46 proposal: the closure applies on the era types and the pool's snapshot is
  // taken on the state that holds the proposal; only a closure that does not apply stops the node
  test(
    "the forger certifies a closure holding the keys-45/46 proposal; a missing closure stops it"
  ) {
    import xyz.kd5ujc.scarab.consensus.BlockRef
    import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
    import xyz.kd5ujc.scarab.ledger.StorageError
    import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
    import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
    import xyz.kd5ujc.scarab.node.forge.{
      BlockBuilder,
      DijkstraForge,
      DijkstraParent,
      DijkstraSnapshot,
      DijkstraSnapshots
    }
    import xyz.kd5ujc.scarab.node.mempool.EbMeasure
    import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
    given cats.mtl.Raise[IO, StorageError] with
      def functor = cats.Functor[IO]
      def raise[E <: StorageError, A](e: E): IO[A] = IO(fail(e.message))
    def keysOf(nes: NewEpochState[Dijkstra]) = EraProposals
      .proposalsActions(nes.es.ls.utxo.gov.cgsProposals)
      .map(_.gasAction)
      .collect { case xyz.kd5ujc.scarab.ledger.era.GovAction.ParameterChange(_, u, _) =>
        xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraProposals.updateKeys(u).toSet
      }
    devnetStates.flatMap { states =>
      val parent = states.last
      val tipHeader = devnetChain.last._1
      val tip = BlockRef(tipHeader.slot, tipHeader.hash, tipHeader.blockNo)
      val held = LeiosTxHash.fromBytes(Blake2b.hash256.hash(testnetProposal))
      val closure = Vector(held -> testnetProposal)
      val announced = announcementOf(referencesOf(closure))
      val announcedParent = announcing(parent, tipHeader, Some(announced))
      val unticked = MirrorStep
        .nesOf(announcedParent)
        .flatMap(MirrorDijkstra.inDijkstra)
        .getOrElse(fail("no Dijkstra"))
      val point = EbPoint(Word64.clamped(tip.slot), announced.hash)
      val slot = BigInt(272)
      def certifier(stored: Option[Vector[(LeiosTxHash, Bytes)]]) = LeiosCertifier[IO](
        MirrorDijkstraSuite.Holding(stored.map(point -> _).toMap),
        _ => IO.pure(None),
        None,
        (state, at) =>
          MirrorDijkstra.envAt(
            state,
            at,
            Era.Dijkstra,
            leiosSetup.praos,
            leiosSetup.globals,
            leiosSetup.byronHistory,
            xyz.kd5ujc.scarab.plutus.PlutusBackend.default
          )
      )
      // what the pool's snapshot is taken on: the parent with the closure applied, ticked
      def recording(seen: cats.effect.Ref[IO, Option[NewEpochState[Dijkstra]]]) =
        new DijkstraSnapshots[IO]:
          def forSlot(
              ticked: NewEpochState[Dijkstra],
              tip: Option[xyz.kd5ujc.scarab.codec.Bytes],
              at: BigInt,
              clock: xyz.kd5ujc.scarab.ledger.PosixClock,
              limits: xyz.kd5ujc.scarab.node.forge.SnapshotFor.Limits
          )(using cats.mtl.Raise[IO, StorageError]) =
            seen.set(Some(ticked)).as(DijkstraSnapshot.empty)
          def certifying(
              eb: xyz.kd5ujc.scarab.protocol.EbHash,
              tip: Option[xyz.kd5ujc.scarab.codec.Bytes],
              base: NewEpochState[Dijkstra]
          )(using cats.mtl.Raise[IO, StorageError]) = IO.unit
          def certifyingFor(
              eb: xyz.kd5ujc.scarab.protocol.EbHash,
              tip: Option[xyz.kd5ujc.scarab.codec.Bytes],
              at: BigInt
          ) = IO.pure(None)
      val parentOf = DijkstraParent(announcedParent, Some(tip), unticked, unticked, Some(point))
      val cert = signedOver(tip.hash)
      val decision = CertifyDecision.Certify(cert, point)
      def partition(c: forge.LeiosCertifying[IO, MirrorState], s: DijkstraSnapshots[IO]) =
        Handle
          .allow[Fatal](
            DijkstraForge
              .partition[IO, MirrorState](
                slot,
                parentOf,
                decision,
                TxMeasure.zero,
                EbMeasure.zero,
                s,
                c,
                nes => Right(nes),
                leiosSetup.txClock.at(announcedParent, Era.Dijkstra, slot)
              )
              .map(Right(_))
          )
          .rescue(f => IO.pure(Left(f)))
      for
        seen <- cats.effect.Ref.of[IO, Option[NewEpochState[Dijkstra]]](None)
        applied <- partition(certifier(Some(closure)), recording(seen))
        snapshotState <- seen.get
        missing <- partition(certifier(None), DijkstraSnapshots.unadmitted[IO])
      yield
        applied match
          case Right(split) =>
            split.body match
              case BlockBuilder.Assembly.InDijkstra(body, None) =>
                assertEquals(body.leiosCertificate, Some(cert))
                assertEquals(body.transactions, Vector.empty)
              case other => fail(s"not a certifying body: $other")
          case Left(f) => fail(s"the forger stopped on a valid closure: ${f.message}")
        assertEquals(keysOf(unticked), Vector.empty)
        assertEquals(
          snapshotState.map(keysOf),
          Some(Vector(Set(BigInt(45), BigInt(46))))
        )
        // an endorser block the store does not hold is the reference's `error`: the node stops
        missing match
          case Left(Fatal.Internal(xyz.kd5ujc.scarab.ledger.ChainError.DijkstraBlock(_, d))) =>
            assertEquals(
              d,
              DijkstraBlockDefect.Closure(LeiosClosureDefect.ReferencesMissing(announced.hash))
            )
          case other => fail(s"a missing closure did not stop the forger: $other")
    }
  }

  test(
    "a failure of the era's types is the bytes' refusal; the node's readings that disagree are its own"
  ) {
    import xyz.kd5ujc.scarab.ledger.era.EraTxError
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlockError
    val refused = EraTxError.NotInEra(xyz.kd5ujc.scarab.ledger.era.EraField.Update)
    assertEquals(DijkstraBlockError.of(refused), DijkstraBlockError.Era(refused))
    Vector(EraTxError.ScriptsReadAgain, EraTxError.WitnessDataReadAgain, EraTxError.OtherLevel)
      .foreach { own =>
        assertEquals(DijkstraBlockError.of(own), DijkstraBlockError.Projection(own))
        assertEquals(
          BlockNoVerdict.ofDijkstra(DijkstraBlockDefect.Projection(own)),
          Some(BlockNoVerdict.Projection(own))
        )
      }
    // a closure the store lacks stays a stop
    assertEquals(
      BlockNoVerdict.ofDijkstra(DijkstraBlockDefect.Closure(LeiosClosureDefect.Missing(eb))),
      None
    )
  }

  // `applyHelper` (ouroboros-consensus 2416493b `Ledger/Extended.hs:297-311`): BBODY, then the
  // header; the declared size is BBODY's (cardano-ledger 9df9f98c `Dijkstra/Rules/Bbody.hs:362`)
  test("a wrong declared size reaches BBODY, whose refusal comes before the header's") {
    devnetStates.map { states =>
      val closure = Vector(
        LeiosTxHash.fromBytes(Blake2b.hash256.hash(testnetProposal)) -> testnetProposal
      )
      val announced = announcementOf(referencesOf(closure))
      val parent = announcing(states.last, devnetChain.last._1, Some(announced))
      val cert = signedOver(devnetChain.last._1.hash)
      val right = certifying(BigInt(272), cert)
      val actual = right._1.bodySize
      // the body hash is right, the declared size one more; its KES signature also fails Praos2
      val wrong = certifying(BigInt(272), cert, declaredSize = Some(actual + 1))
      val held = (h: EbHash) => Option.when(h == announced.hash)(closure)
      def wrongSize(
          f: xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure[
            xyz.kd5ujc.scarab.ledger.state.Dijkstra
          ]
      ) = f match
        case xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure
              .WrongBlockBodySizeBBODY(_) =>
          true
        case _ => false
      val failures = bbodyFailures(applyCertifying(parent, wrong, held))
      assert(
        failures.exists {
          case xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure
                .WrongBlockBodySizeBBODY(m) =>
            m.supplied == actual.toLong && m.expected == actual.toLong + 1
          case _ => false
        },
        failures.toString
      )
      // the right size: BBODY's verdict is still the block's, before the header's, now its
      // certificate's (this committee is not the devnet's), and not the size's
      val rightFailures = bbodyFailures(applyCertifying(parent, right, held))
      assert(!rightFailures.exists(wrongSize), rightFailures.toString)
      assert(rightFailures.exists(isLeiosCertFailure), rightFailures.toString)
    }
  }

  // a Dijkstra block's checkpoint is Praos2's envelope's, checked in `validateHeader` after the ledger
  // (`applyHelper`, ouroboros-consensus 2416493b `Ledger/Extended.hs:297-311`)
  test("a Dijkstra block that misses a checkpoint is refused by Praos2's envelope, after BBODY") {
    devnetStates.flatMap { states =>
      val (header, raw) = devnetChain(37)
      val other = Bytes.fromArray(Array.fill(32)(5.toByte))
      val checkpointed = leiosSetup.praos.copy(checkpoints =
        xyz.kd5ujc.scarab.consensus.HeaderCheckpoints(Map(header.blockNo -> other))
      )
      MemoryUtxoStore[IO].flatMap { store =>
        val rules = new MirrorRules[IO](
          checkpointed,
          leiosSetup.globals,
          leiosSetup.byronRules,
          leiosSetup.handOver,
          leiosSetup.byronHistory,
          xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
          utxoStore = Some(store)
        )
        Handle
          .allow[NodeError](rules(states(37), header, raw).map(_ => None))
          .rescue(e => IO.pure(Some(e)))
          .map {
            case Some(
                  xyz.kd5ujc.scarab.ledger.ValidationError(
                    _,
                    BlockFailure.Praos2(xyz.kd5ujc.scarab.ledger.Praos2Error.Envelope(_))
                  )
                ) =>
              ()
            case other => fail(s"not Praos2's checkpoint refusal: $other")
          }
      }
    }
  }

  // `ledgerAnnouncedLeiosPoint (ledgerState st) <* blockLeiosCert blk` (ouroboros-consensus
  // e22007791 `Forker.hs:532`): read only for a block with a certificate on an announcing parent
  test(
    "the endorser block is read where the parent's ledger announced one and the block certifies"
  ) {
    import cats.data.State
    type Recorded[A] = State[Vector[EbPoint], A]
    devnetStates.map { states =>
      val closure = Vector(
        LeiosTxHash.fromBytes(Blake2b.hash256.hash(testnetProposal)) -> testnetProposal
      )
      val announced = announcementOf(referencesOf(closure))
      val parent = announcing(states.last, devnetChain.last._1, Some(announced))
      val unannounced = announcing(states.last, devnetChain.last._1, None)
      def read(state: MirrorState, certifies: Boolean) =
        MirrorStep
          .nesOf(state)
          .flatMap(MirrorDijkstra.announcedPoint(_, certifies))
          .traverse(p =>
            MirrorDijkstra.resolve[Recorded](
              p,
              eb =>
                State(asked =>
                  (
                    asked :+ eb,
                    stored(x => Option.when(x == announced.hash)(closure))(eb.hash)
                  )
                ),
              ReferenceBuild.Leios
            )
          )
          .run(Vector.empty)
          .value
      assertEquals(read(unannounced, certifies = true), (Vector.empty, None))
      assertEquals(read(parent, certifies = false), (Vector.empty, None))
      read(parent, certifies = true) match
        case (asked, Some(MirrorDijkstra.Certified(point, Right(endorser)))) =>
          assertEquals(asked, Vector(point))
          assertEquals(point.hash, announced.hash)
          assertEquals(point.slot.toBigInt, devnetChain.last._1.slot)
          assertEquals(endorser.references.hash, announced.hash)
          assertEquals(endorser.transactions.size, 1)
        case other => fail(s"not read: $other")
    }
  }

  test(
    "through the block rules, a certifying block reads the endorser block its parent announced"
  ) {
    devnetStates.flatMap { states =>
      val parent = announcing(states.last, devnetChain.last._1, Some(EbAnnouncement(eb, 100L)))
      // whatever its certificate: the endorser block is read before BBODY judges it
      val block = certifying(BigInt(272), signedOver(Bytes.fromArray(Array.fill(32)(9.toByte))))
      val announcer =
        RbHash.fromBytes(devnetChain.last._1.hash).getOrElse(fail("not 32 bytes"))
      // the store is asked at the announcing parent's slot, not the certifying block's
      val announcedAt = EbPoint(
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(devnetChain.last._1.slot),
        eb
      )
      // chain selection's claim for the announcing block, as its check of the block records one
      val held = LeiosValidClaims.empty
        .inserted(
          xyz.kd5ujc.scarab.consensus.leios.LeiosClaim(
            xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(devnetChain.last._1.slot),
            announcer
          )
        )
        .getOrElse(fail("the claim is not inserted"))
      def applied(state: MirrorState, claims: LeiosValidClaims = LeiosValidClaims.empty) =
        for
          asked <- cats.effect.Ref.of[IO, Vector[EbPoint]](Vector.empty)
          marks <- cats.effect.Ref
            .of[IO, Vector[xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark]](Vector.empty)
          committees <- cats.effect.Ref
            .of[IO, MirrorRules.SeatedCommittees](MirrorRules.SeatedCommittees.empty)
          utxo <- MemoryUtxoStore[IO]
          rules = new MirrorRules[IO](
            leiosSetup.praos,
            leiosSetup.globals,
            leiosSetup.byronRules,
            leiosSetup.handOver,
            leiosSetup.byronHistory,
            xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
            utxoStore = Some(utxo),
            leios = Some(
              MirrorRules.Leios(
                new MirrorDijkstraSuite.Recording(asked, marks),
                committees,
                IO.pure(claims)
              )
            )
          )
          result <- Handle
            .allow[NodeError](rules(state, block._1, block._2).map(_ => None))
            .rescue(e => IO.pure(Some(e)))
          read <- asked.get
          marked <- marks.get
        yield (read, result, marked)
      for
        announcedRun <- applied(parent, held)
        judgedRun <- applied(parent)
        unannouncedRun <- applied(announcing(states.last, devnetChain.last._1, None), held)
      yield
        // the claim held established: the certificate is not judged again; the store holds none
        // of the endorser block, and the node stops, as `ResolveEndorserBlock` says it must exist,
        // once the mark that the chain was checked is removed, so that the next open checks it all
        assertEquals(announcedRun._1, Vector(announcedAt))
        assertEquals(
          announcedRun._3,
          Vector(xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark.Unchecked)
        )
        announcedRun._2 match
          case Some(
                ChainError.DijkstraBlock(
                  _,
                  DijkstraBlockDefect.Closure(LeiosClosureDefect.ReferencesMissing(`eb`))
                )
              ) =>
            ()
          case other => fail(s"not the missing endorser block's stop: $other")
        // no claim held: the certificate, over another block's hash, is judged on the
        // predecessor's committee before the endorser block is applied, and refuses the block as
        // chain selection's check refuses it
        assertEquals(judgedRun._1, Vector(announcedAt))
        assertEquals(judgedRun._3, Vector.empty, "a refused block leaves the mark")
        judgedRun._2 match
          case Some(
                xyz.kd5ujc.scarab.ledger.ValidationError(
                  point,
                  BlockFailure.LeiosCert(LeiosCertRejection.Invalid(_))
                )
              ) =>
            assertEquals(point, block._1.point)
          case other => fail(s"not the certificate's refusal: $other")
        // nothing announced: nothing read, and BBODY refuses the certificate
        assertEquals(unannouncedRun._1, Vector.empty)
        unannouncedRun._2 match
          case Some(
                xyz.kd5ujc.scarab.ledger.ValidationError(_, BlockFailure.DijkstraBbody(failures))
              ) =>
            assert(
              failures.toChain.toVector.contains(
                xyz.kd5ujc.scarab.ledger.era.rules.DijkstraBbodyPredFailure
                  .LeiosCertWithoutEbAnnouncement[xyz.kd5ujc.scarab.ledger.state.Dijkstra]()
              ),
              failures.toString
            )
          case other => fail(s"not BBODY's refusal: $other")
    }
  }

  // `neededTxInsForBlock` (cardano-ledger 9df9f98c `Cardano/Ledger/Block.hs:104-110`): a ranking
  // block's keys leave out what its own transactions create; a closure's keys keep them
  // (`leiosClosureTxKeySets`, ouroboros-consensus 2416493b `Shelley/Ledger/Leios.hs:198`)
  test(
    "a block's read set leaves out the outputs its own transactions create; a closure's does not"
  ) {
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
    val txs = DijkstraCorpus.chainContextCases
      .filter(j => j.hcursor.get[Long]("block").contains(59559L))
      .map(j =>
        DijkstraClosure
          .deserializeTxForLeios(DijkstraCorpus.hex(DijkstraCorpus.str(j, "bytes")))
          .fold(e => fail(e.toString), identity)
      )
    val inner = hex("5417b77a68d658dd2e740a962fe5439606f883e9506ca309ac542491c4bd9b8a")
    val all = MirrorDijkstra.inputs(txs)
    assert(all.exists(_.id == inner), "no input of the block's own transaction")
    assertEquals(MirrorDijkstra.blockInputs(txs), all.filterNot(_.id == inner))
  }

  test(
    "the closure is applied to the parent unticked: a block of the next epoch ticks after it"
  ) {
    devnetStates.map { states =>
      // block 39's state; the closure is block 40's transaction; the certifying block is at slot
      // 400, the first of epoch 2, while the parent is in epoch 1
      val parent = states(40)
      val (_, raw40) = devnetChain(40)
      // the transaction's item, as the block holds it
      val tx = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.blockItems(raw40) match
        case Vector(t) => t
        case other     => fail(s"not one transaction: ${other.size}")
      val txHash = LeiosTxHash.fromBytes(Blake2b.hash256.hash(tx))
      val block = certifying(BigInt(400), signedOver(devnetChain(39)._1.hash), parent = 39)
      val closure = Vector(txHash -> tx)
      val announced = announcementOf(referencesOf(closure))
      val announcedParent = announcing(parent, devnetChain(39)._1, Some(announced))
      val pre = preOf(announcedParent)
      val stamped = EraNes.mapUtxo(pre.nes)(_.at(41L))
      val eraTx = DijkstraClosure.deserializeTxForLeios(tx).fold(e => fail(e.toString), identity)
      val spent = MirrorDijkstra.inputs(Vector(eraTx))
      def utxo(nes: EraNes) = nes match
        case i: EraNes.InEra[e] => i.nes.es.ls.utxo.utxo.utxo
      val created = TxIn(eraTx.id, 0)
      val applied = MirrorDijkstra.applyEndorserBlockIfCertified(
        MirrorDijkstra.envOf(
          announcedParent,
          block._1,
          leiosSetup.praos,
          leiosSetup.globals,
          leiosSetup.byronHistory,
          xyz.kd5ujc.scarab.plutus.PlutusBackend.default
        ),
        announcedParent,
        stamped,
        certifies = true,
        readOf(announcedParent, block, h => Option.when(h == announced.hash)(closure)).certified
      )
      assert(spent.nonEmpty && spent.forall(utxo(stamped).contains))
      applied.value match
        case Right(Right(closed)) =>
          // unticked: the parent's epoch, not the block's
          assertEquals(closed.epoch, pre.nes.epoch)
          assertEquals(closed.epoch.toBigInt, BigInt(1))
          // the transaction's inputs spent and its first output created, as block 40 left them
          assert(spent.forall(i => !utxo(closed).contains(i)))
          assert(utxo(closed).contains(created))
          val after40 = MirrorStep.utxoOf(states(41)).getOrElse(fail("no UTxO"))
          assertEquals(utxo(closed).get(created), after40.get(created))
        case other => fail(s"the closure not applied: $other")
    }
  }
  test(
    "the closure before the tick, not after: a ticked-parent mutant leaves another state"
  ) {
    devnetStates.map { states =>
      // the parent is block 39's state, in epoch 1; the certifying block is at slot 400, the first of
      // epoch 2, so its tick crosses Dijkstra's epoch boundary
      val parent = states(40)
      val item =
        xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.blockItems(devnetChain(40)._2) match
          case Vector(t) => t
          case other     => fail(s"not one transaction: ${other.size}")
      val eraTx = DijkstraClosure.deserializeTxForLeios(item).fold(e => fail(e.toString), identity)
      val cert = signedOver(devnetChain(39)._1.hash)
      val block = certifying(BigInt(400), cert, parent = 39)
      val closure = Vector(LeiosTxHash.fromBytes(Blake2b.hash256.hash(item)) -> item)
      val announced = announcementOf(referencesOf(closure))
      val announcedParent = announcing(parent, devnetChain(39)._1, Some(announced))
      val pre = preOf(announcedParent)
      val stamped = EraNes.mapUtxo(pre.nes)(_.at(37L))
      val checked =
        readOf(announcedParent, block, h => Option.when(h == announced.hash)(closure)).certified
      val env = MirrorDijkstra.envOf(
        announcedParent,
        block._1,
        leiosSetup.praos,
        leiosSetup.globals,
        leiosSetup.byronHistory,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default
      )
      val tick = MirrorDijkstra.tickContextOf(env, announcedParent)
      val mirrored = MirrorDijkstra
        .closedThenTicked(env, tick, announcedParent, block._1, stamped, true, checked)
        .value match
        case Right(Right(nes)) => nes
        case other             => fail(s"not applied: $other")
      // the mutant: the parent ticked first, then the closure on the ticked state
      val tickedFirst = xyz.kd5ujc.scarab.ledger.rules.EraBlock
        .tickedTo(tick)(stamped, block._1, Era.Dijkstra, block._1.hash)
        .fold(f => fail(s"the tick refused: $f"), identity)
      val mutant = MirrorDijkstra
        .applyEndorserBlockIfCertified(env, announcedParent, tickedFirst, true, checked)
        .value match
        case Right(Right(i: EraNes.InEra[e])) => i
        case other                            => fail(s"not applied: $other")
      assertEquals(mirrored.epoch.toBigInt, BigInt(2))
      assertEquals(mutant.nes.epoch.toBigInt, BigInt(2))
      // the closure's fee is in the fees the boundary's SNAP took when the closure came first, and
      // not when it came after the tick; the UTxO state's fees hold it either way, as the boundary
      // leaves them to the reward update
      val fee = xyz.kd5ujc.scarab.ledger.era.EraTxBody.dijkstra.fee(eraTx.body).value
      assert(fee > 0, "a fee")
      assertEquals(mirrored.es.snapshots.fee.value - mutant.nes.es.snapshots.fee.value, fee)
      assertEquals(mutant.nes.es.ls.utxo.fees, mirrored.es.ls.utxo.fees)
    }
  }

end MirrorDijkstraSuite

object MirrorDijkstraSuite:
  import cats.mtl.Raise
  import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32
  import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreError, UnexpectedLeiosStore}

  /** An endorser-block store that records each closure asked for, and each mark of its chain
    * written, and holds none; nothing else of it is read.
    */
  final class Recording(
      asked: cats.effect.Ref[IO, Vector[EbPoint]],
      marks: cats.effect.Ref[IO, Vector[xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark]]
  ) extends UnexpectedLeiosStore("not read by the block rules"):
    override def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]) = IO.pure(None)
    override def lookupEbClosure(point: EbPoint)(using Raise[IO, LeiosStoreError]) =
      asked.update(_ :+ point).as(None)
    override def markChain(mark: xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark)(using
        Raise[IO, LeiosStoreError]
    ) = marks.update(_ :+ mark)

  /** An endorser-block store whose closures are `closures`; nothing else of it is read, and the
    * mark the block rules remove before they stop for a closure it lacks is not kept.
    */
  final class Holding(closures: Map[EbPoint, Vector[(LeiosTxHash, Bytes)]])
      extends UnexpectedLeiosStore("not read by the certifier"):
    override def markChain(mark: xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark)(using
        Raise[IO, LeiosStoreError]
    ) = IO.unit
    // the body as the store writes one of the closure's transactions (`LeiosEb.encode`)
    override def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]) =
      IO.pure(
        closures.get(point).map(c => LeiosEb.encode(c.map((t, b) => t -> Word32.wrap(b.size))))
      )
    override def lookupEbClosure(point: EbPoint)(using Raise[IO, LeiosStoreError]) =
      IO.pure(closures.get(point))
