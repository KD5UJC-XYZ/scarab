// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.ledger.state.Network
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.ConfigSettings
import xyz.kd5ujc.scarab.ledger.TestGeometry
import cats.effect.{IO, Ref}
import fs2.concurrent.SignallingRef
import cats.mtl.{Handle, Raise, Stateful}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import java.time.Instant
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.consensus.Anchor
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.ledger.EpochGeometry
import xyz.kd5ujc.scarab.ledger.Header
import xyz.kd5ujc.scarab.ledger.NodeError
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, EraHistory, MirrorState}
import xyz.kd5ujc.scarab.ledger.state.{
  BlocksMade,
  Conway,
  MirrorEnv,
  NewEpochState,
  PoolDistr,
  StakePool
}
import xyz.kd5ujc.scarab.node.Follower
import xyz.kd5ujc.scarab.consensus.HeaderRules
import xyz.kd5ujc.scarab.node.{MirrorRules, NodeHeaderRules, NodeHeaderState}
import xyz.kd5ujc.scarab.node.{RefStateful, StartFloor}
import xyz.kd5ujc.scarab.node.mempool.ConwayPools
import xyz.kd5ujc.scarab.node.read.ConwayView
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.TxClock
import xyz.kd5ujc.scarab.ledger.Nonce
import xyz.kd5ujc.scarab.consensus.PraosConfig
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.TestLedger.Key
import xyz.kd5ujc.scarab.node.mempool.{Mempool, MempoolEnv, MempoolEvents, TxKit}
import xyz.kd5ujc.scarab.crypto.vrf.{Draft03Prover, PraosLeaderThreshold as Leader}

/** The pieces of the forger tests: a pool with all the stake, a chain with the real block rules, a
  * forger over them driven by hand or on the test clock.
  */
trait ForgeFixture:
  val geometry = EpochGeometry(
    Instant.EPOCH,
    1000,
    epochLength = TestGeometry.slots(1000),
    securityParam = TestGeometry.k(5),
    activeSlotsCoeff = TestGeometry.f("0.5")
  )
  val slotsPerKes = BigInt(100)
  val config = PraosConfig(
    geometry,
    slotsPerKes,
    maxKesEvolutions = 62,
    activeSlotsCoeff = Leader.Fraction.checked(1, 2).toOption.get
  )
  val globals =
    LedgerGlobals(
      TestLedger.Supply,
      1000,
      Rational(1, 2),
      network = Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      updateQuorum = xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(2L),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    )
  val epochNonce = Nonce.Hash(Blake2b.hash256.hash(Bytes(Vector(7))))

  def hex(b: Array[Byte]) = Bytes.fromArray(b)

  /** A pool with all the stake, its keys and an operational certificate starting at `kesStart`. The
    * forger it is given to owns `creds` 's keys and erases them when they are superseded (#1418);
    * what its VRF key file holds is kept apart, as the file is.
    */
  final case class Pool(creds: PoolCredentials, cold: Key, stake: Key):
    def id: Bytes = creds.poolId

    // `vrf.skey`'s payload, taken while the key is still the test's
    private val vrfFile: Bytes = creds.vrf.toBytes

    /** The pool's VRF key read from its file: a key of the read's own, each time. */
    def vrfRead: Draft03Prover.SigningKey =
      Draft03Prover.SigningKey.fromBytes(vrfFile).toOption.get

  /** `vrf` read again from its file: another key of the same seed, the read's own (#1418). */
  def reread(vrf: Draft03Prover.SigningKey): Draft03Prover.SigningKey =
    Draft03Prover.SigningKey.fromBytes(vrf.toBytes).toOption.get

  /** What a read of files that hold `files` finds: keys of the read's own, made anew at each read
    * as a reload reads them (#1418), so that a key the read erases is never one the test or the
    * forger holds.
    */
  def afresh(files: HotKeySource.Read[IO]): HotKeySource.Read[IO] = files match
    case HotKeySource.Read.Found(hot, vrf, adopt, voting) =>
      HotKeySource.Read.Found(hot.copy(kes = hot.kes.copy), reread(vrf), adopt, voting)
    case HotKeySource.Read.Absent(_) | HotKeySource.Read.Unrecovered(_, _) => files

  def pool(kesStart: Int, seed: Int = 1): Pool =
    val cold = TestLedger.key()
    val kes = Sum6KesSigning.generate(hex(Array.fill(32)(seed.toByte))).toOption.get
    val vrf =
      Draft03Prover.SigningKey.fromSeed(hex(Array.fill(32)((seed + 50).toByte))).toOption.get
    def be8(n: Long) = Array.tabulate[Byte](8)(i => (n >> (8 * (7 - i))).toByte)
    val signable = Bytes.fromArray(kes.verificationKey.toArray ++ be8(0) ++ be8(kesStart))
    val oc = Header.OpCert(kes.verificationKey, 0, kesStart, cold.sign(signable))
    Pool(PoolCredentials(vrf, kes, oc, cold.vkey), cold, TestLedger.key())

  /** The state of `funds` outputs of the test kit in which the pool has all the stake of the
    * epoch's distribution; it is not registered and is in no snapshot.
    */
  def ledgerWith(p: Pool, funds: Int): NewEpochState[Conway] =
    TxKit
      .native(funds)
      .copy(layout =
        NewEpochState.Layout.Node11_1(
          PoolDistr.of(
            ForgedChain.snapshotOf(Vector((p.stake.credential, p.creds, BigInt(1000000))))
          )
        )
      )

  /** The transactions' time translation, placed by this configuration's era history. */
  given TxClock[MirrorState] =
    TxClock.of(globals.systemStart, geometry, mirrorEnv.byron, config.forks)

  /** What the mirror reads of this configuration. */
  lazy val mirrorEnv: ConsensusMirrorEnv = ConsensusMirrorEnv(
    MirrorEnv(globals.network.wire, geometry, globals.updateQuorum),
    config.forks,
    EraHistory.ByronParams(
      geometry.k * 10,
      BigInt(20000),
      geometry.k
    ),
    xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1
  )

  /** The chain's state at the origin, with `ledger` as its Conway state. */
  def mirrorState(ledger: NewEpochState[Conway]): MirrorState =
    ForgedChain.genesisOf(mirrorEnv, ledger)

  /** The blocks the pool made in the epoch of the tip, in the state's own count. */
  def blocksMade(c: VolatileChain[MirrorState], id: Bytes): Option[BigInt] =
    ConwayView(c.state, c.tipRef).toOption.flatMap { nes =>
      xyz.kd5ujc.scarab.ledger.state.KeyHash
        .fromBytes[StakePool](id)
        .toOption
        .flatMap(k => BlocksMade.iso.get(nes.bcur).get(k))
        .map(_.toBigInt)
    }

  /** When a harness's node started, which bounds the slots its forger signs ([[StartFloor]],
    * #1970).
    */
  enum Started:
    /** A millisecond before the onset of the slot the clock reads when the forger is made: a node
      * that has run since before the test, so that it may sign the slot the test begins in.
      */
    case Before

    /** At the clock's reading when the forger is made: it signs no slot that had begun by then. */
    case Now

    /** At `floor`, read by the test before the forger is made, as the node's entry point reads its
      * start before the run's setup and storage.
      */
    case At(floor: StartFloor)

  final class Harness(
      val follower: Follower[IO, MirrorState],
      val forger: Forger[IO, MirrorState],
      val ref: SignallingRef[IO, VolatileChain[MirrorState]],
      val mempool: Mempool[IO],
      val events: SignallingRef[IO, Vector[ForgeEvent]],
      val raws: Ref[IO, Map[Bytes, Bytes]],
      val stamped: Ref[IO, Vector[(Instant, ForgeEvent)]]
  ):
    def chain: IO[VolatileChain[MirrorState]] = ref.get
    def seen: IO[Vector[ForgeEvent]] = events.get

    /** Until every slot up to `slot` is settled: a report of the slot driver. */
    def settled(slot: BigInt): IO[Unit] =
      forger.settledThrough.discrete.find(_ >= slot).compile.drain

    /** Until the clock fiber has published `slot` or a later one. */
    def clocked(slot: BigInt): IO[Unit] =
      forger.clockSlot.discrete.find(_.exists(_ >= slot)).compile.drain

  def harness(
      p: Pool,
      ledger: NewEpochState[Conway],
      forecastWindow: BigInt = 1000000,
      live: Boolean = false,
      offsetMillis: Long = 0,
      source: Option[HotKeySource[IO]] = None,
      ruleFailure: Option[BlockFailure] = None,
      verdicts: xyz.kd5ujc.scarab.ledger.Verdicts = xyz.kd5ujc.scarab.ledger.Verdicts.Direct,
      chainFailure: Option[ChainError] = None,
      rulesThrow: Option[Throwable] = None,
      storageFailure: Option[StorageError] = None,
      clock: Option[IO[Instant]] = None,
      started: Started = Started.Before,
      unbounded: Boolean = false,
      known: Option[BigInt => Boolean] = None,
      enabled: Boolean = true,
      protocolVersion: (BigInt, BigInt) =
        ConfigSettings().protocolVersion(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1),
      network: Network = globals.network,
      assertions: Assertions[IO] = Assertions.noop[IO],
      pause: Option[Forger.Point => IO[Unit]] = None,
      praos: PraosConfig = config,
      committedChain: Boolean = false,
      conwaySnapshots: Option[ConwaySnapshots[IO] => ConwaySnapshots[IO]] = None,
      txClock: TxClock[MirrorState] = summon[TxClock[MirrorState]],
      rulesPause: Header => IO[Unit] = _ => IO.unit,
      build: xyz.kd5ujc.scarab.protocol.ReferenceBuild = globals.referenceBuild,
      preparedForging: PreparationLeadSlots = PreparationLeadSlots.OneSlotBefore,
      headerRules: Option[HeaderRules[MirrorState, NodeHeaderState]] = None,
      evaluated: Option[Leadership.Evaluator => Leadership.Evaluator] = None
  )(using Handle[IO, NodeError]): IO[Harness] =
    given TxClock[MirrorState] = txClock
    given Assertions[IO] = assertions
    val rulesGlobals = globals.copy(network = network, referenceBuild = build)
    // the forger's bound on the forecast and the header rules' are one in the node, the stability
    // window; lifted here for the forger, it is lifted for the header rules by as large a `k`
    val reaching = praos.copy(geometry =
      praos.geometry.copy(securityParam =
        TestGeometry.k(((forecastWindow / 3).toInt).max(praos.geometry.k.toInt))
      )
    )
    for
      start <- IO.pure(mirrorState(ledger))
      ref <- SignallingRef.of[IO, VolatileChain[MirrorState]](
        VolatileChain.genesis(geometry.k.toInt, start)
      )
      given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(ref)
      realRules = MirrorRules[IO](
        praos.copy(verdicts = verdicts),
        rulesGlobals,
        None,
        None,
        mirrorEnv.byron,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default
      )
      rules = new xyz.kd5ujc.scarab.consensus.BlockRules[IO, MirrorState]:
        def apply(state: MirrorState, header: Header, raw: Bytes)(using
            Raise[IO, ValidationError],
            Raise[IO, StorageError],
            Raise[IO, ChainError]
        ): IO[MirrorState] =
          rulesPause(header) *> rulesThrow.fold(
            chainFailure.fold(
              ruleFailure.fold(realRules(state, header, raw))(failure =>
                ValidationError(header.point, failure).raise[IO, MirrorState]
              )
            )(_.raise[IO, MirrorState])
          )(IO.raiseError[MirrorState](_))
      mempoolBase <- cats.mtl
        .Raise[IO, NodeError]
        .fromEither(
          xyz.kd5ujc.scarab.node.read
            .ConwayView(start, None)
            .traverse(
              ConwayPools.ticked(
                _,
                Some(BigInt(4999)),
                MempoolEnv(
                  rulesGlobals,
                  geometry,
                  xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
                  xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
                )
              )
            )
            .leftMap(_.stop(BigInt(4999) + 1))
        )
      mempool <- Mempool.create[IO](
        mempoolBase,
        4999,
        MempoolEnv(
          rulesGlobals,
          geometry,
          xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
          xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
        ),
        None,
        MempoolEvents.none[IO]
      )
      raws <- Ref.of[IO, Map[Bytes, Bytes]](Map.empty)
      follower <- Follower.create[IO, MirrorState](
        rules,
        _ => IO.unit,
        geometry,
        persistence = Some(new xyz.kd5ujc.scarab.storage.ChainPersistence[IO, MirrorState]:
          def published = IO.unit
          def extended(
              ref: BlockRef,
              raw: Bytes,
              immutable: Vector[BlockRef],
              anchor: xyz.kd5ujc.scarab.consensus.Anchor[MirrorState]
          )(using Raise[IO, StorageError], Raise[IO, ChainError]) =
            storageFailure.fold(raws.update(_.updated(ref.hash, raw)))(_.raise[IO, Unit])
          def rolledBack(to: xyz.kd5ujc.scarab.protocol.ChainSync.Point)(using
              Raise[IO, StorageError],
              Raise[IO, ChainError]
          ) = IO.unit)
      )
      // The pool is synchronised with the chain once an adoption is reported, before the step
      // that adopted returns: the node's watcher (`MempoolSync`) does it from a fiber of its own,
      // and these tests read the pool after their steps as if it had caught up.
      synced = ref.get.flatMap(c =>
        cats.mtl
          .Raise[IO, NodeError]
          .fromEither(
            xyz.kd5ujc.scarab.node.read
              .ConwayView(c.state, c.tipRef)
              .traverse(
                ConwayPools.ticked(
                  _,
                  c.tipRef.map(_.slot),
                  MempoolEnv(
                    rulesGlobals,
                    geometry,
                    xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
                    xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
                  )
                )
              )
              .leftMap(_.stop(c.tipRef.fold(BigInt(0))(_.slot + 1)))
          )
          .flatMap(
            mempool.sync(_, c.tipRef.fold(BigInt(0))(_.slot), Set.empty, c.tipRef.map(_.hash))
          )
          .void
      )
      seen <- SignallingRef.of[IO, Vector[ForgeEvent]](Vector.empty)
      stamped <- Ref.of[IO, Vector[(Instant, ForgeEvent)]](Vector.empty)
      // synchronised before the event is seen: a test that waits for it reads the pool caught up
      reported = (e: ForgeEvent) =>
        (e match
          case ForgeEvent.Adopted(_, _) => synced
          case _                        => IO.unit
        ) *> seen.update(_ :+ e)
      sink = new ForgeEvents[IO]:
        def emit(e: ForgeEvent) = reported(e)
        override def emitAt(at: Instant, e: ForgeEvent) =
          stamped.update(_ :+ (at -> e)) *> reported(e)
      // a test's Conway snapshots are the pool's, changed as it says
      pooled = ConwaySnapshots.ofPool[IO](
        mempool,
        None,
        IO.pure(
          MempoolEnv(
            rulesGlobals,
            geometry,
            xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
            xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
          )
        )
      )
      // `live` drives the real loop on the test clock from slot 5000; otherwise steps are manual.
      // horizon: a live loop over a chain left at genesis while the clock is thousands of slots on:
      // the era history at that tip would not translate the slot, so such tests lift the horizon
      wall = clock.getOrElse(
        if live then IO.realTimeInstant.map(_.plusSeconds(5000).plusMillis(offsetMillis))
        else IO.pure(Instant.EPOCH)
      )
      floor <- started match
        case Started.Before   => StartFloor.read(wall.map(beforeOnset(praos.geometry, _)))
        case Started.Now      => StartFloor.read(wall)
        case Started.At(read) => IO.pure(read)
      forger <- Forger.create[IO, MirrorState](
        praos,
        rulesGlobals,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
        protocolVersion,
        p.creds,
        follower,
        mempool,
        headerRules.getOrElse(NodeHeaderRules[MirrorState](reaching, rulesGlobals)),
        sink,
        floor,
        forecastWindow = Some(forecastWindow),
        now = Some(wall),
        sleep = if live then None else Some(_ => IO.unit),
        horizon = known
          .map(k => (_: VolatileChain[MirrorState], slot: BigInt) => k(slot))
          .orElse(Option.when(unbounded)((_, _) => true)),
        source = source,
        enabled = enabled,
        chains = Option.unless(committedChain)(ref),
        pause = pause,
        conwaySnapshots = conwaySnapshots.map(_(pooled)),
        preparedForging = preparedForging,
        evaluated = evaluated
      )
    yield new Harness(follower, forger, ref, mempool, seen, raws, stamped)

  /** A millisecond before the onset of the slot `geometry` puts `at` in. */
  def beforeOnset(geometry: xyz.kd5ujc.scarab.ledger.EpochGeometry, at: Instant): Instant =
    geometry.slotStart(geometry.slotAt(at)).minusMillis(1)

  def withHandle[A](f: Handle[IO, NodeError] ?=> IO[A]): IO[A] =
    Handle.allow[NodeError](f).rescue(e => IO.raiseError(new RuntimeException(e.message)))

  /** The update of `keys` to KES `period`, at the period's first slot, admitted there. */
  def toPeriod(keys: HotKeys[IO], period: BigInt)(using
      Raise[IO, xyz.kd5ujc.scarab.node.Fatal]
  ): IO[Option[Either[NotAdmitted, HotKeys.KesUpdate]]] =
    keys.update(period * slotsPerKes, Admitted.at(period * slotsPerKes))

  /** The credentials in use as the key's lock lends them; fails while forging is disabled. */
  def currentHot(keys: HotKeys[IO]): IO[HotKeys.Signer] =
    Forger
      .scoped(keys.locked(IO.pure))
      .flatMap(
        _.fold(
          fatal => IO.raiseError(new AssertionError(fatal.message)),
          _.fold(IO.raiseError(new AssertionError("forging is disabled")))(IO.pure)
        )
      )

  def forgedIn(h: Harness): IO[Vector[ForgeEvent.Forged]] =
    h.seen.map(_.collect { case f: ForgeEvent.Forged => f })

  /** The loop's traces among the events, in order. */
  def tracesIn(h: Harness): IO[Vector[ForgeTrace]] =
    h.seen.map(_.collect { case ForgeEvent.Loop(t) => t })

  /** The slot of each line that ends a slot, in the order published: one per slot the forger
    * handled, led or not (a slot not led logs `startLeadershipCheck` and the line that ends it,
    * #1742).
    */
  def endedIn(events: Vector[ForgeEvent]): Vector[BigInt] =
    events.collect {
      case ForgeEvent.Loop(t: ForgeTrace.NodeNotLeader)         => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.SlotIsImmutable)       => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.BlockFromFuture)       => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.NoLedgerView)          => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.ForgeStateUpdateError) => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.NodeCannotForge)       => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.AdoptedBlock)          => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.DidntAdoptBlock)       => t.slot
      case ForgeEvent.Loop(t: ForgeTrace.ForgedInvalidBlock)    => t.slot
      case ForgeEvent.Failed(slot, _)                           => slot
      case ForgeEvent.Defect(slot, _, _)                        => slot
      case ForgeEvent.StartSlotSkipped(slot, _, _)              => slot
    }

  /** The names of the loop's traces of `slot`, in order: the constructors of `TraceForgeEvent`. */
  def namesIn(h: Harness, slot: BigInt): IO[Vector[String]] =
    tracesIn(h).map(_.filter(_.slot == slot).map(_.productPrefix))
