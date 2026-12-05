// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.ledger.TestGeometry
import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.{Queue, Random}
import cats.effect.testkit.TestControl
import cats.mtl.{Raise, Stateful}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.{EvalFailure, ExUnits}
import xyz.kd5ujc.scarab.ledger.{LedgerFailure, Redeemer, ScriptLocation}
import xyz.kd5ujc.scarab.consensus.BlockNoVerdict
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, BlockRules, FollowerEvent, VolatileChain}
import xyz.kd5ujc.scarab.ledger.{
  AlonzoBlockDefect,
  ShelleyBlockDefect,
  BlockFailure,
  BlockPoolProblem,
  BlockRule,
  ChainError,
  ConwayBlockDefect,
  GovActionId,
  LedgerDefect,
  TxDefect,
  TxIn,
  EpochGeometry,
  Header,
  HeaderError,
  HeaderStructureProblem,
  PeerError,
  ProviderDefect,
  StorageError,
  ValidationError,
  VerificationDefect
}
import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import xyz.kd5ujc.scarab.ledger.byron.ByronSig
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  GovStateParams,
  GovStateReadError,
  Mismatch,
  PParamsError,
  ProposalsReadError,
  ShelleyGovStateReadError,
  StoredGovError
}
import xyz.kd5ujc.scarab.ledger.era.Relation.{RelEQ, RelLTEQ}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraBlockRun,
  AlonzoBbodyPredFailure,
  AlonzoBlockRun,
  AlonzoRuleDefect,
  BabbageBlockRun,
  BbodyPredFailure,
  ConwayBbodyPredFailure,
  ConwayBlockRun,
  ConwayRuleDefect,
  GovDefect,
  MaryBlockRun,
  ShelleyBbodyPredFailure,
  ShelleyBlockRun,
  ShelleyRuleDefect,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Alonzo, Babbage, Conway, Mary, Shelley}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, ReferenceBuildNotYet, StateLayout}
import cats.data.NonEmptyChain
import xyz.kd5ujc.scarab.ledger.rules.TickFailure
import xyz.kd5ujc.scarab.ledger.state.VocabError
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.network.selection.FailureClass
import xyz.kd5ujc.scarab.storage.ChainPersistence
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import scala.concurrent.duration.*

/** How a session of the follower ends, whatever goes wrong in it (issue 154): every failure is one
  * of the cases of [[SessionEnd]], the policy gives it a [[Disposition]], and nothing is an
  * exception that the session's fiber dies of. The failures before the new tip is published (the
  * rules refuse a block, the storage fails), during its publication (what follows the new chain's
  * publication fails) and an exception that is not ours.
  */
class SessionFailureSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private given Assertions[IO] = Assertions.noop[IO]
  override def munitIOTimeout: FiniteDuration = 30.seconds

  private val geometry =
    EpochGeometry(
      java.time.Instant.EPOCH,
      1000,
      epochLength = TestGeometry.slots(100),
      securityParam = TestGeometry.k(5),
      activeSlotsCoeff = TestGeometry.f("0.5")
    )
  private val tip = ChainSync.Tip.Origin
  private lazy val forged: ForgedChain =
    ForgedChain.forge(0 until 30, epoch = 0).unsafeRunSync()(using munitIORuntime)
  private lazy val headers: Vector[Header] = forged.headers.take(5)
  private lazy val bodies: Map[Bytes, Bytes] =
    forged.headers.map(_.hash).zip(forged.raws).toMap

  /** What a session left behind. */
  private final case class Result(
      end: SessionEnd,
      chain: VolatileChain[BigInt],
      stored: Vector[BlockRef],
      events: Vector[FollowerEvent] = Vector.empty,
      invalid: Set[Bytes] = Set.empty,
      fatal: Option[Fatal] = None
  )

  /** Run a session of the follower over a peer that announces `headers` in turn and then waits.
    * `refuse` is the header the rules reject, `breakStorage` the number of the block whose
    * persistence fails, `explode` the number of the block whose rules throw (`throwEagerly`: while
    * they build their effect), `throwTip` the number of the block whose announcement throws, after
    * its publication, `fetchThrows` the number of the block whose fetch throws, `unverifiable` the
    * number of the block on which a crypto provider fails and the failure the rules report for it.
    */
  private def session(
      script: List[Either[PeerError, SyncEvent]] =
        headers.toList.map(h => Right(SyncEvent.RollForward(h, tip))),
      refuse: Option[Int] = None,
      breakStorage: Option[Int] = None,
      explode: Option[Int] = None,
      throwEagerly: Option[Int] = None,
      throwTip: Option[Int] = None,
      fetchThrows: Option[Int] = None,
      unavailable: Option[Int] = None,
      held: Option[Int] = None,
      unverifiable: Option[(Int, BlockFailure)] = None,
      outOfRange: Option[Int] = None,
      govRecord: Option[Int] = None,
      closureMissing: Option[Int] = None,
      dijkstra: Option[(Int, xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect)] = None,
      conway: Option[(Int, Either[ChainError, BlockFailure])] = None
  ): IO[Result] =
    NodeScope.resource.use { node =>
      for
        ref <- Ref.of[IO, VolatileChain[BigInt]](
          VolatileChain.genesis(geometry.k.toInt, -1)
        )
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(ref)
        stored <- Ref.of[IO, Vector[BlockRef]](Vector.empty)
        emitted <- Ref.of[IO, Vector[FollowerEvent]](Vector.empty)
        persistence = new ChainPersistence[IO, BigInt]:
          def published = IO.unit
          def extended(
              block: BlockRef,
              raw: Bytes,
              immutable: Vector[BlockRef],
              anchor: Anchor[BigInt]
          )(using
              Raise[IO, xyz.kd5ujc.scarab.ledger.StorageError],
              Raise[IO, xyz.kd5ujc.scarab.ledger.ChainError]
          ) =
            if breakStorage.contains(block.blockNo.toInt) then
              Raise[IO, StorageError].raise[StorageError, Unit](
                StorageError.Io("volatile", new java.io.IOException("disk full"))
              )
            else stored.update(_ :+ block)
          def rolledBack(to: ChainSync.Point)(using
              Raise[IO, xyz.kd5ujc.scarab.ledger.StorageError],
              Raise[IO, xyz.kd5ujc.scarab.ledger.ChainError]
          ) = IO.unit
        rules: BlockRules[IO, BigInt] = BlockRules.from { (_, header, _) =>
          if explode.contains(header.blockNo.toInt) then
            IO.raiseError(new IllegalStateException("a bug in the rules"))
          // a bug that throws while the rules build their effect, before any `IO` runs
          else if throwEagerly.contains(header.blockNo.toInt) then
            throw new IllegalStateException("a bug building the rules' effect")
          else if unavailable.contains(header.blockNo.toInt) then
            Raise[IO, ValidationError].raise[ValidationError, BigInt](
              ValidationError(
                header.point,
                BlockFailure.Tx(
                  LedgerFailure.Unavailable(
                    Bytes.empty,
                    ScriptLocation.Phase2(Redeemer(0, 0, Bytes.empty, ExUnits.zero)),
                    EvalFailure
                      .Unsupported(
                        xyz.kd5ujc.scarab.plutus.BackendFailure.Uplc(
                          xyz.kd5ujc.scarab.uplc.ledger.Unavailability.NoDenotation(
                            xyz.kd5ujc.scarab.uplc.SemanticsVariant.E,
                            Set(xyz.kd5ujc.scarab.uplc.DefaultFun.VerifyEd25519Signature)
                          )
                        )
                      )
                  )
                )
              )
            )
          else if unverifiable.exists(_._1 == header.blockNo.toInt) then
            Raise[IO, ValidationError].raise[ValidationError, BigInt](
              ValidationError(header.point, unverifiable.fold(BlockFailure.HeaderDiffers)(_._2))
            )
          else if dijkstra.exists(_._1 == header.blockNo.toInt) then
            dijkstra.fold(IO.pure(header.blockNo))((_, defect) =>
              Raise[IO, ChainError]
                .raise[ChainError, BigInt](ChainError.DijkstraBlock(header.slot, defect))
            )
          // what a Conway block's era run came to, raised as the node's rules raise it
          else if conway.exists(_._1 == header.blockNo.toInt) then
            conway.fold(IO.pure(header.blockNo))((_, outcome) =>
              MirrorRules.raised[IO, BigInt](header, outcome)
            )
          else if closureMissing.contains(header.blockNo.toInt) then
            Raise[IO, ChainError].raise[ChainError, BigInt](missingClosure(header.slot))
          else if outOfRange.contains(header.blockNo.toInt) then
            Raise[IO, ChainError].raise[ChainError, BigInt](
              ChainError.StateOutOfRange(header.slot, pot)
            )
          else if govRecord.contains(header.blockNo.toInt) then
            Raise[IO, ChainError].raise[ChainError, BigInt](
              ChainError.GovRecord(header.slot, unreadRecord)
            )
          else if held.contains(header.blockNo.toInt) then
            Raise[IO, ValidationError].raise[ValidationError, BigInt](
              ValidationError(header.point, BlockFailure.Tx(heldFailure))
            )
          else if refuse.contains(header.blockNo.toInt) then
            Raise[IO, ValidationError].raise[ValidationError, BigInt](
              ValidationError(header.point, BlockFailure.HeaderDiffers)
            )
          else IO.pure(header.blockNo)
        }
        // announcing a block follows its publication: a bug there is one after the commit
        announced = (event: FollowerEvent) =>
          emitted.update(_ :+ event) *> (event match
            case FollowerEvent.Extended(ref, _, _, _) if throwTip.contains(ref.blockNo.toInt) =>
              IO.raiseError(new IllegalStateException("a bug after the commit"))
            case _ => IO.unit)
        follower <- Follower.create[IO, BigInt](
          rules,
          announced(_),
          geometry,
          persistence = Some(persistence)
        )
        pool <- WorkerTesting.pool(follower)
        queue <- Queue.unbounded[IO, Either[PeerError, SyncEvent]]
        _ <- script.traverse_(queue.offer)
        done <- Deferred[IO, Unit]
        peer = new WorkerTesting.Scripted[IO]:
          def intersect(candidates: Vector[ChainSync.Point])(using Raise[IO, PeerError]) =
            IO.pure(candidates.headOption)
          def next(using raise: Raise[IO, PeerError]) = queue.tryTake.flatMap {
            case Some(Right(event)) => IO.pure(event)
            case Some(Left(error))  => raise.raise[PeerError, SyncEvent](error)
            case None               => done.complete(()) *> IO.never[SyncEvent]
          }
          def fetch(header: Header)(using Raise[IO, PeerError]) =
            if fetchThrows.contains(header.blockNo.toInt) then
              IO.raiseError(new IllegalStateException("a bug in the client"))
            else IO.pure(bodies(header.hash))
        stopped <- Ref.of[IO, Option[Fatal]](None)
        // the session as the governor runs it, in its own scope, ending with a value; still
        // running once the worker decided every delivered block, or the node told to stop
        end <- SessionEnd
          .scoped(node) { (_, _) ?=>
            WorkerTesting
              .run(follower, pool, peer, done.get)
              .flatMap(stopped.set)
              .as(SessionEnd.Stopped(false))
          }
          .timeout(20.seconds)
        fatal <- stopped.get
        chain <- ref.get
        left <- (stored.get, emitted.get, pool.invalidBlocks.snapshot).mapN((s, e, invalid) =>
          Result(end, chain, s, e, invalid.entries.keySet, fatal)
        )
      yield left
    }

  /** A block with no verdict: the evaluator threw on its scripts (a defect the block triggers). */
  private val heldFailure: LedgerFailure.Unavailable = LedgerFailure.Unavailable(
    Bytes.empty,
    ScriptLocation.Phase2(Redeemer(0, 0, Bytes.empty, ExUnits.zero)),
    EvalFailure.Unsupported(
      xyz.kd5ujc.scarab.plutus.BackendFailure.Defect(new NullPointerException("in the evaluator"))
    )
  )

  /** A pot that left the range of its type. */
  private val pot: VocabError = VocabError.OutOfRange(VocabError.Kind.CompactCoin, BigInt(1) << 64)

  /** A Conway governance record the translation into Dijkstra cannot read into the era's: a
    * withdrawal's credential of another length than a stake credential's.
    */
  private val unreadRecord: StoredGovError =
    StoredGovError.Read(
      GovStateReadError.Withdrawal(VocabError.WrongHashLength(VocabError.Kind.KeyHash, 28, 27))
    )

  private def blockNos(blocks: Vector[BlockRef]) = blocks.map(_.blockNo.toInt)

  /** No verdict on block `at` (issue 567): the block is withheld, neither adopted nor recorded as
    * invalid, nobody is blamed, the session goes on (the harness ends it by its timeout), and the
    * cause is reported; `cause` checks it.
    */
  private def withheld(left: Result, at: Int)(cause: PartialFunction[BlockNoVerdict, Unit]): Unit =
    assertEquals(left.end, SessionEnd.Stopped(false))
    assertEquals(left.invalid, Set.empty[Bytes])
    assertEquals(left.chain.tip, headers(at - 1).point)
    assertEquals(blockNos(left.stored), (0 until at).toVector)
    val reported = left.events.collect {
      case FollowerEvent.NoVerdict(point, c, _, _) if point == headers(at).point => c
    }
    assert(reported.nonEmpty, s"no NoVerdict for block $at in ${left.events}")
    reported.foreach(c => assert(cause.isDefinedAt(c), s"unexpected cause $c"))

  test("control: the peer announces five blocks and waits: all are stored and published") {
    session().map { left =>
      assertEquals(left.end, SessionEnd.Stopped(false))
      assertEquals(left.chain.tip, headers.last.point)
      assertEquals(blockNos(left.stored), Vector(0, 1, 2, 3, 4))
    }
  }

  // the worker refuses the block; the session whose candidate holds it ends with it
  // (`invalidBlockRejector`, consensus 82ecba329 ChainSync/Client.hs:2082–2156)
  test(
    "before the tip: the rules refuse a block: a rejection, the chain stays at the block before"
  ) {
    session(refuse = Some(2)).map { left =>
      left.end match
        case SessionEnd.Failed(PeerError.InvalidBlock(e)) =>
          assertEquals(e.point, headers(2).point)
        case other => fail(s"unexpected $other")
      assertEquals(left.chain.tip, headers(1).point)
      assertEquals(blockNos(left.stored), Vector(0, 1))
      // the peer sent invalid data: forgotten, as for a broken header
      assertEquals(FailurePolicy.disposition(left.end), Disposition.Forget)
    }
  }

  test("before the tip: the storage fails: the node stops, the tip is not published") {
    session(breakStorage = Some(2)).map { left =>
      // the worker tells the node to stop; the session is not the one that ends
      left.fatal match
        case Some(Fatal.Storage(StorageError.Io("volatile", _))) => ()
        case other                                               => fail(s"unexpected $other")
      assertEquals(left.end, SessionEnd.Stopped(false))
      // the block that could not be stored is not on the published chain
      assertEquals(left.chain.tip, headers(1).point)
      assertEquals(blockNos(left.stored), Vector(0, 1))
    }
  }

  // issue 567: the rules' exception is no verdict on the block, not a stop of the node
  test("an exception of the rules withholds the block: no verdict, no blame, the node goes on") {
    session(explode = Some(1)).map { left =>
      withheld(left, 1) { case BlockNoVerdict.Defect(cause) =>
        assertEquals(cause.getMessage, "a bug in the rules")
      }
    }
  }

  test("rules that throw while they build their effect withhold the block too") {
    session(throwEagerly = Some(1)).map { left =>
      withheld(left, 1) { case BlockNoVerdict.Defect(cause) =>
        assertEquals(cause.getMessage, "a bug building the rules' effect")
      }
    }
  }

  /** The end of a session that an exception of its own work ended: the connection, uncharged. */
  private def connectionDefect(left: Result, message: String): Unit =
    left.end match
      case SessionEnd.Failed(error @ PeerError.ConnectionDefect(cause)) =>
        assertEquals(cause.getMessage, message)
        assertEquals(FailurePolicy.classify(error), FailureClass.NotThePeers)
      case other => fail(s"unexpected $other")
    assertEquals(FailurePolicy.disposition(left.end), Disposition.Backoff)

  test("an exception of the session's own work ends its connection, uncharged; the node goes on") {
    session(fetchThrows = Some(2)).map { left =>
      connectionDefect(left, "a bug in the client")
      assertEquals(left.chain.tip, headers(1).point)
      assert(left.invalid.isEmpty)
    }
  }

  private def committedAfterException: IO[Unit] =
    session(throwTip = Some(2)).map { left =>
      left.fatal match
        case Some(Fatal.Defect(cause)) => assertEquals(cause.getMessage, "a bug after the commit")
        case other                     => fail(s"unexpected $other")
      assertEquals(left.end, SessionEnd.Stopped(false))
      assertEquals(left.chain.tip, headers(2).point)
      assertEquals(blockNos(left.stored), Vector(0, 1, 2))
    }

  test("an exception after the commit stops the node: the chain is published and stored") {
    committedAfterException
  }

  // This checks scheduling; the plain-runtime test above also observes uncaught failures.
  test("generated worker schedules retain the fatal report while settlement ends") {
    Random.scalaUtilRandom[IO].flatMap { random =>
      random.nextLong
        .flatMap { number =>
          val seed = java.util.Base64.getEncoder.encodeToString(
            number.toString.getBytes(java.nio.charset.StandardCharsets.UTF_8)
          )
          TestControl
            .executeEmbed(committedAfterException, seed = Some(seed))
            .adaptError { case failure => new AssertionError(s"schedule seed $seed", failure) }
        }
        .replicateA_(256)
    }
  }

  test("a peer that breaks the protocol is forgotten, one that is unreachable is tried again") {
    for
      broken <- session(script =
        List(
          Right(SyncEvent.RollForward(headers(0), tip)),
          Left(
            PeerError.Protocol(
              xyz.kd5ujc.scarab.protocol.ProtocolError.UnknownTagOrWrongExactOuterArity
            )
          )
        )
      )
      lost <- session(script =
        List(Left(PeerError.Unavailable(PeerError.Unavailability.SessionEnded)))
      )
    yield
      assertEquals(FailurePolicy.disposition(broken.end), Disposition.Forget)
      assertEquals(FailurePolicy.disposition(lost.end), Disposition.Backoff)
      assertEquals(broken.chain.tip, headers(0).point)
  }

  test("no intersection is the reference normal ChainSync result, not a failed connection") {
    session(script = List(Left(PeerError.NoIntersection))).map { result =>
      assertEquals(result.end, SessionEnd.NoMoreIntersection)
      assertEquals(FailurePolicy.disposition(result.end), Disposition.Settled)
      assertEquals(SessionEnd.peerError(result.end), None)
      assertEquals(SessionEnd.networkFailure(result.end), None)
    }
  }

  test("rollback before the intersection is a normal result with the native 180-second delay") {
    val point = ChainSync.Point.Origin
    session(script = List(Left(PeerError.RolledBackPastIntersection(point)))).map { result =>
      assertEquals(result.end, SessionEnd.RolledBackPastIntersection(point))
      assertEquals(FailurePolicy.disposition(result.end), Disposition.Settled)
      assertEquals(SessionEnd.returnDelay(result.end), Some(180.seconds))
      assertEquals(SessionEnd.networkFailure(result.end), None)
    }
  }

  // Issue 393: a crypto provider that fails on a block, whichever primitive it is, stops the node
  // (Fatal.Unverifiable), as the exception ends the reference's linked add-block thread: no invalid
  // record and no blame for the peer.
  private val boom = new IllegalStateException("provider broke")
  // Byron ledger signature cases: the failures the real Byron rules give when the provider fails on
  // a signature of the Byron ledger (issue 438): not a Byron refusal, so not recorded and not
  // blamed
  private val providerDefects: List[(String, BlockFailure, VerificationDefect.Site)] =
    List(
      (
        "Praos VRF",
        BlockFailure.Unverifiable(
          BlockRule.Praos,
          ProviderDefect.VrfVerifier(Vrf.Result.InternalFailure(boom))
        ),
        VerificationDefect.Site.Header
      ),
      (
        "TPraos VRF",
        BlockFailure.Unverifiable(
          BlockRule.TPraos,
          ProviderDefect.VrfVerifier(Vrf.Result.PrimitiveContractViolation(None))
        ),
        VerificationDefect.Site.Header
      ),
      (
        "KES",
        BlockFailure
          .Unverifiable(BlockRule.Praos, ProviderDefect.Kes(Sum6Kes.Failure.Defect(boom))),
        VerificationDefect.Site.Header
      ),
      (
        "certificate signature",
        BlockFailure.Unverifiable(
          BlockRule.TPraos,
          ProviderDefect.OpCertSignature(OperationalCertificate.Failure.Defect(boom))
        ),
        VerificationDefect.Site.Header
      ),
      (
        "Byron Ed25519",
        BlockFailure.Unverifiable(
          BlockRule.Byron,
          ProviderDefect.Ed25519(VerificationError.ImplementationFailure(boom))
        ),
        VerificationDefect.Site.Header
      ),
      (
        "Byron ledger transaction witness",
        ByronLedgerDefectKit.failure(ByronSig.SignTx),
        VerificationDefect.Site.Header
      ),
      (
        "Byron ledger update proposal",
        ByronLedgerDefectKit.failure(ByronSig.SignUpdateProposal),
        VerificationDefect.Site.Header
      ),
      (
        "Ed25519 witness",
        BlockFailure.Tx(
          LedgerFailure.Unverifiable(
            Bytes.fromArray(Array.fill(32)(3.toByte)),
            ProviderDefect.Ed25519(VerificationError.ImplementationFailure(boom))
          )
        ),
        VerificationDefect.Site.Witness(Bytes.fromArray(Array.fill(32)(3.toByte)))
      )
    )

  providerDefects.foreach { (name, failure, site) =>
    test(s"a $name provider defect withholds the block: no invalid record, no blame, no stop") {
      session(unverifiable = Some(2 -> failure)).map { left =>
        val defect = failure match
          case BlockFailure.Unverifiable(_, d)                   => d
          case BlockFailure.Tx(LedgerFailure.Unverifiable(_, d)) => d
          case other                                             => fail(s"unexpected $other")
        val held = VerificationDefect(headers(2).point, site, defect)
        withheld(left, 2) { case BlockNoVerdict.Verification(d) => assertEquals(d, held) }
      }
    }
  }

  test(
    "a provider defect on a header disconnects the peer, uncharged: recorded nowhere, again later"
  ) {
    val held = VerificationDefect(
      headers(2).point,
      VerificationDefect.Site.Header,
      ProviderDefect.VrfVerifier(Vrf.Result.InternalFailure(boom))
    )
    val script =
      headers.take(2).toList.map(h => Right(SyncEvent.RollForward(h, tip))) :+
        Left(PeerError.Unverifiable(held))
    session(script = script).map { left =>
      assertEquals(left.end, SessionEnd.Failed(PeerError.Unverifiable(held)))
      assertEquals(FailurePolicy.disposition(left.end), Disposition.Backoff)
      assertEquals(
        FailurePolicy.classify(PeerError.Unverifiable(held)),
        xyz.kd5ujc.scarab.network.selection.FailureClass.NotThePeers
      )
      assertEquals(left.invalid, Set.empty[Bytes])
    }
  }

  test("a provider defect on a stored block stops replay with exit 7, as a library failure") {
    val held = VerificationDefect(
      headers(2).point,
      VerificationDefect.Site.Header,
      ProviderDefect.Kes(Sum6Kes.Failure.Defect(boom))
    )
    val (_, code) = Main.startupFailure(held)
    assertEquals(code.code, 7)
  }

  test("a defect a block triggers withholds it: no invalid record, no blame, no stop") {
    session(held = Some(2)).map { left =>
      withheld(left, 2) { case BlockNoVerdict.Evaluation(point, failure) =>
        assertEquals(point, headers(2).point)
        assertEquals(failure, heldFailure)
      }
    }
  }

  // cardano-ledger f649f975 `compactCoinOrError` is an `error`; ouroboros-consensus 82ecba32
  // `Storage/ChainDB/Impl/Background.hs:107-109,142`: the block runner is a linked thread
  // the reference stops (#573); owner decision 2026-10-28: no verdict, the node goes on
  test(
    "a ledger state out of range withholds the block: no refusal, no record, no blame, no stop"
  ) {
    session(outOfRange = Some(2)).map { left =>
      withheld(left, 2) { case BlockNoVerdict.StateOutOfRange(fault) =>
        assertEquals(fault, ChainError.StateOutOfRange(headers(2).slot, pot))
      }
    }
  }

  test(
    "a quantity of the state out of range in the tick or a transaction rule is a stop; a number of the block is a refusal"
  ) {
    val header = headers(2)
    val fault = Some(ChainError.StateOutOfRange(header.slot, pot))
    assertEquals(
      MirrorRules.stateOutOfRange(header, BlockFailure.Tick(TickFailure.Vocab(pot))),
      fault
    )
    assertEquals(
      MirrorRules.stateOutOfRange(
        header,
        BlockFailure.Tx(LedgerFailure.StateOutOfRange(Bytes.empty, pot))
      ),
      fault
    )
    assertEquals(
      MirrorRules.stateOutOfRange(header, BlockFailure.Tick(TickFailure.Input(pot))),
      None
    )
    assertEquals(
      MirrorRules.stateOutOfRange(header, BlockFailure.Tx(LedgerFailure.Vocab(pot))),
      None
    )
    assertEquals(MirrorRules.stateOutOfRange(header, BlockFailure.HeaderDiffers), None)
  }

  // the reference translates its own record of the era before into Dijkstra's (cardano-ledger
  // 9df9f98c `Dijkstra/Translation.hs:70-80`): a node's record that does not read into it is the
  // node's state, no fault of the block, so it is no verdict, as a state out of range is
  test("a governance record that does not read into Dijkstra's state is a stop: no refusal") {
    val header = headers(2)
    assertEquals(
      MirrorRules.stateOutOfRange(header, BlockFailure.Tick(TickFailure.GovRecord(unreadRecord))),
      Some(ChainError.GovRecord(header.slot, unreadRecord))
    )
  }

  test(
    "a governance record that does not read into Dijkstra's state withholds the block: no record, no blame, no stop"
  ) {
    session(govRecord = Some(2)).map { left =>
      withheld(left, 2) { case BlockNoVerdict.StateOutOfRange(fault) =>
        assertEquals(fault, ChainError.GovRecord(headers(2).slot, unreadRecord))
      }
    }
  }

  // the per-epoch transition counter of the consensus state is a Word32 whose `succ` throws at
  // maxBound in the reference: the node stops, the block is not refused (owner decision on #483)
  test(
    "the transition counter past Word32 is a stop; another state the mirror cannot hold is not"
  ) {
    val header = headers(2)
    assertEquals(
      MirrorRules.stateOutOfRange(
        header,
        BlockFailure.Mirror(
          xyz.kd5ujc.scarab.consensus.state.StateMirrorError.TransitionCounterOverflow
        )
      ),
      Some(
        ChainError.StateOutOfRange(
          header.slot,
          xyz.kd5ujc.scarab.ledger.state.VocabError
            .OutOfRange(xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.Word32, BigInt(1) << 32)
        )
      )
    )
    assertEquals(
      MirrorRules.stateOutOfRange(
        header,
        BlockFailure.Mirror(
          xyz.kd5ujc.scarab.consensus.state.StateMirrorError.ExtrasMismatch(
            xyz.kd5ujc.scarab.protocol.Era.Conway
          )
        )
      ),
      None
    )
  }

  // the Byron to Shelley hand-over of the header forecast met the state out of range: the header
  // pipeline ends the session with it, and the node stops without blaming the peer
  private def missingClosure(slot: BigInt): ChainError =
    ChainError.DijkstraBlock(
      slot,
      xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect.Closure(
        xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect
          .Missing(xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(7))))
      )
    )

  test("a certified closure missing from the store stops the node: no invalid record, no blame") {
    session(closureMissing = Some(2)).map { left =>
      val fault = missingClosure(headers(2).slot)
      left.fatal match
        case Some(Fatal.Internal(`fault`)) => ()
        case other                         => fail(s"unexpected $other")
      assertEquals(SessionEnd.peerError(left.end), None)
      assertEquals(left.invalid, Set.empty[Bytes])
      assertEquals(blockNos(left.stored), Vector(0, 1))
    }
  }

  // the node's two readings of the same witness bytes disagree: its own decoders' defect
  test("the node's readings of a block that disagree withhold it: no record, no blame, no stop") {
    Vector(
      xyz.kd5ujc.scarab.ledger.era.EraTxError.ScriptsReadAgain,
      xyz.kd5ujc.scarab.ledger.era.EraTxError.WitnessDataReadAgain
    ).traverse_ { disagreement =>
      session(dijkstra =
        Some(2 -> xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect.Projection(disagreement))
      ).map { left =>
        assertEquals(left.fatal, None)
        withheld(left, 2) { case BlockNoVerdict.Projection(cause) =>
          assertEquals(cause, disagreement)
        }
      }
    }
  }

  test("a state out of range in the header forecast stops the node: no invalid record, no blame") {
    val header = headers(2)
    val forecast = PeerError.InvalidHeader(
      header.point,
      HeaderError.Structure(
        HeaderStructureProblem.Transition(BlockFailure.Tick(TickFailure.Vocab(pot)))
      )
    )
    val script = headers.take(2).toList.map(h => Right(SyncEvent.RollForward(h, tip))) :+
      Left(forecast)
    session(script).map { left =>
      val fault = ChainError.StateOutOfRange(header.slot, pot)
      assertEquals(left.end, SessionEnd.Internal(fault))
      assertEquals(
        FailurePolicy.disposition(left.end),
        Disposition.StopNode(Fatal.Internal(fault))
      )
      assertEquals(SessionEnd.peerError(left.end), None)
      assertEquals(left.invalid, Set.empty[Bytes])
      assertEquals(blockNos(left.stored), Vector(0, 1))
    }
  }

  test(
    "a number of the block that is out of range in the header forecast stays an invalid header"
  ) {
    val refused = PeerError.InvalidHeader(
      headers(2).point,
      HeaderError.Structure(
        HeaderStructureProblem.Transition(BlockFailure.Tick(TickFailure.Input(pot)))
      )
    )
    assertEquals(SessionEnd.of(refused), SessionEnd.Failed(refused))
  }

  // ---- Conway blocks on the era rules (#85): what each outcome of the era run comes to

  /** A refusal of block `at` with `failure`: the peer that served it forgotten as for any invalid
    * block, the chain at the block before.
    */
  private def refusedWith(left: Result, at: Int, failure: BlockFailure): Unit =
    left.end match
      case SessionEnd.Failed(PeerError.InvalidBlock(e)) =>
        assertEquals(e.point, headers(at).point)
        assertEquals(e.failure, failure)
      case other => fail(s"unexpected $other")
    assertEquals(left.chain.tip, headers(at - 1).point)
    assertEquals(blockNos(left.stored), (0 until at).toVector)
    assertEquals(FailurePolicy.disposition(left.end), Disposition.Forget)

  private def conwayDefect(defect: ConwayRuleDefect): Either[ChainError, BlockFailure] =
    MirrorRules.conwayDefect(headers(2).slot, defect)

  private val refusedFailures: NonEmptyChain[BbodyPredFailure[Conway]] =
    NonEmptyChain.one(
      ConwayBbodyPredFailure.BodyRefScriptsSizeTooBig[Conway](Mismatch[RelLTEQ, Long](10L, 5L))
    )

  private val unverifiableWitness = LedgerFailure.Unverifiable(
    Bytes.fromArray(Array.fill(32)(3.toByte)),
    ProviderDefect.Ed25519(VerificationError.ImplementationFailure(boom))
  )

  test("Conway's era rules refuse a block: a refusal of every failure, the peer forgotten") {
    val refusal = ConwayBlockRun.Refusal.Failed(refusedFailures)
    session(conway = Some(2 -> Right(BlockFailure.ConwayBbody(refusal)))).map(
      refusedWith(_, 2, BlockFailure.ConwayBbody(refusal))
    )
  }

  // owner decision 2026-11-23 on #85: the established refusal wins over a later defect of ours,
  // whatever that defect is; the defect is in the refusal's reason
  Vector[(String, ConwayRuleDefect)](
    "a script with no verdict" -> ConwayRuleDefect.ScriptUnavailable(heldFailure),
    "a verifier's failure" -> ConwayRuleDefect.Ledger(unverifiableWitness),
    "a state out of range" -> ConwayRuleDefect.Ledger(
      LedgerFailure.StateOutOfRange(Bytes.empty, pot)
    ),
    "an output out of the state's vocabulary" ->
      ConwayRuleDefect.UtxoState(UtxoStateDefect.Vocab(pot)),
    "too many proposals" -> ConwayRuleDefect.Gov(GovDefect.ProposalIndexOverflow(65536))
  ).foreach { (name, defect) =>
    test(s"failures recorded before $name refuse the Conway block, the peer forgotten") {
      val failure =
        BlockFailure.ConwayBbody(ConwayBlockRun.Refusal.Stopped(refusedFailures, defect))
      assertEquals(ValidationError(headers(2).point, failure).unverifiable, None)
      assertEquals(MirrorRules.stateOutOfRange(headers(2), failure), None)
      assert(failure.reason.contains(defect.toString), failure.reason)
      session(conway = Some(2 -> Right(failure))).map(refusedWith(_, 2, failure))
    }
  }

  // the five defects of a transaction the flat rules refuse a block for stay a refusal on the
  // era rules: the switch reclassifies nothing (#85)
  Vector[LedgerDefect](
    LedgerFailure.Vocab(pot),
    LedgerFailure.Undecodable(Bytes.empty, TxDefect.PlutusFieldsBeforeAlonzo),
    LedgerFailure.LayoutNotYet(ReferenceBuildNotYet.Layout(ReferenceBuild.Release11_2)),
    LedgerFailure.PoolParamsLayout(Bytes.empty, StateLayout.Leios, StateLayout.Node11_1),
    LedgerFailure.NativeScriptUnread(Bytes.empty, Bytes.empty)
  ).foreach { defect =>
    test(
      s"Conway's era rules' ${defect.getClass.getSimpleName} refuses the block, as the flat rules do"
    ) {
      val outcome = conwayDefect(ConwayRuleDefect.Ledger(defect))
      assertEquals(outcome, Right(BlockFailure.Tx(defect)))
      session(conway = Some(2 -> outcome)).map(refusedWith(_, 2, BlockFailure.Tx(defect)))
    }
  }

  test("a Conway script named with no verdict withholds the block, as on the flat rules") {
    Vector(ConwayRuleDefect.ScriptUnavailable(heldFailure), ConwayRuleDefect.Ledger(heldFailure))
      .traverse_ { defect =>
        session(conway = Some(2 -> conwayDefect(defect))).map { left =>
          withheld(left, 2) { case BlockNoVerdict.Evaluation(point, failure) =>
            assertEquals(point, headers(2).point)
            assertEquals(failure, heldFailure)
          }
        }
      }
  }

  test("a Dijkstra script named with no verdict withholds the block, as on the other eras (#85)") {
    // a sub-transaction's script, by the batch's id, the sub-transaction's and its redeemer (a
    // guard's, tag 6), as Dijkstra's block run names it
    val named = LedgerFailure.Unavailable(
      Bytes(Vector.fill(32)(1.toByte)),
      ScriptLocation.SubPhase2(
        Bytes(Vector.fill(32)(2.toByte)),
        Redeemer(6, 0, Bytes.empty, ExUnits.zero)
      ),
      heldFailure.reason
    )
    val outcome = MirrorDijkstra.ruleDefect(
      headers(2).slot,
      xyz.kd5ujc.scarab.ledger.era.rules.DijkstraRuleDefect.Ledger(named)
    )
    assertEquals(outcome, Right(BlockFailure.Tx(named)))
    session(conway = Some(2 -> outcome)).map { left =>
      withheld(left, 2) { case BlockNoVerdict.Evaluation(point, failure) =>
        assertEquals(point, headers(2).point)
        assertEquals(failure, named)
      }
    }
  }

  test("a verifier's failure on a Conway block withholds it, as on the flat rules") {
    session(conway = Some(2 -> conwayDefect(ConwayRuleDefect.Ledger(unverifiableWitness)))).map {
      left =>
        withheld(left, 2) { case BlockNoVerdict.Verification(d) =>
          assertEquals(d.site, VerificationDefect.Site.Witness(unverifiableWitness.txId))
        }
    }
  }

  test("a quantity of the state out of range on Conway's era rules withholds the block") {
    Vector(
      ConwayRuleDefect.Ledger(LedgerFailure.StateOutOfRange(Bytes.empty, pot)),
      ConwayRuleDefect.UtxoState(UtxoStateDefect.Vocab(pot)),
      ConwayRuleDefect.Gov(GovDefect.Vocab(pot))
    ).traverse_ { defect =>
      session(conway = Some(2 -> conwayDefect(defect))).map { left =>
        withheld(left, 2) { case BlockNoVerdict.StateOutOfRange(fault) =>
          assertEquals(fault, ChainError.StateOutOfRange(headers(2).slot, pot))
        }
      }
    }
  }

  test("a state or a store of the node's own on Conway's era rules withholds the block, no stop") {
    val id = GovActionId(Bytes.fromArray(Array.fill(32)(5.toByte)), 0)
    Vector[(ConwayRuleDefect, ConwayBlockDefect)](
      ConwayRuleDefect.UtxoState(
        UtxoStateDefect.StoredOutput(TxIn(Bytes.empty, 0), EraTxError.OtherLevel)
      ) -> ConwayBlockDefect.UtxoState(
        UtxoStateDefect.StoredOutput(TxIn(Bytes.empty, 0), EraTxError.OtherLevel)
      ),
      ConwayRuleDefect.Gov(GovDefect.ProposalIndexOverflow(65536)) ->
        ConwayBlockDefect.Gov(GovDefect.ProposalIndexOverflow(65536)),
      ConwayRuleDefect.ProposalsRead(ProposalsReadError.Unattached(id)) ->
        ConwayBlockDefect.ProposalsRead(ProposalsReadError.Unattached(id))
    ).traverse_ { (defect, held) =>
      val outcome = conwayDefect(defect)
      assertEquals(outcome, Left(ChainError.ConwayBlock(headers(2).slot, held)))
      session(conway = Some(2 -> outcome)).map { left =>
        assertEquals(left.fatal, None)
        withheld(left, 2) { case BlockNoVerdict.ConwayRules(cause) => assertEquals(cause, held) }
      }
    }
  }

  test("the node's readings of a Conway block that disagree withhold it, no stop") {
    val outcome = Left(
      ChainError.ConwayBlock(
        headers(2).slot,
        ConwayBlockDefect.Projection(EraTxError.ScriptsReadAgain)
      )
    )
    session(conway = Some(2 -> outcome)).map { left =>
      assertEquals(left.fatal, None)
      withheld(left, 2) { case BlockNoVerdict.Projection(cause) =>
        assertEquals(cause, EraTxError.ScriptsReadAgain)
      }
    }
  }

  // ---- Alonzo's and Babbage's era rules (#85, stage 4's switch), routed as Conway's -----------

  private def alonzoDefect(era: Era, defect: AlonzoRuleDefect): Either[ChainError, BlockFailure] =
    MirrorRules.alonzoDefect(headers(2).slot, era, defect)

  private val alonzoFailures: NonEmptyChain[AlonzoBbodyPredFailure[Alonzo]] =
    NonEmptyChain.one(
      AlonzoBbodyPredFailure.TooManyExUnits[Alonzo](
        Mismatch[RelLTEQ, ExUnits](ExUnits(10, 10), ExUnits(5, 5))
      )
    )

  private val babbageFailures: NonEmptyChain[AlonzoBbodyPredFailure[Babbage]] =
    NonEmptyChain.one(
      AlonzoBbodyPredFailure.TooManyExUnits[Babbage](
        Mismatch[RelLTEQ, ExUnits](ExUnits(10, 10), ExUnits(5, 5))
      )
    )

  test("Alonzo's and Babbage's era rules refuse a block: every failure, the peer forgotten") {
    Vector(
      BlockFailure.AlonzoBbody(AlonzoBlockRun.Refusal.Failed(alonzoFailures)),
      BlockFailure.BabbageBbody(BabbageBlockRun.Refusal.Failed(babbageFailures))
    ).traverse_(failure =>
      session(conway = Some(2 -> Right(failure))).map(refusedWith(_, 2, failure))
    )
  }

  // owner decision 2026-11-30 on #85: Alonzo and Babbage blocks are refused on every failure the
  // era run records, as Conway's, the established refusal winning over a later defect of ours
  Vector[(String, AlonzoRuleDefect)](
    "a script with no verdict" -> AlonzoRuleDefect.ScriptUnavailable(heldFailure),
    "a verifier's failure" -> AlonzoRuleDefect.Ledger(unverifiableWitness),
    "a governance record the era does not read" -> AlonzoRuleDefect.GovStateRead(
      ShelleyGovStateReadError.Parameters(GovStateParams.Current, PParamsError.UnknownKey(99))
    )
  ).foreach { (name, defect) =>
    test(s"failures recorded before $name refuse the Alonzo and the Babbage block") {
      Vector(
        BlockFailure.AlonzoBbody(AlonzoBlockRun.Refusal.Stopped(alonzoFailures, defect)),
        BlockFailure.BabbageBbody(BabbageBlockRun.Refusal.Stopped(babbageFailures, defect))
      ).traverse_[IO, Unit] { failure =>
        assertEquals(ValidationError(headers(2).point, failure).unverifiable, None)
        assertEquals(MirrorRules.stateOutOfRange(headers(2), failure), None)
        assert(failure.reason.contains(defect.toString), failure.reason)
        session(conway = Some(2 -> Right(failure))).map(refusedWith(_, 2, failure))
      }
    }
  }

  // the five defects of a transaction the flat rules refuse a block for stay a refusal
  Vector[LedgerDefect](
    LedgerFailure.Vocab(pot),
    LedgerFailure.Undecodable(Bytes.empty, TxDefect.PlutusFieldsBeforeAlonzo),
    LedgerFailure.LayoutNotYet(ReferenceBuildNotYet.Layout(ReferenceBuild.Release11_2)),
    LedgerFailure.PoolParamsLayout(Bytes.empty, StateLayout.Leios, StateLayout.Node11_1),
    LedgerFailure.NativeScriptUnread(Bytes.empty, Bytes.empty)
  ).foreach { defect =>
    test(
      s"Alonzo's and Babbage's era rules' ${defect.getClass.getSimpleName} refuses the block"
    ) {
      Vector(Era.Alonzo, Era.Babbage).traverse_[IO, Unit] { era =>
        val outcome = alonzoDefect(era, AlonzoRuleDefect.Ledger(defect))
        assertEquals(outcome, Right(BlockFailure.Tx(defect)))
        session(conway = Some(2 -> outcome)).map(refusedWith(_, 2, BlockFailure.Tx(defect)))
      }
    }
  }

  test("an Alonzo or Babbage script named with no verdict, or a verifier's failure, withholds it") {
    Vector(Era.Alonzo, Era.Babbage).traverse_[IO, Unit] { era =>
      Vector(AlonzoRuleDefect.ScriptUnavailable(heldFailure), AlonzoRuleDefect.Ledger(heldFailure))
        .traverse_[IO, Unit] { defect =>
          session(conway = Some(2 -> alonzoDefect(era, defect))).map { left =>
            withheld(left, 2) { case BlockNoVerdict.Evaluation(point, failure) =>
              assertEquals(point, headers(2).point)
              assertEquals(failure, heldFailure)
            }
          }
        } *> session(
        conway = Some(2 -> alonzoDefect(era, AlonzoRuleDefect.Ledger(unverifiableWitness)))
      ).map { left =>
        withheld(left, 2) { case BlockNoVerdict.Verification(d) =>
          assertEquals(d.site, VerificationDefect.Site.Witness(unverifiableWitness.txId))
        }
      }
    }
  }

  test("a quantity of the state out of range on Alonzo's or Babbage's era rules withholds it") {
    Vector(Era.Alonzo, Era.Babbage).traverse_[IO, Unit] { era =>
      Vector(
        AlonzoRuleDefect.Ledger(LedgerFailure.StateOutOfRange(Bytes.empty, pot)),
        AlonzoRuleDefect.UtxoState(UtxoStateDefect.Vocab(pot))
      ).traverse_[IO, Unit] { defect =>
        session(conway = Some(2 -> alonzoDefect(era, defect))).map { left =>
          withheld(left, 2) { case BlockNoVerdict.StateOutOfRange(fault) =>
            assertEquals(fault, ChainError.StateOutOfRange(headers(2).slot, pot))
          }
        }
      }
    }
  }

  test(
    "a state or a store of the node's own on Alonzo's or Babbage's rules withholds it, no stop"
  ) {
    val stored: UtxoStateDefect.StoredOutput =
      UtxoStateDefect.StoredOutput(TxIn(Bytes.empty, 0), EraTxError.OtherLevel)
    val record =
      ShelleyGovStateReadError.Parameters(GovStateParams.Current, PParamsError.UnknownKey(99))
    Vector(Era.Alonzo, Era.Babbage).traverse_[IO, Unit] { era =>
      Vector[(Either[ChainError, BlockFailure], AlonzoBlockDefect)](
        alonzoDefect(era, AlonzoRuleDefect.UtxoState(stored)) -> AlonzoBlockDefect.UtxoState(
          stored
        ),
        alonzoDefect(era, AlonzoRuleDefect.GovStateRead(record)) ->
          AlonzoBlockDefect.GovStateRead(record),
        Left(
          ChainError.AlonzoBlock(
            headers(2).slot,
            era,
            AlonzoBlockDefect.Params(PParamsError.UnknownKey(99))
          )
        ) -> AlonzoBlockDefect.Params(PParamsError.UnknownKey(99))
      ).traverse_[IO, Unit] { (outcome, held) =>
        assertEquals(outcome, Left(ChainError.AlonzoBlock(headers(2).slot, era, held)))
        session(conway = Some(2 -> outcome)).map { left =>
          assertEquals(left.fatal, None)
          withheld(left, 2) { case BlockNoVerdict.AlonzoRules(cause) => assertEquals(cause, held) }
        }
      } *> session(
        conway = Some(
          2 -> Left(
            ChainError.AlonzoBlock(
              headers(2).slot,
              era,
              AlonzoBlockDefect.Projection(EraTxError.ScriptsReadAgain)
            )
          )
        )
      ).map { left =>
        assertEquals(left.fatal, None)
        withheld(left, 2) { case BlockNoVerdict.Projection(cause) =>
          assertEquals(cause, EraTxError.ScriptsReadAgain)
        }
      }
    }
  }

  // ---- Shelley's, Allegra's and Mary's era rules (#85, stage 5's switch), routed as Alonzo's ----

  private def shelleyDefect(era: Era, defect: ShelleyRuleDefect): Either[ChainError, BlockFailure] =
    MirrorRules.shelleyDefect(headers(2).slot, era, defect)

  private val preAlonzoEras: Vector[Era] = Vector(Era.Shelley, Era.Allegra, Era.Mary)

  private def sizeFailure[E <: xyz.kd5ujc.scarab.ledger.state.EraTag]
      : NonEmptyChain[ShelleyBbodyPredFailure[E]] =
    NonEmptyChain.one(
      ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY[E](Mismatch[RelEQ, Long](10L, 5L))
    )

  // the refusals of the three eras' BBODY, each with `defect` after the failures when one is given
  private def preAlonzoRefusals(defect: Option[ShelleyRuleDefect]): Vector[BlockFailure] =
    Vector(
      BlockFailure.ShelleyBbody(
        defect.fold(ShelleyBlockRun.Refusal.Failed(sizeFailure[Shelley]))(
          ShelleyBlockRun.Refusal.Stopped(sizeFailure[Shelley], _)
        )
      ),
      BlockFailure.AllegraBbody(
        defect.fold(AllegraBlockRun.Refusal.Failed(sizeFailure[Allegra]))(
          AllegraBlockRun.Refusal.Stopped(sizeFailure[Allegra], _)
        )
      ),
      BlockFailure.MaryBbody(
        defect.fold(MaryBlockRun.Refusal.Failed(sizeFailure[Mary]))(
          MaryBlockRun.Refusal.Stopped(sizeFailure[Mary], _)
        )
      )
    )

  test(
    "Shelley's, Allegra's and Mary's era rules refuse a block: every failure, the peer forgotten"
  ) {
    preAlonzoRefusals(None).traverse_(failure =>
      session(conway = Some(2 -> Right(failure))).map(refusedWith(_, 2, failure))
    )
  }

  // the refusal established before a defect of ours wins over it, as for the other eras (#829)
  Vector[(String, ShelleyRuleDefect)](
    "a verifier's failure" -> ShelleyRuleDefect.Ledger(unverifiableWitness),
    "a governance record the era does not read" -> ShelleyRuleDefect.GovStateRead(
      ShelleyGovStateReadError.Parameters(GovStateParams.Current, PParamsError.UnknownKey(99))
    )
  ).foreach { (name, defect) =>
    test(s"failures recorded before $name refuse the Shelley, Allegra and Mary block") {
      preAlonzoRefusals(Some(defect)).traverse_[IO, Unit] { failure =>
        assertEquals(ValidationError(headers(2).point, failure).unverifiable, None)
        assertEquals(MirrorRules.stateOutOfRange(headers(2), failure), None)
        assert(failure.reason.contains(defect.toString), failure.reason)
        session(conway = Some(2 -> Right(failure))).map(refusedWith(_, 2, failure))
      }
    }
  }

  // the defects of a transaction's own bytes the flat rules refuse a block for stay a refusal
  Vector[LedgerDefect](
    LedgerFailure.Vocab(pot),
    LedgerFailure.Undecodable(Bytes.empty, TxDefect.PlutusFieldsBeforeAlonzo),
    LedgerFailure.NativeScriptUnread(Bytes.empty, Bytes.empty)
  ).foreach { defect =>
    test(
      s"Shelley's, Allegra's and Mary's era rules' ${defect.getClass.getSimpleName} refuses the block"
    ) {
      preAlonzoEras.traverse_[IO, Unit] { era =>
        val outcome = shelleyDefect(era, ShelleyRuleDefect.Ledger(defect))
        assertEquals(outcome, Right(BlockFailure.Tx(defect)))
        session(conway = Some(2 -> outcome)).map(refusedWith(_, 2, BlockFailure.Tx(defect)))
      }
    }
  }

  // a layout the node's build does not implement, and a pool's parameters in another layout than the
  // node's own state of the pool, are the node's: the block withheld, no peer blamed, the node going
  // on (the peer-penalty rule), where the flat rules refused the block
  Vector[ShelleyBlockDefect](
    ShelleyBlockDefect.LayoutNotYet(
      LedgerFailure.LayoutNotYet(ReferenceBuildNotYet.Layout(ReferenceBuild.Release11_2))
    ),
    ShelleyBlockDefect.PoolParamsLayout(
      LedgerFailure.PoolParamsLayout(Bytes.empty, StateLayout.Leios, StateLayout.Node11_1)
    )
  ).foreach { held =>
    test(
      s"a ${held.productPrefix} on Shelley's, Allegra's or Mary's rules withholds it, no blame"
    ) {
      val cause: LedgerDefect = held match
        case ShelleyBlockDefect.LayoutNotYet(c)     => c
        case ShelleyBlockDefect.PoolParamsLayout(c) => c
        case other                                  => fail(s"not a layout defect: $other")
      preAlonzoEras.traverse_[IO, Unit] { era =>
        val outcome = shelleyDefect(era, ShelleyRuleDefect.Ledger(cause))
        assertEquals(outcome, Left(ChainError.ShelleyBlock(headers(2).slot, era, held)))
        session(conway = Some(2 -> outcome)).map { left =>
          assertEquals(left.fatal, None)
          withheld(left, 2) { case BlockNoVerdict.ShelleyRules(_) => () }
          // the reported cause itself, each time it is reported (`withheld` checks its kind only)
          val reported = left.events.collect {
            case FollowerEvent.NoVerdict(point, c, _, _) if point == headers(2).point => c
          }
          reported.foreach(c => assertEquals(c, BlockNoVerdict.ShelleyRules(held)))
        }
      }
    }
  }

  test(
    "a script or a verifier's failure on Shelley's, Allegra's or Mary's era rules withholds it"
  ) {
    preAlonzoEras.traverse_[IO, Unit] { era =>
      session(conway = Some(2 -> shelleyDefect(era, ShelleyRuleDefect.Ledger(heldFailure))))
        .map { left =>
          withheld(left, 2) { case BlockNoVerdict.Evaluation(point, failure) =>
            assertEquals(point, headers(2).point)
            assertEquals(failure, heldFailure)
          }
        } *> session(
        conway = Some(2 -> shelleyDefect(era, ShelleyRuleDefect.Ledger(unverifiableWitness)))
      ).map { left =>
        withheld(left, 2) { case BlockNoVerdict.Verification(d) =>
          assertEquals(d.site, VerificationDefect.Site.Witness(unverifiableWitness.txId))
        }
      }
    }
  }

  test(
    "a quantity of the state out of range on Shelley's, Allegra's or Mary's rules withholds it"
  ) {
    preAlonzoEras.traverse_[IO, Unit] { era =>
      Vector(
        ShelleyRuleDefect.Ledger(LedgerFailure.StateOutOfRange(Bytes.empty, pot)),
        ShelleyRuleDefect.UtxoState(UtxoStateDefect.Vocab(pot))
      ).traverse_[IO, Unit] { defect =>
        session(conway = Some(2 -> shelleyDefect(era, defect))).map { left =>
          withheld(left, 2) { case BlockNoVerdict.StateOutOfRange(fault) =>
            assertEquals(fault, ChainError.StateOutOfRange(headers(2).slot, pot))
          }
        }
      }
    }
  }

  test(
    "a state or a store of the node's own on Shelley's, Allegra's or Mary's rules withholds it"
  ) {
    val stored: UtxoStateDefect.StoredOutput =
      UtxoStateDefect.StoredOutput(TxIn(Bytes.empty, 0), EraTxError.OtherLevel)
    val record =
      ShelleyGovStateReadError.Parameters(GovStateParams.Current, PParamsError.UnknownKey(99))
    preAlonzoEras.traverse_[IO, Unit] { era =>
      Vector[(Either[ChainError, BlockFailure], ShelleyBlockDefect)](
        shelleyDefect(era, ShelleyRuleDefect.UtxoState(stored)) ->
          ShelleyBlockDefect.UtxoState(stored),
        shelleyDefect(era, ShelleyRuleDefect.GovStateRead(record)) ->
          ShelleyBlockDefect.GovStateRead(record),
        Left(
          ChainError.ShelleyBlock(
            headers(2).slot,
            era,
            ShelleyBlockDefect.Params(PParamsError.UnknownKey(99))
          )
        ) -> ShelleyBlockDefect.Params(PParamsError.UnknownKey(99))
      ).traverse_[IO, Unit] { (outcome, held) =>
        assertEquals(outcome, Left(ChainError.ShelleyBlock(headers(2).slot, era, held)))
        session(conway = Some(2 -> outcome)).map { left =>
          assertEquals(left.fatal, None)
          withheld(left, 2) { case BlockNoVerdict.ShelleyRules(cause) => assertEquals(cause, held) }
        }
      } *> session(
        conway = Some(
          2 -> Left(
            ChainError.ShelleyBlock(
              headers(2).slot,
              era,
              ShelleyBlockDefect.Projection(EraTxError.ScriptsReadAgain)
            )
          )
        )
      ).map { left =>
        assertEquals(left.fatal, None)
        withheld(left, 2) { case BlockNoVerdict.Projection(cause) =>
          assertEquals(cause, EraTxError.ScriptsReadAgain)
        }
      }
    }
  }

  test("an implementation limit is never recorded as an invalid block") {
    session(unavailable = Some(2)).map { left =>
      assertEquals(left.invalid, Set.empty[Bytes])
    }
  }

  test("an implementation limit withholds the block: no ledger verdict, no peer failure, no stop") {
    session(unavailable = Some(2)).map { left =>
      withheld(left, 2) { case BlockNoVerdict.Evaluation(point, _) =>
        assertEquals(point, headers(2).point)
      }
    }
  }

  // the node installs the selection worker before any session (`Main`): a session without it is
  // the node's own wiring, and nothing it announced would ever be adopted
  test("a session started without the selection worker stops the node: no peer is blamed") {
    NodeScope.resource.use { node =>
      for
        ref <- Ref.of[IO, VolatileChain[BigInt]](VolatileChain.genesis(geometry.k.toInt, -1))
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(ref)
        intersected <- Ref.of[IO, Boolean](false)
        follower <- Follower.create[IO, BigInt](
          BlockRules.from((_, header, _) => IO.pure(header.blockNo)),
          _ => IO.unit,
          geometry
        )
        peer = new WorkerTesting.Scripted[IO]:
          def intersect(candidates: Vector[ChainSync.Point])(using Raise[IO, PeerError]) =
            intersected.set(true).as(candidates.headOption)
          def next(using Raise[IO, PeerError]) = IO.never[SyncEvent]
          def fetch(header: Header)(using Raise[IO, PeerError]) = IO.pure(bodies(header.hash))
        end <- SessionEnd
          .scoped(node)((_, _) ?=> follower.session(peer).as(SessionEnd.Returned))
          .timeout(5.seconds)
        asked <- intersected.get
      yield
        assertEquals(end, SessionEnd.Internal(BlockPoolProblem.NoSelectionWorker))
        assertEquals(
          FailurePolicy.disposition(end),
          Disposition.StopNode(Fatal.Internal(BlockPoolProblem.NoSelectionWorker))
        )
        assertEquals(SessionEnd.peerError(end), None)
        assert(!asked, "the peer was asked for an intersection")
    }
  }
