// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.consensus.leios.VersionWord16
import xyz.kd5ujc.scarab.ledger.era.Version
import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Ref}
import cats.mtl.{Handle, Raise, Stateful}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import io.circe.parser
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, VolatileChain}
import xyz.kd5ujc.scarab.consensus.HeaderRules.Outcome
import xyz.kd5ujc.scarab.consensus.leios.{CertifyDecision, LeiosCertification, TipCommittee}
import xyz.kd5ujc.scarab.consensus.state.{EraLedgerState, MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockTransport,
  ForgeError,
  ForgeProtocolProblem,
  Header,
  HeaderError,
  LeiosBlock,
  LeiosHeader,
  NodeError,
  PosixClock,
  Praos2Error,
  StorageError,
  TestLedger,
  VrfCert
}
import xyz.kd5ujc.scarab.ledger.era.{Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, EraNes, Globals}
import xyz.kd5ujc.scarab.ledger.state.{
  CompactCoin,
  Dijkstra,
  KeyHash,
  LeiosCommittee,
  LeiosSeat,
  NewEpochState,
  ShelleyBasedEra,
  SnapShots,
  StakePool,
  VRFVerKeyHash,
  Word64
}
import xyz.kd5ujc.scarab.node.{
  BlockPool,
  BlockSelection,
  Fatal,
  Follower,
  LeiosCertifier,
  LeiosFetchRig,
  LeiosVotes,
  LeiosVotesSuite,
  LeiosVotesDefect,
  MirrorDijkstra,
  MirrorDijkstraSuite,
  MirrorRules,
  NodeHeaderRules,
  NodeHeaderState,
  NodeSetup,
  RefStateful,
  StartFloor,
  WorkerTesting
}
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{
  EbMeasure,
  Capacity,
  CertifyingView,
  DijkstraLedger,
  DijkstraState,
  Mempool,
  MempoolEnv,
  MempoolState,
  MempoolEvents,
  PoolLedger,
  Rejection,
  Source
}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{
  EbHash,
  EbPoint,
  Era,
  HfcHeader,
  LeiosTxHash,
  NtNHeader,
  ReferenceBuild
}
import xyz.kd5ujc.scarab.storage.{
  LeiosStore,
  LeiosStoreLocks,
  LeiosStoreSuite,
  RocksLeiosStore,
  StorageTestKit
}

/** A Dijkstra ranking block that certifies, forged as the forger forges it (`decideLeiosCertify`
  * and `partitionMempool`, ouroboros-consensus 2416493b `NodeKernel/Forge.hs:324-396, 760-869`;
  * [[DijkstraForge]]), on the devnet's chain (`fixtures/dijkstra-devnet-w49`) after its block 39,
  * and checked as a peer's block is checked.
  *
  * The state is changed for the test in three places, each a throwaway value: the set snapshot's
  * stake is all a test pool's, whose keys are made here, so that it leads; the set snapshot's
  * committee is four seats of throwaway BLS keys; and the Leios periods are 100 ms each, so the
  * certification gap is 5 slots of the devnet's 0.1 s, inside the forecast range of its 75. The
  * test pool forges a block that announces an endorser block of the devnet's one Dijkstra
  * transaction (that of its block 40), the block is applied by the node's rules, the committee's
  * four votes for it are added to a vote state, and the block after it, `gap` slots later,
  * certifies. The pool holds the same transaction, so the certified closure spends its inputs.
  */
class DijkstraCertifySuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] = IO(fail(error.message))
  private given Raise[IO, Fatal] with
    def functor = cats.Functor[IO]
    def raise[E <: Fatal, A](error: E): IO[A] = IO(fail(error.message))
  private given Raise[IO, LeiosVotesDefect] with
    def functor = cats.Functor[IO]
    def raise[E <: LeiosVotesDefect, A](error: E): IO[A] = IO(fail(error.toString))

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")
  private val build = ReferenceBuild.Leios

  private lazy val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Leios)(devnet.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private def geometry = setup.praos.geometry
  private def transition = setup.praos.forks.transition(geometry.k)
  private def globals = Globals(setup.globals, geometry)

  /** The devnet chain up to its block 39, and its block 40, which holds the Dijkstra transaction.
    */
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

  private def refOf(h: Header): BlockRef = BlockRef(h.slot, h.hash, h.blockNo)

  private lazy val tip39: BlockRef = refOf(chain(39)._1)

  /** The state after block 39. */
  private lazy val state39: IO[MirrorState] =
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

  /** Block 40's transaction, as a block holds it (read by the era's block decoder), and as the
    * wallet submitted it.
    */
  private lazy val tx: Tx[TxLevel.Top, Dijkstra] =
    DijkstraEraTxs.ofBlock(chain(40)._2) match
      case Vector(t) => t
      case other     => fail(s"not one transaction: ${other.size}")
  private lazy val submitted: Bytes =
    val json = parser.parse(Files.readString(devnet.resolve("transaction.json")))
    hex(json.flatMap(_.hcursor.get[String]("cborHex")).fold(e => fail(e.getMessage), identity))

  // --- the test pool and the committee: throwaway keys, never a real pool's -------------------

  private val cold = TestLedger.key()
  private val kes =
    Sum6KesSigning.generate(Bytes.fromArray(Array.fill(32)(54.toByte))).toOption.get
  private val vrf =
    Draft03Prover.SigningKey.fromSeed(Bytes.fromArray(Array.fill(32)(85.toByte))).toOption.get
  private val poolId = Blake2b.hash224.hash(cold.vkey)

  private def opCert: Header.OpCert =
    val signable = Bytes.fromArray(kes.verificationKey.toArray ++ Array.fill[Byte](16)(0))
    Header.OpCert(kes.verificationKey, 0, 0, cold.sign(signable))

  private val voters = Vector(1, 2, 3, 4).map(key)

  private val periodMillis = BigInt(100)

  private def nesOf(state: MirrorState): NewEpochState[Dijkstra] =
    MirrorStep.nesOf(state).flatMap(MirrorDijkstra.inDijkstra).getOrElse(fail("not in Dijkstra"))

  private def withNes(state: MirrorState)(
      f: NewEpochState[Dijkstra] => NewEpochState[Dijkstra]
  ): MirrorState =
    val ledger = state.ext.ledgerState
    val replaced = ledger.state match
      case EraLedgerState.InShelleyEra(ShelleyBasedEra.SDijkstra, s) =>
        EraLedgerState.InShelleyEra(ShelleyBasedEra.SDijkstra, s.copy(nes = f(s.nes)))
      case other => fail(s"not in Dijkstra: $other")
    state.copy(ext = state.ext.copy(ledgerState = ledger.withState(replaced)))

  /** The state after block 39 with the test pool, the committee and the short Leios periods. */
  private lazy val injected: IO[MirrorState] = state39.map(withNes(_) { nes =>
    val snapshots = nes.es.snapshots
    val set = snapshots.set
    val all = set.pools.toVector
    val (_, first) = all.head
    val merged = first.copy(
      stake = CompactCoin.fromUnsigned(all.map(_._2.stake.toBigInt).sum.toLong),
      stakeRatio = all.map(_._2.stakeRatio).reduce(_ + _),
      numDelegators = Word64.fromUnsigned(all.map(_._2.numDelegators.toBigInt).sum.toLong),
      vrf = VRFVerKeyHash.fromBytes(Blake2b.hash256.hash(vrf.publicKey)).toOption.get
    )
    val id = KeyHash.fromBytes[StakePool](poolId).toOption.get
    val committee =
      LeiosCommittee(voters.map((_, vk) => LeiosSeat(Rational(1, 4), Some(vk.bytes))))
    val layout = snapshots.layout match
      case SnapShots.Layout.Leios(epoch, size, age, _) =>
        SnapShots.Layout.Leios(epoch, size, age, committee)
      case SnapShots.Layout.Node11_1 | SnapShots.Layout.Node11_2(_) |
          SnapShots.Layout.Node12(_, _, _, _) =>
        fail("not the Leios layout")
    withPeriods(
      nes.copy(es =
        nes.es.copy(snapshots =
          snapshots
            .copy(set = set.copy(pools = set.pools.empty.updated(id, merged)), layout = layout)
        )
      ),
      periodMillis
    )
  })

  /** `nes` with each of the three Leios periods of its parameters at `millis`. */
  private def withPeriods(nes: NewEpochState[Dijkstra], millis: BigInt): NewEpochState[Dijkstra] =
    val ls = nes.es.ls
    val g = ls.utxo.gov
    val changed = xyz.kd5ujc.scarab.ledger.era.GovStateRecord
      .view(g.cgsCurPParams)
      .copy(
        leiosAnnouncementPeriodLength = millis,
        leiosVotePeriodLength = millis,
        leiosDiffusionPeriodLength = millis
      )
    val gov = g.copy(cgsCurPParams =
      xyz.kd5ujc.scarab.ledger.era.GovStateRecord.dijkstra
        .pparams(changed)
        .fold(e => fail(e.toString), identity)
    )
    nes.copy(es = nes.es.copy(ls = ls.copy(utxo = ls.utxo.copy(gov = gov))))

  /** `3 * 100 + 100 + 100` ms over the devnet's 100 ms slots. */
  private val gap = BigInt(5)

  // --- the forger's steps ---------------------------------------------------------------------

  private val protocolVersion = (BigInt(12), BigInt(0))

  private def epoch = geometry.epochOf(tip39.slot + 1)

  private def ledgerAt(state: MirrorState, tip: BlockRef, slot: BigInt): Forger.TipLedger =
    Forger.ledgerAt(state, Some(tip), epoch, slot, build).fold(e => fail(e.message), identity)

  private def leaderView(
      ledger: Forger.TipLedger,
      state: MirrorState,
      targetEpoch: BigInt
  ): Forger.LeaderView =
    Forger.leaderView(
      ledger,
      state.protocol,
      geometry.firstSlot(targetEpoch),
      Globals(setup.globals, geometry),
      setup.praos.forks,
      Era.Dijkstra
    )

  private def inputsOf(state: MirrorState, tip: BlockRef): EpochInputs =
    val view = leaderView(ledgerAt(state, tip, tip.slot + 1), state, epoch)
    Forger.inputsOf(geometry, epoch, view, poolId, setup.praos.activeSlotsCoeff, vrf.publicKey)

  private def led(inputs: EpochInputs, slot: BigInt): Option[VrfCert] =
    LentKeys.check(slot, inputs, vrf).toOption

  /** The announcing slot `a`: the first after block 39 the test pool leads whose slot `a + gap` it
    * leads too, in the same epoch.
    */
  private lazy val slots: IO[(BigInt, VrfCert, VrfCert)] = injected.map { s =>
    val inputs = inputsOf(s, tip39)
    val last = geometry.firstSlot(epoch + 1) - 1
    ((tip39.slot + 1) to (last - gap))
      .collectFirst(Function.unlift(a => (led(inputs, a), led(inputs, a + gap)).tupled.map((a, _))))
      .map { case (a, (ca, cb)) => (a, ca, cb) }
      .getOrElse(fail("the test pool leads no pair of slots a gap apart"))
  }

  final case class Forged(slot: BigInt, raw: Bytes, header: Header, leios: LeiosHeader)

  private def forge(
      tip: BlockRef,
      slot: BigInt,
      cert: VrfCert,
      body: BlockBuilder.Assembly
  ): Forged =
    val headerBody = body.headerBody(
      tip.blockNo + 1,
      slot,
      Some(tip.hash),
      cold.vkey,
      vrf.publicKey,
      cert,
      opCert,
      protocolVersion
    )
    val raw = body.block(headerBody, kes.sign(headerBody).toOption.get)
    val header = Block.decode(raw, geometry.byron.epochSlots).fold(e => fail(e.message), _.header)
    Forged(slot, raw, header, LeiosBlock.decode(raw).fold(e => fail(e.message), _.header))

  /** The block announcing the endorser block of the transaction, and the state after it. */
  private lazy val announcing: IO[(Forged, BlockBuilder.Endorsing, MirrorState)] =
    (injected, slots).tupled.map { (s, picked) =>
      val (a, cert, _) = picked
      val endorsing = BlockBuilder.Endorsing(
        a,
        VersionWord16.toVersionWord16(Version.lit(12)),
        NonEmptyVector.one(tx)
      )
      val forged =
        forge(tip39, a, cert, BlockBuilder.Assembly.dijkstra(Vector.empty, None, Some(endorsing)))
      MirrorRules.applyBlock(
        s,
        forged.header,
        forged.raw,
        setup.praos,
        setup.globals,
        setup.byronRules,
        setup.handOver,
        setup.byronHistory,
        PlutusBackend.default
      ) match
        case Right(Right(after)) => (forged, endorsing, after)
        case other               => fail(s"the announcing block was not applied: $other")
    }

  private def committeeOf(state: MirrorState): TipCommittee =
    LeiosCertification
      .leiosCommitteeOfTip(nesOf(state))(using ShelleyBasedEra.SDijkstra)
      .fold(e => fail(e.toString), _.getOrElse(fail("no committee")))

  /** The vote state of the announcing state's committee, with the votes of `seats` added. */
  private def votes(state: MirrorState, rb: Bytes, seats: Vector[Int]): IO[LeiosVotes[IO]] =
    val rbHash = RbHash.fromBytes(rb).getOrElse(fail("not a ranking block hash"))
    LeiosVotesSuite.over(IO.pure(Right(Some(committeeOf(state)))), IO.pure(_ => true)).flatTap {
      vs =>
        seats.traverse_ { i =>
          val vote = right(Vote.sign(voters(i)._1, right(SeatId.fromInt(i)), rbHash))
          vs.add(vote)
        }
    }

  private def envOf(state: MirrorState, slot: BigInt): MempoolEnv =
    MempoolEnv(
      setup.globals,
      geometry,
      PlutusBackend.default.evaluator,
      PlutusBackend.default.decoder,
      clock = Some(era => setup.txClock.at(state, era, slot))
    )

  /** The pool of the chain whose tip is `tip`, holding the devnet's transaction. */
  private def pool(state: MirrorState, tip: BlockRef): IO[Mempool[IO]] =
    val env = envOf(state, tip.slot + 1)
    val ledger = PoolLedger.at(state, Some(tip), env, transition) match
      case Right(Right(d: DijkstraLedger)) => d
      case other                           => fail(s"not a Dijkstra ledger: $other")
    Mempool
      .create[IO](Right(ledger), tip.slot, env, None, MempoolEvents.none[IO])
      .flatTap(_.add(submitted, Source.Local).map(added => assert(added.isRight, added)))

  private def ticked(nes: NewEpochState[Dijkstra], slot: BigInt): NewEpochState[Dijkstra] =
    Forger.tickedTo(globals, transition, Forger.TipLedger.InDijkstra(nes), slot) match
      case Right(Forger.TipLedger.InDijkstra(next)) => next
      case other                                    => fail(s"not ticked in Dijkstra: $other")

  /** The parent the block of `slot` is forged on, the state `state` at `tip`, as the forger reads
    * it: what the tip announced from its chain-dependent state ticked to the slot's epoch.
    */
  private def parentOf(
      state: MirrorState,
      tip: BlockRef,
      slot: BigInt
  ): DijkstraParent[MirrorState] =
    val ledger = ledgerAt(state, tip, slot)
    DijkstraParent(
      state,
      Some(tip),
      nesOf(state),
      ticked(nesOf(state), slot),
      LeiosCertification.announcement(
        Forger
          .leaderView(
            ledger,
            state.protocol,
            geometry.firstSlot(epoch),
            Globals(setup.globals, geometry),
            setup.praos.forks,
            Era.Dijkstra
          )
          .protocol
          .dep
      )
    )

  private def certifier(
      closures: Map[EbPoint, Vector[(LeiosTxHash, Bytes)]],
      vs: LeiosVotes[IO]
  ): LeiosCertifying[IO, MirrorState] =
    LeiosCertifier[IO](
      MirrorDijkstraSuite.Holding(closures),
      vs.certificate,
      None,
      (state, slot) =>
        MirrorDijkstra.envAt(
          state,
          slot,
          Era.Dijkstra,
          setup.praos,
          setup.globals,
          setup.byronHistory,
          PlutusBackend.default
        )
    )

  /** The certifier the node makes of its endorser-block store, as `Main` makes it. */
  private def storeCertifier(
      store: LeiosStore[IO],
      vs: LeiosVotes[IO]
  ): LeiosCertifying[IO, MirrorState] =
    LeiosCertifier[IO](
      store,
      vs.certificate,
      None,
      (state, slot) =>
        MirrorDijkstra.envAt(
          state,
          slot,
          Era.Dijkstra,
          setup.praos,
          setup.globals,
          setup.byronHistory,
          PlutusBackend.default
        )
    )

  /** The endorser block at `point`, which `certifying` holds, applied as the forger applies it. */
  private def closedAt(
      certifying: LeiosCertifying[IO, MirrorState],
      parent: DijkstraParent[MirrorState],
      point: EbPoint,
      slot: BigInt
  ): IO[Either[NodeError, NewEpochState[Dijkstra]]] =
    certifying
      .closure(point)
      .flatMap(
        _.fold(IO(fail(s"$point is not held")))(
          certifying.closed(parent.chain, parent.tip, parent.unticked, _, slot)
        )
      )

  private def closureOf(e: BlockBuilder.Endorsing) = Map(
    e.forged.point -> e.forged.closure.toVector
  )

  private def decide(
      parent: DijkstraParent[MirrorState],
      slot: BigInt,
      certifying: LeiosCertifying[IO, MirrorState]
  ): IO[CertifyDecision] =
    DijkstraForge.decide[IO, MirrorState](
      slot,
      BigInt(geometry.slotLengthMillis),
      parent,
      certifying
    )

  private def partitioned(
      state: MirrorState,
      parent: DijkstraParent[MirrorState],
      slot: BigInt,
      decision: CertifyDecision,
      certifying: LeiosCertifying[IO, MirrorState],
      mempool: Mempool[IO]
  ): IO[DijkstraPartition] =
    val params = MirrorEra.params(parent.ticked)
    val ebLimit = Capacity.endorserBlockCapacity(params)
    DijkstraSnapshots.ofPool[IO](mempool, None, IO.pure(envOf(state, slot))).flatMap { snapshots =>
      DijkstraForge.partition[IO, MirrorState](
        slot,
        parent,
        decision,
        Capacity.dijkstraBlockUnit(params),
        ebLimit,
        snapshots,
        certifying,
        nes => Right(ticked(nes, slot)),
        setup.txClock.at(state, Era.Dijkstra, slot)
      )
    }

  private object MirrorEra:
    def params(nes: NewEpochState[Dijkstra]) = EraLedger.curPParams(nes.es.ls.utxo.gov)

  private lazy val rules =
    NodeHeaderRules[MirrorState](
      setup.praos,
      setup.globals.copy(referenceBuild = build),
      setup.byronRules,
      setup.handOver
    )

  /** A header as a peer's ChainSync sends it, `[7, tag24(header)]`, read as the peer path does. */
  private def received(raw: Bytes): Header =
    HfcHeader
      .encode(HfcHeader.Dijkstra(raw))
      .left
      .map(_.toString)
      .flatMap(NtNHeader.codec.decode(_).left.map(_.toString))
      .flatMap(Header.fromNtN(_, geometry.byron.epochSlots).left.map(_.message))
      .fold(e => fail(e), identity)

  // --- the tests ------------------------------------------------------------------------------

  test("the announcing block is applied, and the state after it announces its endorser block") {
    announcing.map { (forged, endorsing, after) =>
      assertEquals(
        LeiosCertification.announcement(after.protocol.dep),
        Some(endorsing.forged.point)
      )
      assertEquals(endorsing.forged.point.slot.toBigInt, forged.slot)
    }
  }

  test(
    "decideLeiosCertify in the forger: too early a slot short of the gap, at it and after it the block certifies"
  ) {
    for
      a <- announcing
      (forged, endorsing, after) = a
      vs <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      cert <- vs.certificate(RbHash.fromBytes(forged.header.hash).get)
      c = certifier(closureOf(endorsing), vs)
      tip = refOf(forged.header)
      point = endorsing.forged.point
      early <- decide(parentOf(after, tip, forged.slot + gap - 1), forged.slot + gap - 1, c)
      at <- decide(parentOf(after, tip, forged.slot + gap), forged.slot + gap, c)
      later <- decide(parentOf(after, tip, forged.slot + gap + 1), forged.slot + gap + 1, c)
    yield
      val certificate = cert.getOrElse(fail("no certificate of four votes"))
      assertEquals(
        early,
        CertifyDecision.TooEarly(
          point,
          xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned((forged.slot + gap).toLong)
        )
      )
      assertEquals(at, CertifyDecision.Certify(certificate, point))
      assertEquals(later, CertifyDecision.Certify(certificate, point))
      assertEquals(
        DijkstraForge.certified(
          forged.slot + gap,
          Certification.Certifying(certificate, point)
        ),
        Some(LeiosForgeTrace.BlockCertified(forged.slot + gap, point))
      )
  }

  test(
    "decideLeiosCertify in the forger: the gap is of the parameters of the state ticked to the slot"
  ) {
    // `certifiablePolyPraos` reads the periods of the view of the ticked ledger state
    // (`PolyPraos.hs:907-931`, `Ledger/Extended.hs:237`, ouroboros-consensus ee9649b0). Parameters
    // change only on entering an epoch, where the tick also clears the announcement (the next
    // test), so the announcement is kept here by hand
    for
      a <- announcing
      (forged, endorsing, after) = a
      vs <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      cert <- vs.certificate(RbHash.fromBytes(forged.header.hash).get)
      c = certifier(closureOf(endorsing), vs)
      slot = forged.slot + gap
      parent = parentOf(after, refOf(forged.header), slot)
      point = endorsing.forged.point
      longer <- decide(
        parent.copy(ticked = withPeriods(parent.ticked, 2 * periodMillis)),
        slot,
        c
      )
      shorter <- decide(
        parent.copy(unticked = withPeriods(parent.unticked, 2 * periodMillis)),
        slot,
        c
      )
    yield
      assertEquals(
        longer,
        CertifyDecision.TooEarly(
          point,
          xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned((forged.slot + 2 * gap).toLong)
        )
      )
      assertEquals(
        shorter,
        CertifyDecision.Certify(cert.getOrElse(fail("no certificate of four votes")), point)
      )
  }

  test(
    "decideLeiosCertify in the forger: from the next epoch, past the gap, nothing is announced (#1573)"
  ) {
    // LEIOSCERT refuses a certificate of an announcement of another epoch
    // (`LeiosCertAnnouncedInPreviousEpoch`, cardano-ledger 2db03976 `LeiosCert.hs:120-124`), and
    // header validation finds nothing to certify there (`AnnouncedInPreviousEpoch`): the forger's
    // chain-dependent state, ticked into the slot's epoch as the forge ticks it
    // ([[Forger.leaderView]]), holds no announcement
    for
      a <- announcing
      (forged, endorsing, after) = a
      vs <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      c = certifier(closureOf(endorsing), vs)
      tip = refOf(forged.header)
      next = geometry.epochOf(forged.slot) + 1
      slot = geometry.firstSlot(next).max(forged.slot + gap)
      ledger = Forger
        .ledgerAt(after, Some(tip), next, slot, build)
        .fold(e => fail(e.message), identity)
      crossed = leaderView(ledger, after, next).protocol.dep
      unticked = leaderView(ledger, after, geometry.epochOf(forged.slot))
      parent = DijkstraParent(
        after,
        Some(tip),
        nesOf(after),
        ticked(nesOf(after), slot),
        LeiosCertification.announcement(crossed)
      )
      decision <- decide(parent, slot, c)
    yield
      assertEquals(geometry.epochOf(slot), next)
      // the state before the tick still holds the announcement the tick clears
      assertEquals(
        LeiosCertification.announcement(unticked.protocol.dep),
        Some(endorsing.forged.point)
      )
      assertEquals(LeiosCertification.announcement(crossed), None)
      assertEquals(decision, CertifyDecision.NothingAnnounced)
  }

  test(
    "no certificate, or no announcement: the block certifies nothing and takes the pool's transaction"
  ) {
    for
      a <- announcing
      (forged, endorsing, after) = a
      s39 <- injected
      slot = forged.slot + gap
      tip = refOf(forged.header)
      point = endorsing.forged.point
      // three of the four seats: a quarter short of nothing, but under the quorum of 0.75
      fewer <- votes(after, forged.header.hash, Vector(0, 1))
      all <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      noCert <- decide(parentOf(after, tip, slot), slot, certifier(closureOf(endorsing), fewer))
      nothing <- decide(parentOf(s39, tip39, slot), slot, certifier(closureOf(endorsing), all))
      mempool <- pool(after, tip)
      split <- partitioned(
        after,
        parentOf(after, tip, slot),
        slot,
        noCert,
        certifier(closureOf(endorsing), fewer),
        mempool
      )
    yield
      assertEquals(
        noCert,
        CertifyDecision.NoCertificate(point, RbHash.fromBytes(forged.header.hash).get)
      )
      assertEquals(nothing, CertifyDecision.NothingAnnounced)
      assertEquals(
        DijkstraForge.decided(
          Certification.Declined(
            CertifyDecision.NoCertificate(point, RbHash.fromBytes(forged.header.hash).get)
          )
        ),
        Some(LeiosForgeTrace.NoLeiosCert(point.slot.toBigInt, forged.header.hash))
      )
      split.body match
        case BlockBuilder.Assembly.InDijkstra(body, endorsing) =>
          assertEquals(body.leiosCertificate, None)
          assertEquals(body.transactions.map(_.id), Vector(tx.id))
          assertEquals(endorsing, None)
        case other => fail(s"not a Dijkstra body: $other")
  }

  // the reference's forge takes the transactions of the endorser block it certifies on the closure
  // its store's reader gives (`lookupEbClosure`, ouroboros-consensus d6856cd1
  // `NodeKernel/Forge.hs:344-360`), which the store gives from the partition the point's slot
  // selects: here the immutable one, after a promotion and a collection
  test(
    "a closure the store holds only in its immutable partition: the block certifies with it, " +
      "and applies it as block application does"
  ) {
    StorageTestKit.tempDir.use { dir =>
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks =>
          LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
        )
        .use { store =>
          for
            a <- announcing
            (forged, endorsing, after) = a
            all <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
            cert <- all.certificate(RbHash.fromBytes(forged.header.hash).get)
            eb = endorsing.forged
            point = eb.point
            slot = forged.slot + gap
            parent = parentOf(after, refOf(forged.header), slot)
            certifying = storeCertifier(store, all)
            // downloaded whole, copied to the immutable partition, and swept from the volatile one
            _ <- LeiosStoreSuite.ok(
              LeiosFetchRig.write(
                store,
                point,
                eb.body,
                eb.closure.toVector.zipWithIndex.map((tx, o) => o -> tx._2)
              )
            ) *> LeiosStoreSuite.promotedAlone(store, point)
            evicted <- decide(parent, slot, certifying)
            applied <- closedAt(certifying, parent, point, slot)
            held <- closedAt(certifier(closureOf(endorsing), all), parent, point, slot)
          yield
            val certificate = cert.getOrElse(fail("no certificate of four votes"))
            assertEquals(
              evicted,
              CertifyDecision.Certify(certificate, point),
              "held only immutably"
            )
            assert(held.isRight, held.toString)
            assertEquals(applied, held)
        }
    }
  }

  // `tickedProtocolStateLeiosAnnouncement` is `Nothing` once the tick crosses an epoch boundary
  // (`Shelley/Ledger/Leios.hs:341-343`, ouroboros-consensus 2416493b): a block of the next epoch on
  // the announcing block certifies nothing, however long after the announcement
  test("in the next epoch the parent's announcement is cleared by the tick: nothing to certify") {
    for
      a <- announcing
      (forged, endorsing, after) = a
      vs <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      tip = refOf(forged.header)
      next = epoch + 1
      slot = geometry.firstSlot(next) + 1
      ledger = ledgerAt(after, tip, forged.slot + 1)
      announced = LeiosCertification.announcement(
        Forger
          .leaderView(
            ledger,
            after.protocol,
            geometry.firstSlot(next),
            Globals(setup.globals, geometry),
            setup.praos.forks,
            Era.Dijkstra
          )
          .protocol
          .dep
      )
      parent = parentOf(after, tip, forged.slot + gap).copy(announced = announced)
      decision <- decide(parent, slot, certifier(closureOf(endorsing), vs))
    yield
      assertEquals(
        LeiosCertification.announcement(after.protocol.dep),
        Some(endorsing.forged.point)
      )
      assertEquals(announced, None)
      assertEquals(decision, CertifyDecision.NothingAnnounced)
  }

  /** The certifying block forged at `a + gap` from the committee's four votes, its partition, and
    * the certificate.
    */
  private lazy val certifying
      : IO[(Forged, DijkstraPartition, Certificate, MirrorState, Forged, BlockBuilder.Endorsing)] =
    for
      a <- announcing
      picked <- slots
      (forged, endorsing, after) = a
      (_, _, certB) = picked
      vs <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      c = certifier(closureOf(endorsing), vs)
      slot = forged.slot + gap
      tip = refOf(forged.header)
      parent = parentOf(after, tip, slot)
      decision <- decide(parent, slot, c)
      mempool <- pool(after, tip)
      split <- partitioned(after, parent, slot, decision, c, mempool)
      cert = decision match
        case CertifyDecision.Certify(certificate, _) => certificate
        case other                                   => fail(s"does not certify: $other")
    yield (forge(tip, slot, certB, split.body), split, cert, after, forged, endorsing)

  // --- preparing a block (`prepareBlock`, ouroboros-consensus ee9649b0) ------------------------

  /** `certifying` with every certificate request recorded, oldest first. */
  private def recording(
      requests: Ref[IO, Vector[RbHash]],
      certifying: LeiosCertifying[IO, MirrorState]
  ): LeiosCertifying[IO, MirrorState] = new LeiosCertifying[IO, MirrorState]:
    def closure(point: EbPoint)(using Raise[IO, StorageError]) = certifying.closure(point)
    def certificate(rbHash: RbHash) =
      requests.update(_ :+ rbHash) *> certifying.certificate(rbHash)
    def closed(
        chain: MirrorState,
        t: Option[BlockRef],
        p: NewEpochState[Dijkstra],
        held: LeiosCertifying.HeldClosure,
        s: BigInt
    )(using Raise[IO, StorageError]) = certifying.closed(chain, t, p, held, s)

  /** `certifying` with the closure's application replaced by `application`. */
  private def applying(
      certifying: LeiosCertifying[IO, MirrorState],
      application: NewEpochState[Dijkstra] => Raise[IO, StorageError] ?=> IO[
        Either[NodeError, NewEpochState[Dijkstra]]
      ]
  ): LeiosCertifying[IO, MirrorState] = new LeiosCertifying[IO, MirrorState]:
    def closure(point: EbPoint)(using Raise[IO, StorageError]) = certifying.closure(point)
    def certificate(rbHash: RbHash) = certifying.certificate(rbHash)
    def closed(
        chain: MirrorState,
        t: Option[BlockRef],
        p: NewEpochState[Dijkstra],
        held: LeiosCertifying.HeldClosure,
        s: BigInt
    )(using Raise[IO, StorageError]) = application(p)

  /** Room and time for the whole pool. */
  private val unhurried: SnapshotFor.Limits =
    SnapshotFor.Limits(
      xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure(
        Long.MaxValue,
        0,
        0,
        Long.MaxValue
      ),
      xyz.kd5ujc.scarab.node.mempool.EbMeasure.zero,
      1.hour
    )

  /** The block of `slot` prepared on `tip`, whose state is `state`, with the pool holding the
    * devnet's transaction. The boundary is `reached` from the start, or `changed`; unless `changed`
    * says otherwise the slot begins once the pool is being read, so that the closure is applied in
    * time and the pool's transactions are taken.
    */
  private def prepared(
      state: MirrorState,
      tip: BlockRef,
      slot: BigInt,
      certifying: LeiosCertifying[IO, MirrorState],
      reached: Option[PreparedForging.Boundary] = None,
      changed: Option[IO[PreparedForging.Boundary]] = None,
      left: FiniteDuration = 1.hour,
      observed: DijkstraSnapshots[IO] => DijkstraSnapshots[IO] = identity
  )(using
      Raise[IO, StorageError]
  ): IO[Option[(PreparedForging.Selection, PreparedForging.Filled)]] =
    (pool(state, tip), Deferred[IO, Unit]).flatMapN { (mempool, reading) =>
      val parent = parentOf(state, tip, slot)
      val params = MirrorEra.params(parent.ticked)
      DijkstraSnapshots
        .ofPool[IO](mempool, None, reading.complete(()).as(envOf(state, slot)))
        .flatMap(snapshots =>
          new PreparedForging[IO](ConwaySnapshots.unadmitted[IO], observed(snapshots)).ahead(
            slot,
            BigInt(geometry.slotLengthMillis),
            parent,
            setup.txClock.at(state, Era.Dijkstra, slot),
            certifying,
            nes => Right(ticked(nes, slot)),
            Capacity.dijkstraBlockUnit(params),
            _ => IO.pure(Capacity.endorserBlockCapacity(params)),
            IO.pure(left),
            IO.pure(reached),
            changed.getOrElse(reading.get.as(PreparedForging.Boundary.Slot))
          )
        )
    }

  /** What a prepared block carries: its certificate, its transactions and those of the endorser
    * block it announces.
    */
  private def carried(
      selection: PreparedForging.Selection
  ): (Option[Certificate], Vector[Bytes], Vector[Bytes]) = selection.body match
    case BlockBuilder.Assembly.InDijkstra(body, endorsing) =>
      (
        body.leiosCertificate,
        body.transactions.map(_.id),
        endorsing.fold(Vector.empty)(_.transactions.toVector.map(_.id))
      )
    case other => fail(s"not a Dijkstra body: $other")

  private def linesOf(slot: BigInt, selection: PreparedForging.Selection): Vector[LeiosForgeTrace] =
    selection.certification.toVector.flatMap(c =>
      DijkstraForge.decided(c).toVector ++ DijkstraForge.certified(slot, c)
    )

  /** A scenario's chain after block 39: its last block and the state after it, with the endorser
    * block each block announces, newest first.
    */
  private final case class Extended(
      tip: BlockRef,
      state: MirrorState,
      announced: List[Option[BlockBuilder.Endorsing]]
  )

  /** `on` with one more block, in the next slot the test pool leads. */
  private def extended(on: Extended, announces: Boolean): Extended =
    val inputs = inputsOf(on.state, on.tip)
    val (slot, cert) = Iterator
      .iterate(on.tip.slot + 1)(_ + 1)
      .takeWhile(geometry.epochOf(_) == epoch)
      .collectFirst(Function.unlift(s => led(inputs, s).map(s -> _)))
      .getOrElse(fail("the test pool leads no further slot of the epoch"))
    val endorsing = Option.when(announces)(
      BlockBuilder.Endorsing(
        slot,
        VersionWord16.toVersionWord16(Version.lit(12)),
        NonEmptyVector.one(tx)
      )
    )
    val block =
      forge(on.tip, slot, cert, BlockBuilder.Assembly.dijkstra(Vector.empty, None, endorsing))
    MirrorRules.applyBlock(
      on.state,
      block.header,
      block.raw,
      setup.praos,
      setup.globals,
      setup.byronRules,
      setup.handOver,
      setup.byronHistory,
      PlutusBackend.default
    ) match
      case Right(Right(after)) => Extended(refOf(block.header), after, endorsing :: on.announced)
      case other               => fail(s"the block of slot $slot was not applied: $other")

  // `prop_certifiesExactlyWhenAllowed` (ouroboros-consensus ee9649b0
  // `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/Forge.hs:367-569`),
  // over every scenario its generator gives: chains of up to six blocks, each announcing an endorser
  // block or not, with a certificate or not and the closures or not. The chains extend the devnet's
  // block 39, which announces nothing, where the reference's extend genesis
  test(
    "the block contains a Leios certificate exactly when its predecessor announces and the node has " +
      "a certificate and the endorser block"
  ) {
    def check(chain: Extended, hasCert: Boolean, hasEb: Boolean): IO[Unit] =
      val predecessor = RbHash.fromBytes(chain.tip.hash).getOrElse(fail("not 32 bytes"))
      val announced = chain.announced.headOption.flatten.map(_.forged.point)
      val closures =
        if hasEb then chain.announced.flatten.map(closureOf).fold(Map.empty)(_ ++ _) else Map.empty
      val slot = chain.tip.slot + gap
      val clue = s"announces ${chain.announced.reverse.map(_.isDefined)}, $hasCert, $hasEb"
      for
        vs <- votes(
          chain.state,
          chain.tip.hash,
          if hasCert then Vector(0, 1, 2, 3) else Vector.empty
        )
        cert <- vs.certificate(predecessor)
        requests <- Ref.of[IO, Vector[RbHash]](Vector.empty)
        out <- prepared(
          chain.state,
          chain.tip,
          slot,
          recording(requests, certifier(closures, vs))
        )
        asked <- requests.get
      yield
        val (selection, _) = out.getOrElse(fail(s"nothing prepared: $clue"))
        val (inBlock, txs, ebTxs) = carried(selection)
        assertEquals(cert.isDefined, hasCert, clue)
        assertEquals(asked, announced.toVector.as(predecessor), clue)
        assertEquals(inBlock, announced.flatMap(_ => cert).filter(_ => hasEb), clue)
        // a block that certifies takes no transaction of its own; an ordinary one takes the pool's
        assertEquals(txs, Vector.empty ++ Option.when(inBlock.isEmpty)(tx.id), clue)
        assertEquals(ebTxs, Vector.empty, clue)
        assertEquals(
          linesOf(slot, selection),
          announced.toVector.map(point =>
            if !hasCert then LeiosForgeTrace.NoLeiosCert(point.slot.toBigInt, chain.tip.hash)
            else if !hasEb then LeiosForgeTrace.NoEndorserBlock(point)
            else LeiosForgeTrace.BlockCertified(slot, point)
          ),
          clue
        )
        assertEquals(
          selection.certification.contains(
            Certification.Declined(CertifyDecision.NothingAnnounced)
          ),
          announced.isEmpty,
          clue
        )
    def each(chain: Extended, more: Int): IO[Int] =
      (List(true, false), List(true, false)).tupled.traverse_(check(chain, _, _)) *>
        (if more == 0 then IO.pure(4)
         else
           List(true, false)
             .foldMapM(a => IO(extended(chain, a)).flatMap(each(_, more - 1)))
             .map(_ + 4))
    injected.flatMap(s => each(Extended(tip39, s, Nil), 6)).map(assertEquals(_, 4 * 127))
  }

  /** The announcing block's successor, `gap` slots later, whose certificate and closure the node
    * holds.
    */
  private lazy val certifiable: IO[
    (MirrorState, BlockRef, BigInt, EbPoint, Certificate, LeiosCertifying[IO, MirrorState])
  ] =
    for
      a <- announcing
      (forged, endorsing, after) = a
      vs <- votes(after, forged.header.hash, Vector(0, 1, 2, 3))
      cert <- vs.certificate(RbHash.fromBytes(forged.header.hash).get)
    yield (
      after,
      refOf(forged.header),
      forged.slot + gap,
      endorsing.forged.point,
      cert.getOrElse(fail("no certificate of four votes")),
      certifier(closureOf(endorsing), vs)
    )

  test(
    "a closure that applies in time: the endorser block takes the pool's transactions after it"
  ) {
    for
      c <- certifiable
      (after, tip, slot, point, cert, real) = c
      out <- prepared(after, tip, slot, applying(real, nes => IO.pure(Right(nes))))
    yield
      val (selection, _) = out.getOrElse(fail("nothing prepared"))
      assertEquals(carried(selection), (Some(cert), Vector.empty, Vector(tx.id)))
      assertEquals(linesOf(slot, selection), Vector(LeiosForgeTrace.BlockCertified(slot, point)))
  }

  // `prepareBlock` gives the snapshot the block's and the endorser block's capacities and the time
  // left to the slot (`NodeKernel/Forge.hs:598-674` at ee9649b0)
  test("a preparation's snapshot has the room of both blocks and the time left to the slot") {
    for
      c <- certifiable
      (after, tip, slot, _, _, real) = c
      limits <- Ref.of[IO, Vector[SnapshotFor.Limits]](Vector.empty)
      observed = (inner: DijkstraSnapshots[IO]) =>
        new DijkstraSnapshots[IO]:
          export inner.{certifying, certifyingFor}
          def forSlot(
              ticked: NewEpochState[Dijkstra],
              tip: Option[Bytes],
              slot: BigInt,
              clock: PosixClock,
              asked: SnapshotFor.Limits
          )(using Raise[IO, StorageError]) =
            limits.update(_ :+ asked) *> inner.forSlot(ticked, tip, slot, clock, asked)
      vs <- votes(after, tip.hash, Vector.empty)
      _ <- prepared(
        after,
        tip,
        slot,
        certifier(Map.empty, vs),
        left = 7.seconds,
        observed = observed
      )
      _ <- prepared(
        after,
        tip,
        slot,
        applying(real, nes => IO.pure(Right(nes))),
        left = 7.seconds,
        observed = observed
      )
      seen <- limits.get
    yield
      val params = MirrorEra.params(ticked(nesOf(after), slot))
      val eb = Capacity.endorserBlockCapacity(params)
      assert(EbMeasure.zero.within(eb) && !eb.within(EbMeasure.zero), eb)
      assertEquals(
        seen,
        Vector(Capacity.dijkstraBlockUnit(params), TxMeasure.zero)
          .map(SnapshotFor.Limits(_, eb, 7.seconds))
      )
  }

  test("a preparation without time for the pool's transactions is partial and takes none") {
    for
      c <- certifiable
      (after, tip, slot, _, _, _) = c
      vs <- votes(after, tip.hash, Vector.empty)
      out <- List(1.hour, Duration.Zero).traverse(left =>
        prepared(after, tip, slot, certifier(Map.empty, vs), left = left)
      )
    yield assertEquals(
      out.map(_.map(_._2)),
      List(false -> 1, true -> 0).map((partial, count) =>
        Some(PreparedForging.Filled.Ahead(partial, count, Map.empty))
      )
    )
  }

  test("a closure that is held and does not apply: an ordinary block, which certifies nothing") {
    val cause = ForgeError.UnsupportedProtocol(ForgeProtocolProblem.LeftConway)
    for
      c <- certifiable
      (after, tip, slot, point, _, real) = c
      out <- prepared(after, tip, slot, applying(real, _ => IO.pure(Left(cause))))
    yield
      val (selection, _) = out.getOrElse(fail("nothing prepared"))
      assertEquals(carried(selection), (None, Vector(tx.id), Vector.empty))
      assertEquals(
        linesOf(slot, selection),
        Vector(LeiosForgeTrace.EndorserBlockNotApplicable(point, cause))
      )
  }

  test(
    "the slot begins while the closure applies: the block certifies with no transactions, and does " +
      "not wait for the application"
  ) {
    for
      c <- certifiable
      (after, tip, slot, point, cert, real) = c
      begun <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      // as an application that runs in a blocking step, it ends only by itself
      stuck = applying(
        real,
        nes => IO.uncancelable(_ => begun.complete(()) *> release.get.as(Right(nes)))
      )
      out <- prepared(
        after,
        tip,
        slot,
        stuck,
        changed = Some(begun.get.as(PreparedForging.Boundary.Slot))
      )
      _ <- release.complete(())
    yield
      val (selection, filled) = out.getOrElse(fail("nothing prepared"))
      assertEquals(carried(selection), (Some(cert), Vector.empty, Vector.empty))
      assertEquals(filled, PreparedForging.Filled.Empty)
      assertEquals(
        linesOf(slot, selection),
        Vector(
          LeiosForgeTrace.EndorserBlockCutShort(point),
          LeiosForgeTrace.BlockCertified(slot, point)
        )
      )
  }

  test("the slot has begun already: a held closure is not applied, one not held is not certified") {
    for
      c <- certifiable
      (after, tip, slot, point, cert, real) = c
      begun = Some(PreparedForging.Boundary.Slot)
      held <- prepared(after, tip, slot, applying(real, _ => IO(fail("applied"))), reached = begun)
      vs <- votes(after, tip.hash, Vector(0, 1, 2, 3))
      lacking <- prepared(after, tip, slot, certifier(Map.empty, vs), reached = begun)
    yield
      assertEquals(
        held.flatMap(_._1.certification),
        Some(Certification.CutShort(cert, point))
      )
      assertEquals(lacking.flatMap(_._1.certification), Some(Certification.NotHeld(point)))
  }

  // one `lookupClosure`, whose closure is the one applied (`NodeKernel/Forge.hs:651-664` at ee9649b0)
  test("the closure is read once to prepare a block, applied before or not") {
    def counting(closures: Map[EbPoint, Vector[(LeiosTxHash, Bytes)]], reads: Ref[IO, Int]) =
      val held = MirrorDijkstraSuite.Holding(closures)
      new xyz.kd5ujc.scarab.storage.UnexpectedLeiosStore("not read by the certifier"):
        override def lookupEbBody(point: EbPoint)(using
            Raise[IO, xyz.kd5ujc.scarab.storage.LeiosStoreError]
        ) = held.lookupEbBody(point)
        override def lookupEbClosure(point: EbPoint)(using
            Raise[IO, xyz.kd5ujc.scarab.storage.LeiosStoreError]
        ) = reads.update(_ + 1) *> held.lookupEbClosure(point)
    for
      a <- announcing
      (forged, endorsing, after) = a
      tip = refOf(forged.header)
      slot = forged.slot + gap
      vs <- votes(after, tip.hash, Vector(0, 1, 2, 3))
      reads <- Ref.of[IO, Int](0)
      memo <- LeiosCertifying.memoized(storeCertifier(counting(closureOf(endorsing), reads), vs))
      cold <- prepared(after, tip, slot, memo)
      first <- reads.getAndSet(0)
      warm <- prepared(after, tip, slot, memo)
      second <- reads.get
    yield
      val point = endorsing.forged.point
      List(cold, warm).foreach(out =>
        assertEquals(
          linesOf(slot, out.getOrElse(fail("nothing prepared"))._1),
          Vector(LeiosForgeTrace.BlockCertified(slot, point))
        )
      )
      assertEquals((first, second), (1, 1))
  }

  test("the credentials are replaced while the closure applies: nothing is prepared") {
    for
      c <- certifiable
      (after, tip, slot, _, _, real) = c
      begun <- Deferred[IO, Unit]
      out <- prepared(
        after,
        tip,
        slot,
        applying(real, _ => begun.complete(()) *> IO.never),
        changed = Some(begun.get.as(PreparedForging.Boundary.Replaced))
      )
    yield assertEquals(out, None)
  }

  test("a storage failure of the closure's application is raised to the forger") {
    val failure = StorageError.Io("leios", new java.io.IOException("read"))
    for
      c <- certifiable
      (after, tip, slot, _, _, real) = c
      out <- Handle
        .allow[StorageError](
          prepared(after, tip, slot, applying(real, _ => failure.raise))
            .map(_.asRight[StorageError])
        )
        .rescue(e => IO.pure(Left(e)))
    yield assertEquals(out, Left(failure))
  }

  /** [[pool]] as the node keeps it: synchronised with the tip `tip`, which it names. */
  private def poolAt(state: MirrorState, tip: BlockRef): IO[Mempool[IO]] =
    val env = envOf(state, tip.slot + 1)
    val ledger = PoolLedger.at(state, Some(tip), env, transition) match
      case Right(Right(d: DijkstraLedger)) => d
      case other                           => fail(s"not a Dijkstra ledger: $other")
    Mempool
      .create[IO](
        Right(ledger),
        tip.slot,
        env,
        None,
        MempoolEvents.none[IO],
        tipHash = Some(tip.hash)
      )
      .flatTap(_.add(submitted, Source.Local).map(added => assert(added.isRight, added)))

  // --- the live forger (`runForge` and `forge`, ouroboros-consensus ee9649b0) -------------------

  /** What a live forger did: its events, the endorser blocks it handed on, the blocks written to
    * the received store, and the pool it left.
    */
  private final case class Ran(
      events: Vector[ForgeEvent],
      handedOn: Vector[AnnouncedEb],
      received: Vector[Bytes],
      pool: MempoolState
  ):
    def leios: Vector[LeiosForgeTrace] = events.collect { case ForgeEvent.Leios(t) => t }
    def loop: Vector[ForgeTrace] = events.collect { case ForgeEvent.Loop(t) => t }

  /** The forger as the node runs it, with the selection worker and its received store, on the chain
    * whose tip is `tip` with the state `after`, from the slot before `slot`, which the pool does
    * not lead, until `slot` is settled. The pool's operational certificate has the number
    * `counter`; `at` runs at each of the forger's points, with the chain.
    */
  private def live(
      after: MirrorState,
      tip: BlockRef,
      slot: BigInt,
      certifying: LeiosCertifying[IO, MirrorState],
      counter: Long = 0,
      at: (Forger.Point, SignallingRef[IO, VolatileChain[MirrorState]]) => IO[Unit] = (_, _) =>
        IO.unit,
      known: Option[BigInt => Boolean] = None,
      onEvent: ForgeEvent => IO[Unit] = _ => IO.unit
  ): IO[Ran] =
    given xyz.kd5ujc.scarab.node.read.TxClock[MirrorState] = setup.txClock
    val signable =
      Bytes.fromArray(
        kes.verificationKey.toArray ++ java.nio.ByteBuffer
          .allocate(16)
          .putLong(counter)
          .putLong(0)
          .array
      )
    val start = geometry.slotStart(slot - 1)
    assertEquals(led(inputsOf(after, tip), slot - 1), None)
    cats.effect.testkit.TestControl.executeEmbed(
      Handle
        .allow[NodeError] {
          for
            ref <- SignallingRef.of[IO, VolatileChain[MirrorState]](
              VolatileChain(geometry.k.toInt, Anchor(Some(tip), after), Vector.empty)
            )
            given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(ref)
            follower <- Follower.create[IO, MirrorState](
              new MirrorRules[IO](
                setup.praos,
                setup.globals,
                setup.byronRules,
                setup.handOver,
                setup.byronHistory,
                PlutusBackend.default
              ),
              _ => IO.unit,
              geometry
            )
            blocks <- WorkerTesting.pool(follower, build)
            mempool <- poolAt(after, tip)
            snapshots <- DijkstraSnapshots.ofPool[IO](mempool, None, IO.pure(envOf(after, slot)))
            events <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
            handedOn <- Ref.of[IO, Vector[AnnouncedEb]](Vector.empty)
            received <- Ref.of[IO, Vector[Bytes]](Vector.empty)
            // the forger owns and erases its keys
            credentials <- IO(
              PoolCredentials(
                Draft03Prover.SigningKey.fromBytes(vrf.toBytes).toOption.get,
                kes.copy,
                Header.OpCert(kes.verificationKey, counter, 0, cold.sign(signable)),
                cold.vkey
              )
            )
            // the node started as the forger is made, on the test's clock
            clock = IO.realTimeInstant.map(t => start.plusMillis(t.toEpochMilli))
            started <- StartFloor.read(clock)
            forger <- Forger.create[IO, MirrorState](
              setup.praos,
              setup.globals.copy(referenceBuild = build),
              PlutusBackend.default,
              protocolVersion,
              credentials,
              follower,
              mempool,
              rules,
              e => events.update(_ :+ e) *> onEvent(e),
              started,
              PreparationLeadSlots.OneSlotBefore,
              now = Some(clock),
              horizon = known.map(k => (_: VolatileChain[MirrorState], s: BigInt) => k(s)),
              chains = Some(ref),
              dijkstraSnapshots = Some(snapshots),
              onForgedEb = Some(new OnForgedLeiosEb[IO](eb => handedOn.update(_ :+ eb))),
              certifying = Some(certifying),
              poolEnvironment = Some(IO.pure(envOf(after, slot))),
              pause = Some(at(_, ref))
            )
            storing = new BlockSelection.Before[IO]:
              def prepare(header: Header, raw: Bytes, matched: BlockPool.Matched)(using
                  Raise[IO, NodeError]
              ) = IO.pure(None)
              def store(header: Header, raw: Bytes, matched: BlockPool.Matched)(using
                  Raise[IO, NodeError]
              ) = received.update(_ :+ raw)
              def ahead(header: Header, raw: Bytes) = IO.unit
              def passed(header: Header) = IO.unit
            _ <- WorkerTesting
              .selection(follower, blocks, before = storing)
              .surround(
                forger.run.start.flatMap(worker =>
                  forger.settledThrough.discrete
                    .find(_ >= slot)
                    .compile
                    .drain
                    .guarantee(worker.cancel)
                )
              )
            ran <- (events.get, handedOn.get, received.get, mempool.snapshot).mapN(Ran(_, _, _, _))
          yield ran
        }
        .rescue(e => IO(fail(e.message)))
    )

  private def leiosBlock(raw: Bytes): LeiosBlock =
    LeiosBlock.decode(raw).fold(e => fail(e.message), identity)

  test(
    "a live forger without the closure of the certified endorser block forges an ordinary block"
  ) {
    for
      c <- certifiable
      (after, tip, slot, point, _, _) = c
      vs <- votes(after, tip.hash, Vector(0, 1, 2, 3))
      ran <- live(after, tip, slot, certifier(Map.empty, vs))
    yield
      assertEquals(ran.leios, Vector(LeiosForgeTrace.NoEndorserBlock(point)))
      assertEquals(ran.received.size, 1, ran.events.toString)
      val block = leiosBlock(ran.received.head)
      assertEquals(block.header.slot, slot)
      assert(!block.header.leios.blockBodyContainsLeiosCert)
      assertEquals(block.leiosCertificate.isDefined, false)
      assertEquals(DijkstraEraTxs.ofBlock(ran.received.head).map(_.id), Vector(tx.id))
      assertEquals(ran.handedOn, Vector.empty)
  }

  // a block prepared on the tip it started on is used if that tip is the block's predecessor when
  // the block is forged, whatever was selected meanwhile (ouroboros-consensus ee9649b0
  // `NodeKernel/Forge.hs:281-289`)
  test("a live forger uses the certifying block it prepared if the tip has come back by its slot") {
    for
      c <- certifiable
      (after, tip, slot, point, _, real) = c
      other = VolatileChain(
        geometry.k.toInt,
        Anchor(Some(tip.copy(hash = Bytes.fromArray(Array.fill(32)(7.toByte)))), after),
        Vector.empty
      )
      seen <- Ref.of[IO, Vector[VolatileChain[MirrorState]]](Vector.empty)
      ran <- live(
        after,
        tip,
        slot,
        applying(real, nes => IO.pure(Right(nes))),
        at = {
          case (Forger.Point.Preparing(`slot`, _), ref) =>
            ref.getAndSet(other).flatMap(c => seen.update(_ :+ c))
          case (Forger.Point.Prepared(`slot`), ref) => seen.get.flatMap(_.traverse_(ref.set))
          case _                                    => IO.unit
        }
      )
      moved <- seen.get
    yield
      assertEquals(moved.size, 1)
      assertEquals(
        ran.leios.collect { case t: LeiosForgeTrace.BlockCertified => t },
        Vector(LeiosForgeTrace.BlockCertified(slot, point)),
        ran.events.toString
      )
      assertEquals(ran.handedOn.map(_.forged.point.slot.toBigInt), Vector(slot))
      assertEquals(ran.received.size, 1)
  }

  // the time left to the onset is the wall clock's, read once the closure is looked up
  // (`NodeKernel/Forge.hs:651-664` at ee9649b0): the clock fiber finds the slot unknown at its
  // onset and publishes none for a minute
  List("the closure is looked up", "the closure applies").foreach { during =>
    test(s"a live forger, the slot begun but unknown while $during, certifies with nothing more") {
      for
        c <- certifiable
        (after, tip, slot, point, _, real) = c
        lost <- Deferred[IO, Unit]
        prepared <- Ref.of[IO, Option[FiniteDuration]](None)
        looked = during == "the closure is looked up"
        applied = applying(
          real,
          nes => if looked then IO.pure(Right(nes)) else IO.never
        )
        certifying = new LeiosCertifying[IO, MirrorState]:
          def closure(point: EbPoint)(using Raise[IO, StorageError]) =
            lost.get.whenA(looked) *> applied.closure(point)
          def certificate(rbHash: RbHash) = applied.certificate(rbHash)
          def closed(
              chain: MirrorState,
              t: Option[BlockRef],
              p: NewEpochState[Dijkstra],
              held: LeiosCertifying.HeldClosure,
              s: BigInt
          )(using Raise[IO, StorageError]) = applied.closed(chain, t, p, held, s)
        ran <- live(
          after,
          tip,
          slot,
          certifying,
          at = {
            case (Forger.Point.Prepared(`slot`), _) =>
              IO.realTime.flatMap(t => prepared.set(Some(t)))
            case _ => IO.unit
          },
          known = Some(_ != slot),
          onEvent = {
            case ForgeEvent.Clock(_: ClockTrace.CurrentSlotUnknown) => lost.complete(()).void
            case _                                                  => IO.unit
          }
        )
        ended <- prepared.get
      yield
        assertEquals(ran.handedOn, Vector.empty, ran.events.toString)
        assertEquals(ran.received.size, 1, ran.events.toString)
        val block = leiosBlock(ran.received.head)
        assertEquals(block.header.slot, slot)
        assert(block.leiosCertificate.isDefined)
        assertEquals(DijkstraEraTxs.ofBlock(ran.received.head).map(_.id), Vector.empty)
        assert(ran.leios.contains(LeiosForgeTrace.EndorserBlockCutShort(point)), ran.leios.toString)
        // at the onset, not when the clock fiber next publishes a slot
        assertEquals(ended, Some(geometry.slotLengthMillis.toLong.millis))
    }
  }

  // `validateHeader` runs before `onForgedLeiosEb` and `addBlockAsync` (ouroboros-consensus
  // ee9649b0 `NodeKernel/Forge.hs:399-455`), and only a block that passed it is reported as
  // certifying (`:433-439`)
  test("a live forger sends neither the endorser block nor the block whose header is invalid") {
    for
      c <- certifiable
      (after, tip, slot, point, _, real) = c
      // a closure that leaves the pool's transaction to the endorser block
      certifying = applying(real, nes => IO.pure(Right(nes)))
      valid <- live(after, tip, slot, certifying)
      refused <- live(after, tip, slot, certifying, counter = 7)
    yield
      assertEquals(valid.handedOn.map(_.forged.point.slot.toBigInt), Vector(slot))
      assertEquals(valid.received.size, 1, valid.events.toString)
      assert(leiosBlock(valid.received.head).header.leios.blockBodyContainsLeiosCert)
      assert(leiosBlock(valid.received.head).leiosCertificate.isDefined)
      assertEquals(
        valid.leios.collect { case t: LeiosForgeTrace.BlockCertified => t },
        Vector(LeiosForgeTrace.BlockCertified(slot, point))
      )
      assertEquals(refused.handedOn, Vector.empty)
      assertEquals(refused.received, Vector.empty)
      assertEquals(refused.leios, Vector.empty)
      assertEquals(
        refused.loop.collect { case ForgeTrace.ForgedInvalidBlock(s, _, why) => s -> why },
        Vector(
          slot -> ForgedInvalid.Header(
            HeaderError.Praos2(
              Praos2Error.CounterOverIncremented(Word64.fromUnsigned(0), Word64.fromUnsigned(7))
            )
          )
        )
      )
      assertEquals(refused.loop.collect { case t: ForgeTrace.ForgedBlock => t }, Vector.empty)
      assertEquals(refused.pool.entries.size, 1)
  }

  test(
    "a certifying block from the committee's votes passes the Leios checks, Praos2's header rules, BlockFetch's and block application"
  ) {
    certifying.map { (certifyingBlock, split, cert, after, announcingBlock, endorsing) =>
      val tip = refOf(announcingBlock.header)
      // the body: the certificate and no transaction; the header's flag says so
      split.body match
        case BlockBuilder.Assembly.InDijkstra(body, _) =>
          assertEquals(body.leiosCertificate, Some(cert))
          assertEquals(body.transactions, Vector.empty)
        case other => fail(s"not a Dijkstra body: $other")
      assert(certifyingBlock.leios.leios.blockBodyContainsLeiosCert)
      // the Leios checks block application runs, against the parent's chain-dependent state
      LeiosCertification.check(
        after.protocol.dep,
        Some(tip.hash),
        Some(committeeOf(after)),
        cert
      ) match
        case Right(Right(certified)) => assertEquals(certified.point, endorsing.forged.point)
        case other                   => fail(s"the certificate does not hold: $other")
      // Praos2's header rules, as a peer's ChainSync runs them
      val start = rules.at(after) match
        case s: NodeHeaderState.Shelley => s.copy(previous = Some(tip))
        case other                      => fail(s"not a Shelley header state: $other")
      rules.validate(after, Some(tip), start, received(certifyingBlock.leios.raw)) match
        case Outcome.Valid(_) => ()
        case other            => fail(s"slot ${certifyingBlock.slot}: $other")
      // BlockFetch's check of the block against its header
      BlockTransport.check(certifyingBlock.header, certifyingBlock.raw) match
        case Right(d: Block.Dijkstra) => assertEquals(d.block.faults, Vector.empty)
        case other                    => fail(s"not a well-formed Dijkstra block: $other")
      // the node's own application of the block, with the endorser block the store holds at the
      // point the parent's ledger state announced (`applyEndorserBlockIfCertified`,
      // ouroboros-consensus e22007791 `Forker.hs:518-545`), the certificate judged by BBODY
      val point = MirrorDijkstra.announcedPoint(
        EraNes.InEra(xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SDijkstra, nesOf(after)),
        certifies = true
      )
      assertEquals(point, Some(endorsing.forged.point))
      val certified = point.map(p =>
        MirrorDijkstra.resolve[cats.Id](
          p,
          eb =>
            val closure = closureOf(endorsing).get(eb)
            (
              closure.map(c =>
                xyz.kd5ujc.scarab.storage.LeiosEb.encode(
                  c.map((t, b) => t -> xyz.kd5ujc.scarab.protocol.LeiosWord.Word32.wrap(b.size))
                )
              ),
              closure
            )
          ,
          ReferenceBuild.Leios
        )
      )
      MirrorRules.applyBlock(
        after,
        certifyingBlock.header,
        certifyingBlock.raw,
        setup.praos,
        setup.globals,
        setup.byronRules,
        setup.handOver,
        setup.byronHistory,
        PlutusBackend.default,
        dijkstra = MirrorDijkstra.Read(None, certified, None)
      ) match
        case Right(Right(next)) =>
          // the closure's transaction is applied: its outputs are in the UTxO set
          val utxo = nesOf(next).es.ls.utxo.utxo.utxo
          assert(utxo.contains(xyz.kd5ujc.scarab.ledger.TxIn(tx.id, 0)))
          assert(
            !nesOf(after).es.ls.utxo.utxo.utxo.contains(xyz.kd5ujc.scarab.ledger.TxIn(tx.id, 0))
          )
        case other => fail(s"the certifying block was not applied: $other")
    }
  }

  // `checkLeiosCert` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:1503-1545`)
  // for a certifying block whose claim chain selection's check did not decide, through the node's
  // block rules: judged before the endorser block is applied ([[LeiosClaimCheck.backstop]]), on
  // the predecessor's committee, which is the one the block's slot seats. The committee's
  // certificate holds and the block applies; one over another block's hash refuses the block as
  // the arrival's check does (`:532-540`), whatever its endorser block; the committee's
  // certificate over an endorser block the store lacks stops the node as before
  test(
    "through the block rules, a certificate whose claim is not held is judged before its endorser block"
  ) {
    for
      c <- certifying
      (certifyingBlock, split, _, after, announcingBlock, endorsing) = c
      picked <- slots
      (_, _, certB) = picked
      tip = refOf(announcingBlock.header)
      other = RbHash
        .fromBytes(Bytes.fromArray(Array.fill[Byte](32)(9)))
        .getOrElse(fail("not 32 bytes"))
      wrong = right(
        Certificate.aggregate(
          committeeOf(after).committee,
          Vector(0, 1, 2, 3)
            .map(i =>
              right(SeatId.fromInt(i)) ->
                right(xyz.kd5ujc.scarab.crypto.bls.MinSig.sign(voters(i)._1, other.signable))
            )
            .toMap
        )
      )
      refusedBlock = split.body match
        case BlockBuilder.Assembly.InDijkstra(body, e) =>
          forge(
            tip,
            certifyingBlock.slot,
            certB,
            BlockBuilder.Assembly.InDijkstra(body.copy(leiosCertificate = Some(wrong)), e)
          )
        case other => fail(s"not a Dijkstra body: $other")
      applied = (store: LeiosStore[IO], block: Forged) =>
        for
          committees <- Ref.of[IO, MirrorRules.SeatedCommittees](
            MirrorRules.SeatedCommittees.empty
          )
          rules = new MirrorRules[IO](
            setup.praos,
            setup.globals,
            setup.byronRules,
            setup.handOver,
            setup.byronHistory,
            PlutusBackend.default,
            leios = Some(
              MirrorRules.Leios(
                store,
                committees,
                IO.pure(xyz.kd5ujc.scarab.consensus.leios.LeiosValidClaims.empty)
              )
            )
          )
          result <- Handle
            .allow[NodeError](rules(after, block.header, block.raw).map(Right(_)))
            .rescue(e => IO.pure(Left(e)))
        yield result
      valid <- applied(new MirrorDijkstraSuite.Holding(closureOf(endorsing)), certifyingBlock)
      invalid <- applied(new MirrorDijkstraSuite.Holding(Map.empty), refusedBlock)
      missing <- applied(new MirrorDijkstraSuite.Holding(Map.empty), certifyingBlock)
    yield
      valid match
        case Right(next) =>
          assert(
            nesOf(next).es.ls.utxo.utxo.utxo.contains(xyz.kd5ujc.scarab.ledger.TxIn(tx.id, 0))
          )
        case Left(e) => fail(s"the certifying block was not applied: ${e.message}")
      invalid match
        case Left(
              xyz.kd5ujc.scarab.ledger.ValidationError(
                point,
                xyz.kd5ujc.scarab.ledger.BlockFailure.LeiosCert(
                  xyz.kd5ujc.scarab.ledger.LeiosCertRejection.Invalid(_)
                )
              )
            ) =>
          assertEquals(point, refusedBlock.header.point)
        case other => fail(s"not the certificate's refusal: $other")
      missing match
        case Left(
              xyz.kd5ujc.scarab.ledger.ChainError.DijkstraBlock(
                _,
                xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect.Closure(
                  xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect.ReferencesMissing(eb)
                )
              )
            ) =>
          assertEquals(eb, endorsing.forged.point.hash)
        case other => fail(s"not the missing endorser block's stop: $other")
  }

  test(
    "the endorser block a certifying block announces is formed from the pool's snapshot after the closure"
  ) {
    for
      c <- certifying
      (_, split, _, after, announcingBlock, endorsing) = c
      tip = refOf(announcingBlock.header)
      slot = announcingBlock.slot + gap
      parent = parentOf(after, tip, slot)
      vs <- votes(after, announcingBlock.header.hash, Vector(0, 1, 2, 3))
      real = certifier(closureOf(endorsing), vs)
      // the same decision with a closure that changes nothing: the pool's transaction applies then
      unchanged = new LeiosCertifying[IO, MirrorState]:
        def closure(point: EbPoint)(using Raise[IO, StorageError]) = real.closure(point)
        def certificate(rbHash: RbHash) = real.certificate(rbHash)
        def closed(
            chain: MirrorState,
            t: Option[BlockRef],
            p: NewEpochState[Dijkstra],
            held: LeiosCertifying.HeldClosure,
            s: BigInt
        )(using Raise[IO, StorageError]) =
          IO.pure(Right(p))
      mempool <- pool(after, tip)
      untouched <- partitioned(after, parent, slot, split.decision, unchanged, mempool)
    yield
      // after the certified closure, the transaction's inputs are spent: no endorser block
      split.body match
        case BlockBuilder.Assembly.InDijkstra(body, e) =>
          assertEquals(e, None)
          assertEquals(body.transactions, Vector.empty)
        case other => fail(s"not a Dijkstra body: $other")
      // on the parent without it, the ranking block still takes none, and the endorser block
      // takes the transaction
      untouched.body match
        case BlockBuilder.Assembly.InDijkstra(body, Some(e)) =>
          assertEquals(body.transactions, Vector.empty)
          assert(body.leiosCertificate.isDefined)
          assertEquals(e.transactions.toVector.map(_.id), Vector(tx.id))
          val rb = Bytes.fromArray(Array.fill[Byte](32)(7))
          val eb = e.forged
          assertEquals(
            DijkstraForge.forged(slot, rb, untouched.body),
            Vector(
              LeiosForgeTrace.BlockForged(
                slot,
                eb.point,
                1,
                eb.body.encodedSize,
                eb.closure.head._2.size.toLong
              ),
              LeiosForgeTrace.BlockAnnounced(rb, eb.point),
              LeiosForgeTrace.CertifiedAndAnnounced(slot, rb)
            )
          )
        case other => fail(s"no endorser block: $other")
  }

  // the memo of the certified closure's application (#1380)

  /** A certifier whose closure application gives `result` of its run's number, from 1, counted. */
  private def counted(
      runs: Ref[IO, Int],
      result: Int => Raise[IO, StorageError] ?=> IO[Either[NodeError, NewEpochState[Dijkstra]]]
  ): LeiosCertifying[IO, MirrorState] = new LeiosCertifying[IO, MirrorState]:
    def closure(point: EbPoint)(using Raise[IO, StorageError]) =
      IO.pure(Some(held(point)))
    def certificate(rbHash: RbHash) = IO.pure(None)
    def closed(
        chain: MirrorState,
        t: Option[BlockRef],
        p: NewEpochState[Dijkstra],
        held: LeiosCertifying.HeldClosure,
        s: BigInt
    )(using Raise[IO, StorageError]) =
      runs.updateAndGet(_ + 1).flatMap(n => result(n))

  /** The endorser block at `point` with nothing in it, for a certifier that does not read it. */
  private def held(point: EbPoint) =
    LeiosCertifying.HeldClosure(point, Bytes.empty, Vector.empty)

  private def ebHash(b: Int): EbHash =
    EbHash.fromBytes(Bytes.fromArray(Array.fill[Byte](32)(b.toByte)))

  private def applied(
      memo: LeiosCertifying[IO, MirrorState],
      state: MirrorState,
      tip: Option[BlockRef],
      eb: EbHash
  )(using Raise[IO, StorageError]): IO[Either[NodeError, NewEpochState[Dijkstra]]] =
    memo.closed(
      state,
      tip,
      nesOf(state),
      held(EbPoint(xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(BigInt(1)), eb)),
      BigInt(1)
    )

  private val refused: NodeError = ForgeError.UnsupportedProtocol(ForgeProtocolProblem.LeftConway)

  test(
    "the memoised closure is the one the certifier applies, at the forging slot and later (#1380)"
  ) {
    for
      c <- certifying
      (_, split, _, after, announcingBlock, endorsing) = c
      tip = refOf(announcingBlock.header)
      slot = announcingBlock.slot + gap
      parent = parentOf(after, tip, slot)
      point = split.decision match
        case CertifyDecision.Certify(_, p) => p
        case other                         => fail(s"not certified: $other")
      vs <- votes(after, announcingBlock.header.hash, Vector(0, 1, 2, 3))
      real = certifier(closureOf(endorsing), vs)
      memo <- LeiosCertifying.memoized(real)
      fresh <- closedAt(real, parent, point, slot)
      later <- closedAt(real, parent, point, slot + 3)
      // warmed in the slot after the tip, as the forger warms it, then asked for when it forges
      warmed <- closedAt(memo, parent, point, tip.slot + 1)
      forged <- closedAt(memo, parent, point, slot)
    yield
      assert(fresh.isRight, fresh.toString)
      assertEquals(later, fresh)
      assertEquals(warmed, fresh)
      assertEquals(forged, fresh)
  }

  test("the memo asks its certifier for nothing of a closure it has applied") {
    for
      state <- state39
      asked <- IO(new java.util.concurrent.atomic.AtomicInteger(0))
      under = new LeiosCertifying[IO, MirrorState]:
        def closure(point: EbPoint)(using Raise[IO, StorageError]) = IO.pure(Some(held(point)))
        def certificate(rbHash: RbHash) = IO.pure(None)
        def closed(
            chain: MirrorState,
            t: Option[BlockRef],
            p: NewEpochState[Dijkstra],
            held: LeiosCertifying.HeldClosure,
            s: BigInt
        )(using Raise[IO, StorageError]) =
          // counted when the effect is made, not when it runs: what a certifier computes before
          // its effect must not be computed on a hit either
          val _ = asked.incrementAndGet()
          IO.pure(Right(p))
      memo <- LeiosCertifying.memoized(under)
      cold <- applied(memo, state, Some(tip39), ebHash(1))
      warm <- applied(memo, state, Some(tip39), ebHash(1))
      times <- IO(asked.get)
    yield
      assertEquals(warm, cold)
      assertEquals(times, 1)
  }

  test(
    "the memo applies a closure once per tip and endorser block, and keeps only results (#1380)"
  ) {
    for
      state <- state39
      nes = nesOf(state)
      other = Some(refOf(chain(38)._1))
      runs <- Ref.of[IO, Int](0)
      failing <- Ref.of[IO, Boolean](false)
      memo <- LeiosCertifying.memoized(
        counted(runs, _ => failing.get.map(f => if f then Left(refused) else Right(nes)))
      )
      a1 <- applied(memo, state, Some(tip39), ebHash(1))
      a2 <- applied(memo, state, Some(tip39), ebHash(1))
      once <- runs.get
      // another endorser block or another tip is another application
      _ <- applied(memo, state, Some(tip39), ebHash(2))
      _ <- applied(memo, state, other, ebHash(1))
      three <- runs.get
      // two are kept: the first, the oldest, is applied again
      _ <- applied(memo, state, Some(tip39), ebHash(1))
      four <- runs.get
      // a failure the application reached is given, and not kept
      _ <- failing.set(true)
      f1 <- applied(memo, state, other, ebHash(3))
      _ <- failing.set(false)
      f2 <- applied(memo, state, other, ebHash(3))
      six <- runs.get
      // nor is a raise: the next call applies the closure again
      raising <- Ref.of[IO, Int](0)
      raised <- LeiosCertifying.memoized(
        counted(
          raising,
          n =>
            if n == 1 then
              summon[Raise[IO, StorageError]].raise(StorageError.DatabaseInUse("leios"))
            else IO.pure(Right(nes))
        )
      )
      r1 <- Handle
        .allow[StorageError](applied(raised, state, Some(tip39), ebHash(1)).map(Right(_)))
        .rescue(e => IO.pure(Left(e)))
      r2 <- applied(raised, state, Some(tip39), ebHash(1))
      twice <- raising.get
    yield
      assertEquals((a1, a2, once), (Right(nes), Right(nes), 1))
      assertEquals((three, four), (3, 4))
      assertEquals((f1, f2, six), (Left(refused), Right(nes), 6))
      assertEquals((r1, r2, twice), (Left(StorageError.DatabaseInUse("leios")), Right(nes), 2))
  }

  test(
    "a call while the closure is applied waits for it, and applies it itself once cancelled (#1380)"
  ) {
    for
      state <- state39
      nes = nesOf(state)
      runs <- Ref.of[IO, Int](0)
      entered <- Deferred[IO, Unit]
      gate <- Deferred[IO, Unit]
      // the first run waits at the gate once it has begun
      underlying = counted(
        runs,
        n => (entered.complete(()) *> gate.get).whenA(n == 1).as(Right(nes))
      )
      memo <- LeiosCertifying.memoized(underlying)
      first <- applied(memo, state, Some(tip39), ebHash(1)).start
      _ <- entered.get
      second <- applied(memo, state, Some(tip39), ebHash(1)).start
      _ <- gate.complete(())
      a <- first.joinWithNever
      b <- second.joinWithNever
      waited <- runs.get
      // cancelled while it applies, the next call applies the closure itself
      cancelledRuns <- Ref.of[IO, Int](0)
      began <- Deferred[IO, Unit]
      held = counted(
        cancelledRuns,
        n => (began.complete(()) *> IO.never[Unit]).whenA(n == 1).as(Right(nes))
      )
      cancelling <- LeiosCertifying.memoized(held)
      stuck <- applied(cancelling, state, Some(tip39), ebHash(1)).start
      _ <- began.get
      _ <- stuck.cancel
      after <- applied(cancelling, state, Some(tip39), ebHash(1))
      reapplied <- cancelledRuns.get
    yield
      assertEquals((a, b, waited), (Right(nes), Right(nes), 1))
      assertEquals((after, reapplied), (Right(nes), 2))
  }

  // In the three below a call started while the application runs may find it running or, on
  // another schedule, only after it ended: the results and the count of applications asserted are
  // the same either way, which is what the memo promises its callers.

  test(
    "a call that waited never gets the application's refusal: it asks again and applies it (#1380)"
  ) {
    state39.flatMap { state =>
      val nes = nesOf(state)
      (
        for
          runs <- Ref.of[IO, Int](0)
          entered <- Deferred[IO, Unit]
          gate <- Deferred[IO, Unit]
          // the first run is refused once it is let go, the next applies
          memo <- LeiosCertifying.memoized(
            counted(
              runs,
              n =>
                if n == 1 then (entered.complete(()) *> gate.get).as(Left(refused))
                else IO.pure(Right(nes))
            )
          )
          owner <- applied(memo, state, Some(tip39), ebHash(1)).start
          _ <- entered.get
          waiter <- applied(memo, state, Some(tip39), ebHash(1)).start
          _ <- gate.complete(())
          own <- owner.joinWithNever
          waited <- waiter.joinWithNever
          n <- runs.get
        yield assertEquals((own, waited, n), (Left(refused), Right(nes), 2))
      )
    }
  }

  test(
    "an application still running is never dropped by the bound, however many are reached (#1380)"
  ) {
    state39.flatMap { state =>
      val nes = nesOf(state)
      (
        for
          runs <- Ref.of[IO, Int](0)
          entered <- Deferred[IO, Unit]
          gate <- Deferred[IO, Unit]
          memo <- LeiosCertifying.memoized(
            counted(runs, n => (entered.complete(()) *> gate.get).whenA(n == 1).as(Right(nes)))
          )
          held <- applied(memo, state, Some(tip39), ebHash(1)).start
          _ <- entered.get
          // three others reached, one more than the bound keeps
          _ <- List(2, 3, 4).traverse_(b => applied(memo, state, Some(tip39), ebHash(b)))
          again <- applied(memo, state, Some(tip39), ebHash(1)).start
          _ <- gate.complete(())
          first <- held.joinWithNever
          second <- again.joinWithNever
          whileHeld <- runs.get
          // the oldest reached one was dropped, and is applied again
          _ <- applied(memo, state, Some(tip39), ebHash(2))
          dropped <- runs.get
        yield
          assertEquals((first, second, whileHeld), (Right(nes), Right(nes), 4))
          assertEquals(dropped, 5)
      )
    }
  }

  test("after a cancelled application the calls that waited apply the closure once (#1380)") {
    state39.flatMap { state =>
      val nes = nesOf(state)
      (
        for
          runs <- Ref.of[IO, Int](0)
          began <- Deferred[IO, Unit]
          memo <- LeiosCertifying.memoized(
            counted(runs, n => (began.complete(()) *> IO.never[Unit]).whenA(n == 1).as(Right(nes)))
          )
          stuck <- applied(memo, state, Some(tip39), ebHash(1)).start
          _ <- began.get
          waiters <- List.fill(3)(applied(memo, state, Some(tip39), ebHash(1)).start).sequence
          _ <- stuck.cancel
          results <- waiters.traverse(_.joinWithNever)
          n <- runs.get
        yield assertEquals((results, n), (List.fill(3)(Right(nes)), 2))
      )
    }
  }

  // the pool's certifying view (#1380)

  test(
    "the certifying view is the pool revalidated on the closure, as the forger revalidates it at its slot (#1380)"
  ) {
    for
      c <- certifying
      (_, split, _, after, announcingBlock, endorsing) = c
      tip = refOf(announcingBlock.header)
      judged = tip.slot + 1
      slot = announcingBlock.slot + gap
      parent = parentOf(after, tip, slot)
      point = split.decision match
        case CertifyDecision.Certify(_, p) => p
        case other                         => fail(s"not certified: $other")
      vs <- votes(after, announcingBlock.header.hash, Vector(0, 1, 2, 3))
      closed <- closedAt(certifier(closureOf(endorsing), vs), parent, point, judged)
      applied = closed.fold(e => fail(e.toString), identity)
      mempool <- poolAt(after, tip)
      held <- mempool.snapshot
      env = envOf(after, judged)
      snapshots <- DijkstraSnapshots.ofPool[IO](mempool, None, IO.pure(env))
      // the forger's revalidation on a state ticked to a slot, at that slot
      fresh = (nes: NewEpochState[Dijkstra], at: BigInt) =>
        snapshots.forSlot(
          ticked(nes, at),
          Some(tip.hash),
          at,
          setup.txClock.at(after, Era.Dijkstra, at),
          unhurried
        )
      onClosure <- fresh(applied, judged)
      onClosureLater <- fresh(applied, slot)
      // a closure that changes nothing: the pool's transaction applies
      onParent <- fresh(parent.unticked, judged)
      // the transaction removed from the pool, then held again under a new ticket
      _ <- mempool.removeTxsEvenIfValid(Set(tx.id))
      emptied <- mempool.snapshot
      _ <- mempool.add(submitted, Source.Local).map(added => assert(added.isRight, added))
      again <- mempool.snapshot
    yield
      def viewOn(nes: NewEpochState[Dijkstra], pool: MempoolState) =
        val base = ticked(nes, judged)
        CertifyingView
          .build(point.hash, Some(tip.hash), base.epoch.toBigInt, DijkstraState.of(base), pool, env)
          .getOrElse(fail("no view"))
      def read(view: CertifyingView, pool: MempoolState, at: BigInt) =
        view
          .snapshotFor(point.hash, Some(tip.hash), at, pool, geometry)
          .map(r => DijkstraSnapshots.snapshotOf(r.kept, r.withheld))
      val closure = viewOn(applied, held)
      val plain = viewOn(parent.unticked, held)
      // the closure spends the transaction's inputs: the view drops what the pool holds
      assertEquals(held.entries.map(_.id), Vector(tx.id))
      assertEquals(onClosure.held, Vector.empty)
      assertEquals(onParent.held.map(_.tx.id), Vector(tx.id))
      // at the slot it was judged at and at the forging slot: the forger's revalidation
      assertEquals(read(closure, held, judged), Some(onClosure))
      assertEquals(read(closure, held, slot), Some(onClosureLater))
      assertEquals(read(plain, held, judged), Some(onParent))
      // another endorser block, another tip, an earlier slot or the next epoch: none
      assertEquals(closure.snapshotFor(ebHash(9), Some(tip.hash), judged, held, geometry), None)
      assertEquals(
        closure.snapshotFor(point.hash, Some(refOf(chain(38)._1).hash), judged, held, geometry),
        None
      )
      assertEquals(read(closure, held, tip.slot), None)
      assertEquals(read(closure, held, geometry.firstSlot(geometry.epochOf(judged) + 1)), None)
      // a removal of a transaction the view kept: none until the view is built again
      assert(plain.removedFrom(emptied))
      assertEquals(read(plain, emptied, judged), None)
      assertEquals(
        read(viewOn(parent.unticked, emptied), emptied, judged),
        Some(DijkstraSnapshot.empty)
      )
      // a removal of one it dropped changes nothing it kept
      assert(!closure.removedFrom(emptied))
      assertEquals(read(closure, emptied, judged), Some(onClosure))
      // caught up with a transaction held after it was built: the revalidation of the pool
      def caught(view: CertifyingView) =
        view.caughtUp(view.pending(again), view.revalidation.state, env)
      val fromEmpty = viewOn(parent.unticked, emptied)
      assertEquals(fromEmpty.pending(again).map(_.id), Vector(tx.id))
      assertEquals(read(caught(fromEmpty), again, judged), Some(onParent))
      assertEquals(read(caught(viewOn(applied, emptied)), again, judged), Some(onClosure))
      // a verdict withheld is the admission's it was reached for: held again under a new ticket,
      // the transaction is another admission, and the removed one's verdict is not given
      val first = held.entries.headOption.getOrElse(fail("nothing held"))
      val reason = Rejection.WrongEra(Era.Dijkstra.index, Era.Dijkstra)
      val withheld =
        closure.copy(revalidation = closure.revalidation.copy(withheld = Vector(first -> reason)))
      assertEquals(
        read(withheld, held, judged).map(_.withheld),
        Some(Map(Mempool.Ticket.of(held.entries.head) -> reason))
      )
      assertEquals(read(withheld, again, judged).map(_.withheld), Some(Map.empty))
  }

  test("a certifying view whose worker fails is no longer read: the forger revalidates (#1380)") {
    for
      c <- certifying
      (_, split, _, after, announcingBlock, endorsing) = c
      tip = refOf(announcingBlock.header)
      judged = tip.slot + 1
      parent = parentOf(after, tip, judged)
      point = split.decision match
        case CertifyDecision.Certify(_, p) => p
        case other                         => fail(s"not certified: $other")
      vs <- votes(after, announcingBlock.header.hash, Vector(0, 1, 2, 3))
      closed <- closedAt(certifier(closureOf(endorsing), vs), parent, point, judged)
      base = ticked(closed.fold(e => fail(e.toString), identity), judged)
      mempool <- poolAt(after, tip)
      // the view is built on an empty pool, and the transaction is held after it
      _ <- mempool.removeTxsEvenIfValid(Set(tx.id))
      emptied <- mempool.snapshot
      env = envOf(after, judged)
      // the environment the build reads, then a failure when the worker brings the view up to date,
      // then the environment again for the forger's read
      built <- Deferred[IO, Unit]
      reads <- Ref.of[IO, Int](0)
      environment = reads.updateAndGet(_ + 1).flatMap {
        case 1 => built.complete(()).as(env)
        case 2 => IO.raiseError(new IllegalStateException("the environment is gone"))
        case _ => IO.pure(env)
      }
      snapshots <- DijkstraSnapshots.ofPool[IO](mempool, None, environment)
      // the worker ends with its outcome as a value: its failure may come before the join, and a
      // fiber that ends failed with no one joined is reported by the runtime as uncaught
      worker <- snapshots.certifying(point.hash, Some(tip.hash), base).attempt.start
      _ <- built.get
      _ <- mempool.add(submitted, Source.Local).map(added => assert(added.isRight, added))
      ended <- worker.joinWithNever
      read <- snapshots.certifyingFor(point.hash, Some(tip.hash), judged)
      now <- mempool.snapshot
    yield
      assert(ended.isLeft, ended.toString)
      // the view the worker built kept nothing that left the pool: only the worker's end takes it
      // away, and the forger then revalidates
      val view = CertifyingView
        .build(
          point.hash,
          Some(tip.hash),
          base.epoch.toBigInt,
          DijkstraState.of(base),
          emptied,
          env
        )
        .getOrElse(fail("no view"))
      assert(!view.removedFrom(now))
      assert(view.snapshotFor(point.hash, Some(tip.hash), judged, now, geometry).isDefined)
      assertEquals(read, None)
  }

  test(
    "a certifying block takes the certifying view, applying no closure and revalidating nothing (#1380)"
  ) {
    for
      c <- certifying
      (_, split, _, after, announcingBlock, _) = c
      tip = refOf(announcingBlock.header)
      slot = announcingBlock.slot + gap
      parent = parentOf(after, tip, slot)
      point = split.decision match
        case CertifyDecision.Certify(_, p) => p
        case other                         => fail(s"not certified: $other")
      mempool <- poolAt(after, tip)
      snapshots <- DijkstraSnapshots.ofPool[IO](mempool, None, IO.pure(envOf(after, slot)))
      held <- snapshots.forSlot(
        ticked(parent.unticked, slot),
        Some(tip.hash),
        slot,
        setup.txClock.at(after, Era.Dijkstra, slot),
        unhurried
      )
      runs <- Ref.of[IO, Int](0)
      viewing = new DijkstraSnapshots[IO]:
        def forSlot(
            ticked: NewEpochState[Dijkstra],
            tip: Option[Bytes],
            at: BigInt,
            clock: xyz.kd5ujc.scarab.ledger.PosixClock,
            limits: SnapshotFor.Limits
        )(using Raise[IO, StorageError]) = IO(fail("revalidated"))
        def certifying(eb: EbHash, t: Option[Bytes], base: NewEpochState[Dijkstra])(using
            Raise[IO, StorageError]
        ) = IO.unit
        def certifyingFor(eb: EbHash, t: Option[Bytes], at: BigInt) =
          IO.pure(Option.when(eb == point.hash && t == Some(tip.hash) && at == slot)(held))
      params = MirrorEra.params(parent.ticked)
      ebLimit = Capacity.endorserBlockCapacity(params)
      out <- DijkstraForge.partition[IO, MirrorState](
        slot,
        parent,
        split.decision,
        Capacity.dijkstraBlockUnit(params),
        ebLimit,
        viewing,
        counted(runs, _ => IO(fail("applied"))),
        nes => Right(ticked(nes, slot)),
        setup.txClock.at(after, Era.Dijkstra, slot)
      )
      // without preparation the same parent, whose certificate and closure the node holds, gets an
      // ordinary block of the pool's transactions
      (unprepared, _) <- DijkstraForge.unprepared[IO, MirrorState](
        slot,
        parent,
        Capacity.dijkstraBlockUnit(params),
        snapshots,
        setup.txClock.at(after, Era.Dijkstra, slot)
      )
      applications <- runs.get
    yield
      assertEquals(applications, 0)
      unprepared match
        case BlockBuilder.Assembly.InDijkstra(body, None) =>
          assertEquals(body.leiosCertificate, None)
          assertEquals(body.transactions.map(_.id), Vector(tx.id))
        case other => fail(s"unprepared block announced an EB: $other")
      out.body match
        case BlockBuilder.Assembly.InDijkstra(body, Some(e)) =>
          assertEquals(body.transactions, Vector.empty)
          assert(body.leiosCertificate.isDefined)
          assertEquals(e.transactions.toVector.map(_.id), Vector(tx.id))
        case other => fail(s"no endorser block from the view: $other")
  }
