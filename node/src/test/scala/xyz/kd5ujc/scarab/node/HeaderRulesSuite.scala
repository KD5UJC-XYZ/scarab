// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.MirrorSteps.verdict
import xyz.kd5ujc.scarab.consensus.{BlockRef, ChainSelection, Compute, SelectView, VolatileChain}
import xyz.kd5ujc.scarab.ledger.{GenesisInternalProblem, Header, HeaderVrf, PeerError}
import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.mtl.{Ask, Handle, Stateful, Tell}
import cats.{Applicative, Functor}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.ledger.{
  BlockFailure,
  ChainError,
  EnvelopeError,
  HeaderError,
  HeaderStructureProblem,
  PraosError,
  OCertError,
  PoolDistribution,
  StakeView,
  ValidationError
}
import xyz.kd5ujc.scarab.consensus.{EraConsensusConfig, HeaderCheckpoints, Praos, PraosConfig}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, PraosVrfCertificate as Vrf}
import xyz.kd5ujc.scarab.ledger.PraosHeader
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayBbodyPredFailure
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  Conway,
  ConwayNewEpochState,
  EpochNo,
  FuturePParams,
  Network,
  ShelleyBasedEra,
  VocabError,
  Word64
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, EraLedgerState, MirrorState, PraosState}
import xyz.kd5ujc.scarab.consensus.HeaderRules.{ForecastReason, Outcome}
import xyz.kd5ujc.scarab.node.forge.{ForgedChain, ForgedChainSetup}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.{EraRead, ErasStates, InEra}
import xyz.kd5ujc.scarab.protocol.Era
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

/** Header-first validation (G6) against headers a pool really forged: it accepts exactly what the
  * block rules accept, with the same resulting state, from any recent anchor; and a header changed
  * in any field it signs or proves is refused.
  */
class HeaderRulesSuite extends ScalaCheckSuite:
  private val rules = NodeHeaderRules[MirrorState](ForgedChain.config, ForgedChain.globals)

  private lazy val forged: ForgedChain = ForgedChain.forge(0 until 90, epoch = 0).unsafeRunSync()

  private def ref(h: Header.Shelley) = BlockRef(h.slot, h.hash, h.blockNo)

  /** The header state before block `i`. */
  private def before(i: Int): NodeHeaderState.Shelley =
    NodeHeaderState.Shelley(
      if i == 0 then forged.genesis.protocol else forged.states(i - 1).protocol,
      Era.Conway,
      forged.headers.take(i).lastOption.map(ref),
      forged.genesis.consensus.byron.firstShelleyEpoch
    )

  private def expected(i: Int): NodeHeaderState.Shelley =
    before(i).copy(state = forged.states(i).protocol, previous = Some(ref(forged.headers(i))))

  /** The state and tip of the chain after block `i - 1 - lag` (the genesis for a negative index).
    */
  private def anchor(i: Int, lag: Int): (MirrorState, Option[BlockRef]) =
    val j = i - 1 - lag
    val (state, tip) =
      if j < 0 then (forged.genesis, None) else (forged.states(j), Some(ref(forged.headers(j))))
    (state, tip)

  test("the forged chain is long enough to be a test") {
    assert(forged.headers.size >= 30, forged.headers.size.toString)
  }

  test("every header validates from the state after its parent, with the state the block gives") {
    forged.headers.zipWithIndex.foreach { case (h, i) =>
      val (state, tip) = anchor(i, 0)
      rules.validate(state, tip, before(i), h) match
        case Outcome.Valid(next) => assertEquals(next, expected(i), s"block $i")
        case other               => fail(s"block $i: $other")
    }
  }

  property("from an anchor a few blocks behind the parent the outcome is the same") {
    forAll(Gen.choose(0, forged.headers.size - 1), Gen.choose(0, 3)) { (i, lag) =>
      val (state, tip) = anchor(i, lag)
      rules.validate(state, tip, before(i), forged.headers(i)) ==
        Outcome.Valid(expected(i))
    }
  }

  property("the header state read from the parent's ledger state names the parent") {
    // our chain had the parent when the peer's chain was found on it, and has since left it: the
    // newest state of ours on the peer's chain is older than the parent
    forAll(Gen.choose(1, forged.headers.size - 1), Gen.choose(0, 3)) { (i, lag) =>
      val (state, tip) = anchor(i, lag)
      rules.validate(state, tip, rules.at(forged.states(i - 1)), forged.headers(i)) match
        case Outcome.Valid(next: NodeHeaderState.Shelley) =>
          assertEquals(next.state, forged.states(i).protocol)
          assertEquals(next.previous, Some(ref(forged.headers(i))))
        case other => fail(s"block $i from $lag blocks before its parent: $other")
    }
  }

  private given Tell[IO, GenesisInternalProblem] with
    val functor: Functor[IO] = Functor[IO]
    def tell(problem: GenesisInternalProblem): IO[Unit] =
      IO.raiseError(new AssertionError(problem.message))

  private def selectionOf(
      chain: Ref[IO, VolatileChain[MirrorState]]
  ): Ask[IO, ChainSelection.Local] =
    new Ask[IO, ChainSelection.Local]:
      val applicative = Applicative[IO]
      def ask[E2 >: ChainSelection.Local]: IO[E2] = chain.get.map(c =>
        ChainSelection.Local(
          c.anchor.point,
          SelectView(-1, 0, None, 0, None),
          c.blocks.map((ref, _) =>
            ChainSelection.LocalBlock(
              ref.point,
              forged.headers.find(_.point == ref.point).fold(fail(s"no header $ref"))(SelectView.of)
            )
          )
        )
      )

  test("a header of the ledger's era waits where its parent is of a later era, once placed") {
    val i = 10
    val (state, tip) = anchor(i, 0)
    val header = forged.headers(i)
    val later = before(i).copy(era = Era.Dijkstra)
    def judged(h: Header) = rules.validate(state, tip, later, h)
    assertEquals(rules.validate(state, tip, before(i), header), Outcome.Valid(expected(i)))
    assertEquals(
      judged(header),
      Outcome.Later(ForecastReason.AnchorBehindParent(tip.fold(BigInt(0))(_.slot)))
    )
    assertEquals(
      judged(header.copy(blockNo = header.blockNo + 1)),
      Outcome.Invalid(
        HeaderError.Structure(
          HeaderStructureProblem.BlockNumber(header.blockNo + 1, header.blockNo)
        )
      )
    )
  }

  test("a gate started at our tip accepts the next header after our chain rolled that block back") {
    val result = (for
      chain <- Ref.of[IO, VolatileChain[MirrorState]](chainBefore(6))
      given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(chain)
      given Ask[IO, ChainSelection.Local] = selectionOf(chain)
      check = HeaderCheck.forNodeChain[IO, MirrorState](
        rules,
        Compute.inline[IO],
        ForgedChain.geometry.k.toInt
      )
      gate <- check.start(chainBefore(6).tip)
      // a switch to another fork starts with a rollback to the block before; the immutable tip stays
      _ <- chain.update(_.rollback(forged.headers(4).point).fold(e => fail(e.message), identity))
      accepted <- Handle
        .allow[PeerError](
          gate
            .accept(Vector(SyncEvent.RollForward(forged.headers(6), ChainSync.Tip.Origin)))
            .map(_.asRight[PeerError])
        )
        .rescue(e => IO.pure(e.asLeft[Unit]))
      counts <- gate.counts
    yield (accepted, counts)).unsafeRunSync()
    assertEquals(result, (Right(()), HeaderGate.Counts(1, 0, 0)))
  }

  private def flip(bytes: Bytes, at: Int): Bytes =
    val a = bytes.toArray
    a(at % a.length) = (a(at % a.length) ^ 0x01).toByte
    Bytes.fromArray(a)

  private def invalid(i: Int, h: Header.Shelley): Option[HeaderError] =
    val (state, tip) = anchor(i, 0)
    rules.validate(state, tip, before(i), h) match
      case Outcome.Invalid(e) => Some(e)
      case _                  => None

  private def tampered(h: Header.Shelley, kind: Int, at: Int): Header.Shelley = kind match
    case 0 =>
      h.vrf match
        case HeaderVrf.Praos(c) =>
          h.copy(vrf = HeaderVrf.Praos(c.copy(proof = flip(c.proof, at))))
        case other => fail(s"unexpected $other")
    case 1 =>
      h.vrf match
        case HeaderVrf.Praos(c) =>
          h.copy(vrf = HeaderVrf.Praos(c.copy(output = flip(c.output, at))))
        case other => fail(s"unexpected $other")
    case 2 => h.copy(kesSignature = flip(h.kesSignature, at))
    case 3 => h.copy(opCert = h.opCert.copy(sigma = flip(h.opCert.sigma, at)))
    case 4 => h.copy(opCert = h.opCert.copy(hotVkey = flip(h.opCert.hotVkey, at)))
    case 5 => h.copy(issuerVkey = flip(h.issuerVkey, at))
    case 6 => h.copy(vrfVkey = flip(h.vrfVkey, at))
    case _ => h.copy(slot = h.slot + 1)

  property("a header changed in a field that is proven or signed is refused") {
    forAll(
      Gen.choose(0, forged.headers.size - 1),
      Gen.choose(0, 7),
      Gen.choose(0, 400)
    ) { (i, kind, at) =>
      invalid(i, tampered(forged.headers(i), kind, at)).isDefined
    }
  }

  test("the refusals name the rule family: Praos for keys and proofs") {
    val h = forged.headers(10)
    assert(invalid(10, tampered(h, 0, 3)).exists(_.isInstanceOf[HeaderError.Praos]))
    assert(invalid(10, tampered(h, 2, 3)).exists(_.isInstanceOf[HeaderError.Praos]))
    assert(invalid(10, tampered(h, 5, 3)).exists(_.isInstanceOf[HeaderError.Praos]))
  }

  /** The validation of block `i` (`MirrorRules.applyBlock`) under `config` from the state after its
    * parent, with `header` announced for its body. A tampered copy keeps the original hash, so the
    * block's decoded header still matches it and every rule reads the tampered fields, as
    * header-first validation does.
    */
  private def applied(
      i: Int,
      header: Header.Shelley,
      config: PraosConfig
  ): Either[BlockFailure, MirrorState] =
    MirrorRules
      .applyBlock(
        if i == 0 then forged.genesis else forged.states(i - 1),
        header,
        forged.raws(i),
        config,
        forged.globals,
        None,
        None,
        ForgedChain.mirrorEnv.byron,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default
      )
      .verdict

  /** Header-first validation of block `i` 's `header` under `config`, from the state after its
    * parent: the refusal, if it is one.
    */
  private def refused(i: Int, header: Header.Shelley, config: PraosConfig): Option[HeaderError] =
    val (state, tip) = anchor(i, 0)
    NodeHeaderRules[MirrorState](config, forged.globals)
      .validate(state, tip, before(i), header) match
      case Outcome.Invalid(e) => Some(e)
      case _                  => None

  /** The refusal block application gives for the same rule: the families both paths share. */
  private def atBlock(error: HeaderError): Option[BlockFailure] = error match
    case HeaderError.Envelope(e) => Some(BlockFailure.Envelope(e))
    case HeaderError.Praos(e)    => Some(BlockFailure.Praos(e))
    case HeaderError.TPraos(e)   => Some(BlockFailure.TPraos(e))
    case _                       => None

  // Issue 879: block application re-runs every header-first check, as the reference's
  // `applyHelper` re-runs `validateHeader` (ouroboros-consensus 82ecba329, Ledger/Extended.hs
  // 189-206), so a header refused header-first is refused by its block's own validation with the
  // same cause. The rows cover the checks both paths run through `MirrorRules`: the checkpoints,
  // the envelope and the Praos protocol (VRF, KES, operational certificate, keys, slot).
  test("a header refused header-first is refused by its block's validation for the same cause") {
    val i = 10
    val h = forged.headers(i)
    val config = forged.config
    val checkpointed = config.copy(checkpoints =
      HeaderCheckpoints(Map(h.blockNo -> Bytes(Vector.fill(32)(7.toByte))))
    )
    val rows: Vector[(String, Header.Shelley, PraosConfig)] = Vector(
      ("checkpoint", h, checkpointed),
      ("header size", h.copy(raw = Bytes(h.raw.value ++ Vector.fill(1 << 16)(0.toByte))), config),
      ("VRF proof", tampered(h, 0, 3), config),
      ("VRF output", tampered(h, 1, 3), config),
      ("KES signature", tampered(h, 2, 3), config),
      ("empty KES signature", h.copy(kesSignature = Bytes.empty), config),
      ("operational certificate signature", tampered(h, 3, 3), config),
      (
        "empty operational certificate signature",
        h.copy(opCert = h.opCert.copy(sigma = Bytes.empty)),
        config
      ),
      ("operational certificate hot key", tampered(h, 4, 3), config),
      ("issuer key", tampered(h, 5, 3), config),
      ("VRF key", tampered(h, 6, 3), config),
      ("slot", tampered(h, 7, 0), config)
    )
    assert(applied(i, h, config).exists(_ === forged.states(i)), "the untampered block applies")
    rows.foreach { (name, header, rowConfig) =>
      refused(i, header, rowConfig) match
        case None => fail(s"$name: not refused header-first")
        case Some(error) =>
          atBlock(error) match
            case None => fail(s"$name: $error has no block-application counterpart")
            case Some(expected) =>
              assertEquals(applied(i, header, rowConfig).left.toOption, Some(expected), name)
    }
  }

  // The TPraos eras of the era-walking capture (fixtures/eras), original blocks of a reference
  // cluster: Shelley and Allegra with the overlay schedule (d = 1), Mary and Alonzo without it.
  test(
    "a TPraos header refused header-first is refused by its block's validation for the same cause"
  ) {
    val setup = ErasStates.setup
    given HeaderTimeRead[MirrorState] = HeaderTimeRead.mirror(setup.byronHistory)
    val eras =
      NodeHeaderRules[MirrorState](setup.praos, setup.globals, setup.byronRules, setup.handOver)
    Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo).foreach { era =>
      // a block well inside the era, past its first block's hand-over
      val i = ErasStates.blocks.indexWhere(_.era == era) + 5
      val before = ErasStates.samples(i - 1)
      val h = ErasStates.blocks(i).header match
        case s: Header.Shelley if s.era == era => s
        case other                             => fail(s"$era: block $i is $other")
      val (nonce, leader) = h.vrf match
        case HeaderVrf.TPraos(n, l) => (n, l)
        case other                  => fail(s"$era: $other")
      def refusedFirst(header: Header.Shelley): Option[HeaderError] =
        eras.validate(before.mirror, Some(before.anchor), eras.at(before.mirror), header) match
          case Outcome.Invalid(e) => Some(e)
          case _                  => None
      def appliedAt(header: Header.Shelley): Either[BlockFailure, MirrorState] =
        MirrorSteps.block(setup, before.mirror, header, ErasStates.raws(i))
      val rows: Vector[(String, Header.Shelley)] = Vector(
        "header size" -> h.copy(raw = Bytes(h.raw.value ++ Vector.fill(1 << 16)(0.toByte))),
        "nonce VRF proof" -> h.copy(vrf =
          HeaderVrf.TPraos(nonce.copy(proof = flip(nonce.proof, 3)), leader)
        ),
        "leader VRF proof" -> h.copy(vrf =
          HeaderVrf.TPraos(nonce, leader.copy(proof = flip(leader.proof, 3)))
        ),
        "KES signature" -> tampered(h, 2, 3),
        "operational certificate signature" -> tampered(h, 3, 3),
        "operational certificate hot key" -> tampered(h, 4, 3),
        "issuer key" -> tampered(h, 5, 3),
        "VRF key" -> tampered(h, 6, 3),
        "slot" -> tampered(h, 7, 0)
      )
      assert(appliedAt(h).exists(_ === ErasStates.samples(i).mirror), s"$era: the block applies")
      rows.foreach { (name, header) =>
        refusedFirst(header) match
          case None => fail(s"$era $name: not refused header-first")
          case Some(error) =>
            atBlock(error) match
              case None => fail(s"$era $name: $error has no block-application counterpart")
              case Some(expected) =>
                assertEquals(appliedAt(header).left.toOption, Some(expected), s"$era $name")
      }
    }
  }

  /** The node's chain after the forged blocks before `i`. */
  private def chainBefore(i: Int): VolatileChain[MirrorState] =
    forged.headers
      .take(i)
      .zip(forged.states)
      .foldLeft(VolatileChain.genesis(ForgedChain.geometry.k.toInt, forged.genesis)) {
        case (chain, (h, s)) => chain.extend(h, s).fold(e => fail(e.message), _._1)
      }

  // Block number, slot order and previous hash: header-first validation checks them in
  // `NodeHeaderRules`, block application when the block extends the node's chain
  // (`VolatileChain.extend`), which refuses it as not connected to the tip, for the same cause. A
  // block the rules accepted that fails there by its number or its slot is an invalid block; a
  // previous hash that is not the tip's is the node's own failure, since a candidate follows the
  // predecessor links from a point of our chain (`Follower.misplaced`, #1403).
  test("a header refused header-first for its place in the chain cannot extend the chain") {
    val i = 10
    val h = forged.headers(i)
    val parent = forged.headers(i - 1)
    val other = Bytes(Vector.fill(32)(7.toByte))
    val rows: Vector[(String, Header.Shelley, HeaderStructureProblem)] = Vector(
      (
        "block number",
        h.copy(blockNo = h.blockNo + 1),
        HeaderStructureProblem.BlockNumber(h.blockNo + 1, h.blockNo)
      ),
      (
        "slot not after the parent's",
        h.copy(slot = parent.slot),
        HeaderStructureProblem.SlotNumber(parent.slot, parent.slot + 1)
      ),
      (
        "previous hash",
        h.copy(prevHash = Some(other)),
        HeaderStructureProblem.PreviousHash(Some(other), Some(parent.hash))
      )
    )
    val chain = chainBefore(i)
    assert(chain.extend(h, forged.states(i)).isRight, "the untampered block extends the chain")
    rows.foreach { (name, header, problem) =>
      val unconnected = ChainError.NotConnected(header.point, chain.tip, problem)
      assertEquals(invalid(i, header), Some(HeaderError.Structure(problem)), name)
      assertEquals(chain.extend(header, forged.states(i)).left.toOption, Some(unconnected), name)
      val refusal = ValidationError(header.point, BlockFailure.HeaderStructure(problem))
      val blocks = problem match
        case HeaderStructureProblem.PreviousHash(_, _) => false
        case _                                         => true
      assertEquals(Follower.misplaced(header, unconnected), Option.when(blocks)(refusal), name)
    }
    // the number and the slot are checked before the previous hash, so a header that does not
    // name the tip fails by its number first: that is the node's own failure, never a refusal
    val stray = h.copy(blockNo = h.blockNo + 1, prevHash = Some(other))
    val byNumber = HeaderStructureProblem.BlockNumber(h.blockNo + 1, h.blockNo)
    val notLinked = ChainError.NotConnected(stray.point, chain.tip, byNumber)
    assertEquals(chain.extend(stray, forged.states(i)).left.toOption, Some(notLinked))
    assertEquals(Follower.misplaced(stray, notLinked), None)
    assertEquals(
      Follower.misplaced(
        stray,
        ChainError.NotConnected(stray.point, ChainSync.Point.Origin, byNumber)
      ),
      None
    )
  }

  test("a block body larger than the parameters allow is an envelope error") {
    val h = forged.headers(3).copy(bodySize = BigInt(1) << 40)
    assert(invalid(3, h).exists(_.isInstanceOf[HeaderError.Envelope]))
  }

  test("an operational certificate counter that went backwards is refused") {
    val i = 12
    val (state, tip) = anchor(i, 0)
    val ahead = before(i).state.dep match
      case ChainDepState.Praos(p) =>
        before(i).state.copy(dep =
          ChainDepState.Praos(
            p.copy(ocertCounters =
              p.ocertCounters.transform((_, v) => Word64.fromUnsigned(v.bits + 5))
            )
          )
        )
      case other => fail(s"not a Praos state: $other")
    assert(before(i).state.counters.nonEmpty)
    rules.validate(state, tip, before(i).copy(state = ahead), forged.headers(i)) match
      case Outcome.Invalid(
            HeaderError.Praos(PraosError.OCert(OCertError.CounterOutOfRange(current, got)))
          ) =>
        assertEquals(current, forged.headers(i).opCert.sequence + 5)
        assertEquals(got, forged.headers(i).opCert.sequence)
      case other => fail(other.toString)
  }

  test("a header beyond the stability window of the anchor has to wait for the chain to advance") {
    val i = forged.headers.indexWhere(
      _.slot > forged.headers.head.slot + ForgedChain.geometry.stabilityWindow.toBigInt + 5
    )
    assert(i > 3)
    val laterTip = Some(ref(forged.headers(0)))
    val later = forged.states(0)
    assert(
      rules.validate(later, laterTip, before(i), forged.headers(i)).isInstanceOf[Outcome.Later[?]]
    )
    // from an anchor within the window the same header is checked
    val (near, nearTip) = anchor(i, 2)
    assertEquals(
      rules.validate(near, nearTip, before(i), forged.headers(i)),
      Outcome.Valid(expected(i))
    )
  }

  // Epochs of 10 slots with 3k/f = 30, forged from a ledger in epoch 2 (slots 20-29) into epoch 3.
  private val short = ForgedChainSetup(
    ForgedChain.geometry.copy(epochLength = xyz.kd5ujc.scarab.ledger.TestGeometry.slots(10))
  )
  private lazy val shortChain: ForgedChain = short.forge(20 until 40, epoch = 2).unsafeRunSync()
  private val shortRules = NodeHeaderRules[MirrorState](short.config, short.globals)

  private def shortBefore(i: Int): NodeHeaderState.Shelley =
    NodeHeaderState.Shelley(
      if i == 0 then shortChain.genesis.protocol else shortChain.states(i - 1).protocol,
      Era.Conway,
      shortChain.headers.take(i).lastOption.map(ref),
      shortChain.genesis.consensus.byron.firstShelleyEpoch
    )

  /** The state with the mark snapshot of its epoch state emptied. */
  private def withoutMark(m: MirrorState): MirrorState =
    m.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        val es = i.state.nes.es
        val empty = es.snapshots.copy(mark = short.snapshotOf(Vector.empty))
        m.copy(ext =
          m.ext.copy(ledgerState =
            m.ext.ledgerState.withState(
              EraLedgerState.InShelleyEra(
                i.era,
                i.state.copy(nes = i.state.nes.copy(es = es.copy(snapshots = empty)))
              )
            )
          )
        )
      case _ => fail("the state is in Byron")

  test("a header two epochs past the ledger is forecast with the current distribution (TICKF)") {
    // `futureForecast` ticks with TICKF (cardano-ledger f649f975, `Shelley/Rules/Tick.hs:185-242`,
    // `Conway/Rules/Tickf.hs:34-66`): the mark distribution only into the next epoch, the current
    // one for any later epoch
    val i = shortChain.headers.indexWhere(h => short.geometry.epochOf(h.slot) == 3)
    assert(i > 0, shortChain.headers.map(_.slot).toString)
    val j = i - 1
    assertEquals(short.geometry.epochOf(shortChain.headers(j).slot), BigInt(2))
    val tip = Some(ref(shortChain.headers(j)))
    val expected =
      shortBefore(i).copy(
        state = shortChain.states(i).protocol,
        previous = Some(ref(shortChain.headers(i)))
      )
    // the ledger one epoch earlier than it is: the header is two epochs past it, checked with the
    // current distribution and one nonce rotation from its parent's epoch
    val older = withEpoch(shortChain.states(j), -1)
    assertEquals(
      shortRules.validate(older, tip, shortBefore(i), shortChain.headers(i)),
      Outcome.Valid(expected)
    )
    // without a mark distribution the next epoch has no leader, but two epochs on is unaffected
    val unmarked = withoutMark(shortChain.states(j))
    assert(
      !shortRules
        .validate(unmarked, tip, shortBefore(i), shortChain.headers(i))
        .isInstanceOf[Outcome.Valid[?]]
    )
    assertEquals(
      shortRules.validate(withEpoch(unmarked, -1), tip, shortBefore(i), shortChain.headers(i)),
      Outcome.Valid(expected)
    )
  }

  test("an Origin ledger forecast excludes its native stability-window endpoint") {
    val limit = ForgedChain.geometry.stabilityWindow.toBigInt
    val header = forged.headers.head.copy(slot = limit)
    assertEquals(
      rules.validate(forged.genesis, None, rules.at(forged.genesis), header),
      Outcome.Later(ForecastReason.Horizon(limit, 0))
    )
  }

  test("the former far-slot Origin bypass now waits for a ledger forecast") {
    val original = ForgedChain.forge(5000 until 5008).unsafeRunSync()
    val header = original.headers.head
    assert(header.slot >= 5000)
    assertEquals(
      rules.validate(original.genesis, None, rules.at(original.genesis), header),
      Outcome.Later(ForecastReason.Horizon(header.slot, 0))
    )
  }

  /** The state with its new-epoch state `by` epochs later. */
  private def withEpoch(m: MirrorState, by: Long): MirrorState =
    m.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        val epoch = EpochNo
          .fromBigInt(i.state.nes.epoch.toBigInt + by)
          .fold(v => fail(v.toString), identity)
        m.copy(ext =
          m.ext.copy(ledgerState =
            m.ext.ledgerState.withState(
              EraLedgerState.InShelleyEra(
                i.era,
                i.state.copy(nes = i.state.nes.copy(epoch = epoch))
              )
            )
          )
        )
      case _ => fail("the state is in Byron")

  test("a header whose epoch precedes the ledger's is a structure error") {
    val tip = Some(ref(forged.headers(4)))
    val state = forged.states(4)
    val ahead = withEpoch(state, 1)
    assert(
      rules.validate(ahead, tip, before(5), forged.headers(5)) match
        case Outcome.Invalid(HeaderError.Structure(_)) => true
        case _                                         => false
    )
  }

  test(
    "a Byron header after a Shelley-based chain: its envelope, then its era, then the forecast"
  ) {
    val last = forged.headers.size - 1
    val (state, tip) = (forged.states(last), ref(forged.headers(last)))
    // epochs of one slot: a boundary header of epoch 0 names the genesis, not a block
    def byron(boundary: Boolean, slot: BigInt, number: BigInt) = Header
      .UnsizedByron(
        Bytes(Vector.fill(1)(1.toByte)),
        Bytes(Vector.fill(32)(9.toByte)),
        boundary,
        epoch = slot,
        slotInEpoch = 0,
        epochSlots = 1,
        blockNo = number,
        prevHash = Some(tip.hash)
      )
      .withSizeHint(FetchTesting.sizeHint(1))
    def judged(h: Header) = rules.validate(state, Some(tip), rules.at(state), h)
    val bound = tip.slot + 1 + ForgedChain.geometry.stabilityWindow.toBigInt
    Vector(false, true).foreach { boundary =>
      Vector(tip.slot + 1, bound - 1).foreach(slot =>
        judged(byron(boundary, slot, tip.blockNo + 1)) match
          case Outcome.Invalid(
                HeaderError.Envelope(EnvelopeError.WrongEra(Era.Byron, expected, _, _))
              ) =>
            assertNotEquals(expected, Era.Byron)
          case other => fail(s"slot $slot: $other")
      )
      assertEquals(
        judged(byron(boundary, tip.slot + 1, tip.blockNo)),
        Outcome.Invalid(
          HeaderError.Structure(HeaderStructureProblem.BlockNumber(tip.blockNo, tip.blockNo + 1))
        )
      )
      judged(byron(boundary, bound, tip.blockNo)) match
        case Outcome.Later(_) => ()
        case other            => fail(s"at the bound: $other")
    }
  }

  private lazy val crossing: ForgedChain =
    ForgedChain.forge(5950 until 6050, seed = 3).unsafeRunSync()

  test("across an epoch boundary the next epoch's headers are validated from the previous epoch") {
    val geometry = ForgedChain.geometry
    val firstOfNext = crossing.headers.indexWhere(h => geometry.epochOf(h.slot) == 6)
    assert(firstOfNext > 0, "the forged chain must cross the boundary")
    // every header of epoch 6 within the window of the last block of epoch 5
    val last = firstOfNext - 1
    val anchorTip = Some(
      BlockRef(
        crossing.headers(last).slot,
        crossing.headers(last).hash,
        crossing.headers(last).blockNo
      )
    )
    val anchorState = crossing.states(last)
    var prev = rules.at(crossing.states(last))
    val window = (firstOfNext until crossing.headers.size)
      .takeWhile(i =>
        crossing.headers(i).slot <= crossing.headers(last).slot + geometry.stabilityWindow.toBigInt
      )
    assert(window.nonEmpty)
    window.foreach { i =>
      rules.validate(anchorState, anchorTip, prev, crossing.headers(i)) match
        case Outcome.Valid(next) =>
          assertEquals(next.protocol, Some(crossing.states(i).protocol), s"block $i")
          prev = next
        case other => fail(s"block $i: $other")
    }
  }

  test("the next epoch's parameter-dependent envelope is checked before its body arrives") {
    val first = crossing.headers.indexWhere(h => ForgedChain.geometry.epochOf(h.slot) == 6)
    assert(first > 0)
    val last = first - 1
    val state = crossing.states(last)
    val tip = Some(ref(crossing.headers(last)))
    val tooLarge = crossing.headers(first).copy(bodySize = BigInt(1) << 40)
    rules.validate(state, tip, rules.at(state), tooLarge) match
      case Outcome.Invalid(
            HeaderError.Envelope(_: xyz.kd5ujc.scarab.ledger.EnvelopeError.BlockSizeTooLarge)
          ) =>
        ()
      case other => fail(other.toString)
  }

  /** `state` in Conway with the parameters its governance state predicts for the next epoch. */
  private def predicting(state: MirrorState, future: FuturePParams): MirrorState =
    state.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        i.era match
          case ShelleyBasedEra.SConway =>
            val nes =
              ConwayNewEpochState.gov.modify(_.copy(futurePParams = future))(i.state.nes)
            val next = EraLedgerState.InShelleyEra(i.era, i.state.copy(nes = nes))
            state.copy(ext = state.ext.copy(ledgerState = state.ext.ledgerState.withState(next)))
          case other => fail(s"not in Conway: $other")
      case other => fail(s"not in Conway: $other")

  private def ledgerOf[A](state: MirrorState)(f: EraRead[?] => A): A =
    state.ledger(None) match
      case Right(Some(InEra.Of(_, ledger))) => f(ledger)
      case other                            => fail(s"no Shelley-based ledger: $other")

  test("a header of the next epoch is held to a parameter update only once it is definite") {
    // TICKF: `Conway/Rules/Tickf.hs:42-70`, `Shelley/Rules/Tick.hs:140-155`, cardano-ledger f649f975
    val geometry = ForgedChain.geometry
    val first = crossing.headers.indexWhere(h => geometry.epochOf(h.slot) == 6)
    assert(first > 0)
    val state = crossing.states(first - 1)
    val tip = Some(ref(crossing.headers(first - 1)))
    val current = ledgerOf(state)(_.params)
    // a limit no block body meets
    val tight = current.copy(maxBlockBodySize = 0)
    val potential = predicting(state, FuturePParams.PotentialPParamsUpdate(Some(tight)))
    val definite = predicting(state, FuturePParams.DefinitePParamsUpdate(tight))
    def validated(anchor: MirrorState) =
      rules.validate(anchor, tip, rules.at(anchor), crossing.headers(first))
    assert(clue(validated(potential)).isInstanceOf[Outcome.Valid[?]])
    validated(definite) match
      case Outcome.Invalid(HeaderError.Envelope(_: EnvelopeError.BlockSizeTooLarge)) => ()
      case other => fail(other.toString)
    // by the slot asked for: a potential update is adopted from the slot of no return of the
    // entered epoch, and no update where the forecast does not enter the next epoch
    val globals = Globals(ForgedChain.globals, geometry)
    val settled = globals.slotOfNoReturn(6)
    def limits(anchor: MirrorState) =
      Vector(geometry.firstSlot(6) - 1, geometry.firstSlot(6), settled - 1, settled)
        .appended(geometry.firstSlot(7))
        .map(slot => ledgerOf(anchor)(_.forecastParams(globals, slot).maxBlockBodySize))
    val kept = current.maxBlockBodySize
    val adopted = BigInt(0)
    assertEquals(limits(potential), Vector(kept, kept, kept, adopted, kept))
    assertEquals(limits(definite), Vector(kept, adopted, adopted, adopted, kept))
  }

  test(
    "a mainnet Conway header two major versions ahead is valid, and BBODY refuses its block (#935)"
  ) {
    // the parameters are at major 10, so mainnet's BBODY allows 11 (`Conway/Rules/Bbody.hs:293-312`,
    // cardano-ledger f649f975), and no header rule reads the version (`envelopeCheck`,
    // `Shelley/Protocol/EnvelopeChecks.hs:77-91`, ouroboros-consensus 82ecba32)
    val setup =
      new ForgedChainSetup(ForgedChainSetup.defaultGeometry, (BigInt(12), BigInt(0)))
    val ahead = setup.forge(0 until 20, epoch = 0).unsafeRunSync()
    val header = ahead.headers.head
    assertEquals(header.protocolVersion._1, BigInt(12))
    def outcomes(network: Network) =
      val globals = ahead.globals.copy(network = network)
      val check = NodeHeaderRules[MirrorState](ahead.config, globals)
      val applied = MirrorRules
        .applyBlock(
          ahead.genesis,
          header,
          ahead.raws.head,
          ahead.config,
          globals,
          None,
          None,
          setup.mirrorEnv.byron,
          xyz.kd5ujc.scarab.plutus.PlutusBackend.default
        )
        .verdict
      check.validate(ahead.genesis, None, check.at(ahead.genesis), header) -> applied
    val (onMainnet, block) = outcomes(Network.Mainnet)
    assert(clue(onMainnet).isInstanceOf[Outcome.Valid[?]])
    block match
      case Left(BlockFailure.ConwayBbody(refusal)) =>
        assertEquals(
          refusal.failures.toChain.toVector.collect {
            case ConwayBbodyPredFailure.HeaderProtVerTooHigh(m) =>
              m.supplied.value.toInt -> m.expected.value.toInt
          },
          Vector(12 -> 11)
        )
      case other => fail(s"not refused by BBODY: $other")
    val (onTestnet, admitted) = outcomes(Network.Testnet)
    assert(clue(onTestnet).isInstanceOf[Outcome.Valid[?]])
    assert(clue(admitted).isRight)
  }

  test("Praos preserves threshold, registration, vocabulary and certificate causes") {
    val h = forged.headers.head
    val state: PraosState = before(0).state.dep match
      case ChainDepState.Praos(p) => p
      case other                  => fail(s"expected PraosState, got $other")
    val secondState: PraosState = before(1).state.dep match
      case ChainDepState.Praos(p) => p
      case other                  => fail(s"expected PraosState, got $other")
    given EraConsensusConfig[Conway] = EraConsensusConfig.conway
    def asPraos(sh: Header.Shelley): PraosHeader[Conway] =
      PraosHeader
        .fromShelley(sh, ShelleyBasedEra.SConway)
        .getOrElse(fail(s"not Conway Praos header: ${sh.era}"))
    val pool = Blake2b.hash224.hash(h.issuerVkey)
    val vrf = Blake2b.hash256.hash(h.vrfVkey)
    // the share alone elects: the amount is another on purpose
    val known = PoolDistribution.empty.copy(
      Map(pool -> PoolDistribution.Stake(Rational(1), 0)),
      Map(pool -> vrf)
    )
    def validate(
        header: Header.Shelley = h,
        pools: PoolDistribution = known,
        config: xyz.kd5ujc.scarab.consensus.PraosConfig = ForgedChain.config
    ) =
      Praos.update(state, asPraos(header), pools, config)
    val wrongStateCompile = compileErrors(
      """
      def check(
          t: xyz.kd5ujc.scarab.consensus.state.TPraosState,
          ph: PraosHeader[Conway],
          pools: PoolDistribution,
          cfg: PraosConfig
      )(using EraConsensusConfig[Conway]) = Praos.update(t, ph, pools, cfg)
      """
    )
    assert(wrongStateCompile.contains("Found:"), wrongStateCompile)
    // the counter comes before the VRF checks (`Protocol/Praos.hs` 481–486): an issuer with no
    // counter whose pool is not in the stake distribution has no counter to start
    assertEquals(
      validate(pools = known.copy(stake = Map.empty)),
      Left(PraosError.OCert(OCertError.NoCounter(pool)))
    )
    // with the counter of its first block, the issuer's stake is looked up next
    assertEquals(
      Praos.update(
        secondState,
        asPraos(forged.headers(1)),
        known.copy(stake = Map.empty),
        ForgedChain.config
      ),
      Left(PraosError.IssuerWithoutStake(pool))
    )
    assertEquals(
      validate(pools = known.copy(vrf = Map.empty)),
      Left(PraosError.UnregisteredPool(pool))
    )
    val wrong = Bytes(Vector.fill(32)(0.toByte))
    assertEquals(
      validate(pools = known.copy(vrf = Map(pool -> wrong))),
      Left(PraosError.VrfKeyMismatch(pool, vrf, Set(wrong)))
    )
    assertEquals(
      Praos.validate(
        state,
        asPraos(h),
        StakeView.Unknown(Map.empty),
        ForgedChain.config
      ),
      Left(PraosError.OCert(OCertError.NoCounter(pool)))
    )
    assertEquals(
      Praos.validate(
        secondState,
        asPraos(forged.headers(1)),
        StakeView.Unknown(Map.empty),
        ForgedChain.config
      ),
      Left(PraosError.UnregisteredPool(pool))
    )
    assertEquals(
      Praos.validate(
        state,
        asPraos(h),
        StakeView.Unknown(Map(pool -> Set(wrong))),
        ForgedChain.config
      ),
      Left(PraosError.VrfKeyMismatch(pool, vrf, Set(wrong)))
    )
    assert(validate().isRight)
    // a pool with a share of 0 leads where f is 1, as `checkLeaderNatValue` has it
    val unstaked = known.copy(stake = Map(pool -> PoolDistribution.Stake.none))
    val always = Leader.Fraction.checked(1, 1).fold(e => fail(e.message), identity)
    assert(
      validate(
        pools = unstaked,
        config = ForgedChain.config.copy(activeSlotsCoeff = always)
      ).isRight
    )
    val active = Leader.Fraction.checked(0, 1).fold(e => fail(e.message), identity)
    assertEquals(
      validate(config = ForgedChain.config.copy(activeSlotsCoeff = active)),
      Left(PraosError.LeaderThreshold(Leader.Error.NonPositiveActiveSlotsCoefficient(0, 1)))
    )
    assertEquals(
      validate(header = h.copy(slot = -1)),
      Left(PraosError.Vocabulary(VocabError.Negative(VocabError.Kind.SlotNo, -1)))
    )
    assertEquals(
      validate(header = h.copy(opCert = h.opCert.copy(sequence = -1))),
      Left(PraosError.Vocabulary(VocabError.Negative(VocabError.Kind.OcertCounter, -1)))
    )
    assertEquals(
      validate(header = tampered(h, 1, 0)),
      Left(PraosError.VrfRejected(Vrf.Result.OutputMismatch))
    )
    assertEquals(
      validate(header = tampered(h, 2, 0)),
      Left(PraosError.OCert(OCertError.KesSignatureRejected))
    )
    // A header decodes with a VRF output of any length (#712), and the VRF check refuses it, as
    // `verifyCertified` does with `VRFKeyBadProof` (`Protocol/Praos.hs:587-592`,
    // ouroboros-consensus 82ecba32).
    val short = h.vrf match
      case HeaderVrf.Praos(c) => h.copy(vrf = HeaderVrf.Praos(c.copy(output = c.output.take(63))))
      case other              => fail(s"unexpected $other")
    assertEquals(
      validate(header = short),
      Left(PraosError.VrfRejected(Vrf.Result.Malformed(Vrf.Failure.ClaimedOutputLength(63))))
    )
  }

  test("certificate and KES failures retain their crypto causes through header validation") {
    val h = forged.headers.head
    val cause = xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate.Failure.Signature(
      xyz.kd5ujc.scarab.crypto.witness.WitnessInputError.MalformedSignatureLength(0)
    )
    assertEquals(
      invalid(0, h.copy(opCert = h.opCert.copy(sigma = Bytes.empty))),
      Some(HeaderError.Praos(PraosError.OCert(OCertError.OpCertFailure(cause))))
    )
    val kesCause = xyz.kd5ujc.scarab.crypto.kes.Sum6Kes.Signature448
      .fromBytes(Bytes.empty)
      .swap
      .toOption
      .getOrElse(fail("empty KES signature accepted"))
    assertEquals(
      invalid(0, h.copy(kesSignature = Bytes.empty)),
      Some(HeaderError.Praos(PraosError.OCert(OCertError.KesFailure(kesCause))))
    )
  }
