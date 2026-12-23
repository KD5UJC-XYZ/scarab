// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.network.Settled
import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.mtl.Handle
import cats.syntax.all.*
import java.io.IOException
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.crypto.kes.{KesSigningKey, Sum6KesSigning}
import xyz.kd5ujc.scarab.ledger.{ChainError, ForgeError, ForgeKeyProblem, NodeError, StorageError}
import xyz.kd5ujc.scarab.node.Fatal
import xyz.kd5ujc.scarab.node.mempool.{Source, selected}

class ForgerFailureSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ForgeFixture:
  private def unreadable =
    ForgeError.KeyFile("kes", ForgeKeyProblem.Io(new java.nio.file.NoSuchFileException("kes")))

  private def source(readKeys: => IO[Either[ForgeError, HotKeySource.Read[IO]]]) =
    new HotKeySource[IO]:
      def read = HotKeySource.reading(readKeys)
      def persist(key: KesSigningKey) = IO.pure(Persisted.Unchanged)

  private def leaderSlot(p: Pool): BigInt =
    (5000 until 5040)
      .find(slot =>
        Leadership
          .check(
            slot,
            epochNonce,
            p.creds.vrf,
            1000000,
            1000000,
            config.activeSlotsCoeff
          )
          .isRight
      )
      .map(BigInt(_))
      .getOrElse(fail("fixture pool leads no slot"))

  test(
    "the live slot clock uses the selected chain's Byron boundary while waiting for the next slot"
  ) {
    val setup = xyz.kd5ujc.scarab.node.NodeSetup
      .fromDirectory(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Default)(
        java.nio.file.Path.of("fixtures/preprod/genesis")
      )
      .fold(e => fail(e.message), identity)
    val open = geometry.copy(byron = xyz.kd5ujc.scarab.ledger.ByronSpan.derived(10, 20000))
    val p = pool(kesStart = 0)
    val ledger = ledgerWith(p, 1)
    val after = mirrorState(ledger)
    val selected = after.extras match
      case xyz.kd5ujc.scarab.consensus.state.MirrorExtras.InShelley(ls, consensus) =>
        after.copy(extras =
          xyz.kd5ujc.scarab.consensus.state.MirrorExtras.InShelley(
            ls,
            consensus.copy(byron = consensus.byron.copy(firstShelleyEpoch = Some(1)))
          )
        )
      case _ => fail("expected the fixture's Shelley-based state")
    def chain(state: xyz.kd5ujc.scarab.consensus.state.MirrorState) =
      xyz.kd5ujc.scarab.consensus.VolatileChain.genesis(geometry.k.toInt, state)

    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      for
        h <- harness(
          p,
          ledger,
          live = true,
          enabled = false,
          unbounded = true,
          praos = config.copy(geometry = open),
          clock = Some(IO.realTimeInstant.map(_.plusSeconds(205))),
          txClock = xyz.kd5ujc.scarab.node.read.TxClock.of(
            globals.systemStart,
            open,
            setup.byronHistory.copy(epochSlots = 10, slotLengthMillis = 20000),
            setup.praos.forks
          )
        )
        _ <- h.ref.set(chain(setup.mirrorStart))
        _ <- h.forger.run.background.use { _ =>
          for
            _ <- h.clocked(10)
            before <- h.forger.clockSlot.get
            _ <- IO(assertEquals(before, Some(BigInt(10))))
            _ <- h.ref.set(chain(selected))
            _ <- h.settled(15).timeout(500.millis)
            published <- h.forger.clockSlot.get
          yield assertEquals(published, Some(BigInt(15)))
        }
      yield ()
    })
  }

  test("a Byron slot with Shelley credentials is not led and leaves the KES state alone") {
    val setup = xyz.kd5ujc.scarab.node.NodeSetup
      .fromDirectory(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Default)(
        java.nio.file.Path.of("fixtures/preprod/genesis")
      )
      .fold(e => fail(e.message), identity)
    val p = pool(kesStart = 0)
    val slot = BigInt(1)
    for
      h <- withHandle(
        harness(
          p,
          ledgerWith(p, 1),
          unbounded = true,
          praos = setup.praos,
          txClock = xyz.kd5ujc.scarab.node.read.TxClock
            .of(setup.globals.systemStart, setup.geometry, setup.byronHistory, setup.praos.forks)
        )
      )
      _ <- h.ref.set(
        xyz.kd5ujc.scarab.consensus.VolatileChain.genesis(geometry.k.toInt, setup.mirrorStart)
      )
      result <- h.forger.step(slot)
      events <- h.seen
    yield
      assertEquals(result, Right(()))
      assert(events.contains(ForgeEvent.Loop(ForgeTrace.NodeNotLeader(slot))), events)
      assert(!events.exists(_.isInstanceOf[ForgeEvent.StateInfo]), events)
      assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]), events)
  }

  test(
    "a Byron slot beyond its own 2k forecast leaves the live driver's Shelley KES key untouched"
  ) {
    import xyz.kd5ujc.scarab.node.read.ChainRead.given
    val setup = xyz.kd5ujc.scarab.node.NodeSetup
      .fromDirectory(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Default)(
        java.nio.file.Path.of("fixtures/preprod/genesis")
      )
      .fold(e => fail(e.message), identity)
    val p = pool(kesStart = 0)
    val byron = setup.byronHistory.copy(k = 2)
    val slot = BigInt(101)
    val limit = setup.mirrorStart.consensus.byron.ledger.get.lastSlot + 1 + 2 * byron.k
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      for
        updates <- Ref.of[IO, Vector[BigInt]](Vector.empty)
        h <- harness(
          p,
          ledgerWith(p, 1),
          live = true,
          unbounded = true,
          praos = setup.praos.copy(slotsPerKesPeriod = 100),
          clock = Some(IO.pure(setup.geometry.slotStart(slot))),
          txClock = xyz.kd5ujc.scarab.node.read.TxClock
            .of(setup.globals.systemStart, setup.geometry, byron, setup.praos.forks),
          pause = Some {
            case Forger.Point.Updating(s) => updates.update(_ :+ s)
            case _                        => IO.unit
          }
        )
        _ <- h.ref.set(
          xyz.kd5ujc.scarab.consensus.VolatileChain.genesis(geometry.k.toInt, setup.mirrorStart)
        )
        _ <- h.forger.run.background.use(_ => h.settled(slot).timeout(2.seconds))
        events <- h.seen
        moved <- updates.get
      yield
        assert(
          events.contains(
            ForgeEvent.Loop(
              ForgeTrace.NoLedgerView(
                slot,
                OutsideForecastRange(
                  setup.mirrorStart.consensus.byron.ledger.map(_.lastSlot),
                  limit,
                  slot
                )
              )
            )
          ),
          events
        )
        assertEquals(moved, Vector.empty)
        assertEquals(p.creds.kes.period, 0)
    })
  }

  test("a forged block persistence failure retains its storage cause before publishing the tip") {
    val p = pool(kesStart = 50)
    val cause = StorageError.Io("volatile", new IOException("disk full"))
    for
      h <- withHandle(harness(p, ledgerWith(p, 1), storageFailure = Some(cause)))
      result <- h.forger.step(leaderSlot(p))
      events <- h.seen
      chain <- h.chain
      stats <- h.forger.stats.total
    yield
      assertEquals(result, Left(Fatal.Storage(cause)))
      assertEquals(chain.tipRef, None)
      assertEquals(stats.failed, 0L)
      assert(!events.exists(_.isInstanceOf[ForgeEvent.Adopted]))
      assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
  }

  // issue 567: our own evaluator's unavailability is no verdict on our block; the slot ends without
  // a block and the node goes on
  test("rule implementation unavailability ends the slot without a block, never a stop") {
    val p = pool(kesStart = 50)
    val cause = xyz.kd5ujc.scarab.ledger.LedgerFailure.Unavailable(
      xyz.kd5ujc.scarab.codec.Bytes.empty,
      xyz.kd5ujc.scarab.ledger.ScriptLocation.Phase1(xyz.kd5ujc.scarab.codec.Bytes.empty),
      xyz.kd5ujc.scarab.plutus.EvalFailure
        .Unsupported(
          xyz.kd5ujc.scarab.plutus.BackendFailure.Uplc(
            xyz.kd5ujc.scarab.uplc.ledger.Unavailability.NoDenotation(
              xyz.kd5ujc.scarab.uplc.SemanticsVariant.E,
              Set(xyz.kd5ujc.scarab.uplc.DefaultFun.VerifyEd25519Signature)
            )
          )
        )
    )
    withHandle {
      for
        h <- harness(
          p,
          ledgerWith(p, 1),
          ruleFailure = Some(xyz.kd5ujc.scarab.ledger.BlockFailure.Tx(cause))
        )
        result <- h.forger.step(leaderSlot(p))
        events <- h.seen
        chain <- h.chain
      yield
        assertEquals(result, Right(()))
        assertEquals(chain.tipRef, None)
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Adopted]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
    }
  }

  /** A deposit of the parameters that is not a `CompactForm Coin`. */
  private val outOfRange = xyz.kd5ujc.scarab.ledger.state.VocabError
    .OutOfRange(xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.CompactCoin, BigInt(1) << 64)

  // `compactCoinOrError` (cardano-ledger f649f975 `Coin.hs:184-188`) throws in the forging thread,
  // which is linked (ouroboros-consensus 82ecba32 `NodeKernel.hs:378-380`), so the reference stops;
  // the owner decided the node does not (issue 567, #584): our block is withheld as a refusal
  test(
    "a ledger state out of range on our own block withholds it: the slot ends, the node goes on"
  ) {
    val p = pool(kesStart = 50)
    val fault = ChainError.StateOutOfRange(leaderSlot(p), outOfRange)
    withHandle {
      for
        h <- harness(p, ledgerWith(p, 1), chainFailure = Some(fault))
        result <- h.forger.step(leaderSlot(p))
        events <- h.seen
        chain <- h.chain
        stats <- h.forger.stats.total
      yield
        assertEquals(result, Right(()))
        assertEquals(chain.tipRef, None)
        assertEquals(stats.failed, 0L)
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Adopted]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
    }
  }

  // issue 567 (#584): the reference stops; the owner decided the node does not
  test(
    "a tick of the tip's state out of range ends the slot without a block, as any tick failure"
  ) {
    List(
      xyz.kd5ujc.scarab.ledger.rules.TickFailure.Vocab(outOfRange),
      xyz.kd5ujc.scarab.ledger.rules.TickFailure.Input(outOfRange)
    ).foreach { failure =>
      assertEquals(
        Forger.tickFault(7, failure),
        ForgeError
          .LedgerViewUnavailable(7, xyz.kd5ujc.scarab.ledger.ForgeLedgerProblem.Tick(failure))
      )
    }
  }

  // issue 567 (#584): the reference's linked forging thread would stop; our block is withheld
  test("an exception of the rules on our own block withholds it: the slot ends, the node goes on") {
    val p = pool(kesStart = 50)
    withHandle {
      for
        h <- harness(
          p,
          ledgerWith(p, 1),
          rulesThrow = Some(new IllegalStateException("a bug in the rules"))
        )
        result <- h.forger.step(leaderSlot(p))
        events <- h.seen
        chain <- h.chain
        stats <- h.forger.stats.total
      yield
        assertEquals(result, Right(()))
        assertEquals(chain.tipRef, None)
        assertEquals(stats.failed, 0L)
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Adopted]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
    }
  }

  // the reference stops the node here (`compactCoinOrError` in the linked forging thread); the
  // owner decided (2026-10-28, issue 584) that the transaction leaves the pool and the block is
  // built from the rest
  test("a held transaction the rules have no verdict on is withheld; the rest is chosen") {
    import xyz.kd5ujc.scarab.node.mempool.{ConwayPoolEnv, MempoolState, Rejection, TxKit}
    import xyz.kd5ujc.scarab.ledger.era.rules.ConwayMempoolRun
    val ledger = TxKit.ledger(3)
    val limit = BlockBuilder.Limits(65536, xyz.kd5ujc.scarab.plutus.ExUnits(14000000, 10000000000L))
    val spending = MempoolStateFixture.entry(TxKit.pay(1)._1)
    val paying = MempoolStateFixture.entry(TxKit.pay(2)._1)
    // the rules throw on the first transaction (11.1's `reapplyTx` annotates it again): no verdict
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val base = ConwayPoolEnv.of(TxKit.env, 1001)
    val throwing = base.copy(judging =
      base.judging.copy(annotation =
        (posix, pp, utxo, tx) =>
          if calls.getAndIncrement() == 0 then throw IllegalStateException("annotation")
          else ConwayMempoolRun.annotate(posix, pp, utxo, tx)
      )
    )
    val (kept, withheld) = MempoolState.conwaySnapshot(Vector(spending, paying), ledger, throwing)
    val snapshot = ConwaySnapshot(
      kept.map((e, a) => ConwayHeld(a, xyz.kd5ujc.scarab.node.mempool.Capacity.measure(e))),
      withheld.map((e, r) => e.id -> r).toMap
    )
    withheld match
      case Vector((entry, Rejection.RulesDefect(_))) => assertEquals(entry.id, spending.id)
      case other => fail(s"expected the spending transaction withheld, got $other")
    assertEquals(
      BlockBuilder.take(snapshot, limit.capacity).map(_.admitted.read.id),
      Vector(paying.id)
    )
  }

  test(
    "parameters in force that are not Conway's: no ledger for the slot's block, the slot ends and the node goes on"
  ) {
    import xyz.kd5ujc.scarab.node.read.ChainRead.given
    val p = pool(kesStart = 50)
    val nes = ledgerWith(p, 1)
    val gov = nes.es.ls.utxo.gov
    // a fee per byte no `Coin` of Conway's parameters holds: only a damaged state has it
    val broken = xyz.kd5ujc.scarab.ledger.state.NewEpochState
      .ledger[xyz.kd5ujc.scarab.ledger.state.Conway]
      .modify(ls =>
        ls.copy[xyz.kd5ujc.scarab.ledger.state.Conway](utxo =
          ls.utxo.copy(gov = gov.copy(curPParams = gov.curPParams.copy(minFeeA = BigInt(-1))))
        )
      )(nes)
    val slot = leaderSlot(p)
    val epoch = geometry.epochOf(slot)
    val crossed = Forger.crossed(
      (None, epoch),
      Forger.TipLedger.InConway(broken, 0L),
      mirrorState(nes).protocol,
      epoch,
      xyz.kd5ujc.scarab.ledger.rules.Globals(globals, geometry),
      config.forks,
      xyz.kd5ujc.scarab.protocol.Era.Conway
    )
    val handed = Forger.blockLedger(
      xyz.kd5ujc.scarab.ledger.rules.Globals(globals, geometry),
      config.forks,
      crossed,
      slot
    )
    handed match
      case Left(
            e @ ForgeError.UnsupportedProtocol(
              xyz.kd5ujc.scarab.ledger.ForgeProtocolProblem.ConwayParams(_)
            )
          ) =>
        // a failure of the forger's own, not of the infrastructure: the attempt ends the slot
        // (`forgeFailed`) and the node goes on, as for a chain it has no ledger of
        assertEquals(HotKeys.infrastructureFailure(e), None)
      case other => fail(s"expected no ledger for the parameters, got $other")
  }

  test("an actual rule rejection remains recoverable and retains its predicate failure") {
    val p = pool(kesStart = 50)
    val cause = xyz.kd5ujc.scarab.ledger.BlockFailure.HeaderDiffers
    withHandle {
      for
        h <- harness(p, ledgerWith(p, 1), ruleFailure = Some(cause))
        result <- h.forger.step(leaderSlot(p))
        events <- h.seen
        chain <- h.chain
      yield
        assertEquals(result, Right(()))
        assertEquals(chain.tipRef, None)
        val refused = events.collect {
          case ForgeEvent.Loop(ForgeTrace.ForgedInvalidBlock(_, _, error)) => error.failure
        }
        assertEquals(refused, Vector(cause))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]), events.toString)
    }
  }

  test("a self-rejected block's transactions leave the pool so the next slot does not repeat it") {
    val p = pool(kesStart = 50)
    val cause = xyz.kd5ujc.scarab.ledger.BlockFailure.HeaderDiffers
    val (t1, _) = xyz.kd5ujc.scarab.node.mempool.TxKit.pay(1)
    withHandle {
      for
        h <- harness(p, ledgerWith(p, 1), ruleFailure = Some(cause))
        _ <- h.mempool.add(t1, Source.Local)
        result <- h.forger.step(leaderSlot(p))
        held <- h.mempool.snapshot
      yield
        assertEquals(result, Right(()))
        assertEquals(held.entries, Vector.empty)
    }
  }

  // issue 567: a provider defect on our own block is no verdict: its transactions leave the pool so
  // the next leader slot does not repeat it, the slot ends without a block, and the node goes on
  test("a provider defect on our own block ends the slot and evicts its transactions (issue 567)") {
    val p = pool(kesStart = 50)
    val boom = new IllegalStateException("provider broke")
    val failing = new xyz.kd5ujc.scarab.ledger.Verdicts:
      export xyz.kd5ujc.scarab.ledger.Verdicts.Direct.{
        keyHash,
        opCert,
        takePrepared,
        tpraosVrf,
        witness
      }
      def praosVrf(
          input: xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate.Input,
          vkey: xyz.kd5ujc.scarab.codec.Bytes,
          proof: xyz.kd5ujc.scarab.codec.Bytes,
          output: xyz.kd5ujc.scarab.codec.Bytes
      ) = xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate.Result.InternalFailure(boom)
    val (t1, _) = xyz.kd5ujc.scarab.node.mempool.TxKit.pay(1)
    withHandle {
      for
        h <- harness(p, ledgerWith(p, 1), verdicts = failing)
        _ <- h.mempool.add(t1, Source.Local)
        result <- h.forger.step(leaderSlot(p))
        events <- h.seen
        chain <- h.chain
        held <- h.mempool.snapshot
      yield
        assertEquals(result, Right(()))
        // the block's transaction is evicted, no empty block is tried, nothing is adopted
        assertEquals(held.entries.size, 0)
        assertEquals(chain.tipRef, None)
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Adopted]))
    }
  }

  // #987: a block that fails a check only a bug of ours can fail is a forge defect: the slot ends
  // without a block, the defect is reported, and the node goes on (owner decision of 2026-11-14)
  test(
    "a body over the maximum size is a forge defect: no block, no fatal, the node goes on (#987)"
  ) {
    val p = pool(kesStart = 50)
    // an empty body is 4 bytes, so a maximum of 3 makes every body too large
    val ledger = xyz.kd5ujc.scarab.ledger.state.ConwayNewEpochState.gov
      .modify(g => g.copy(curPParams = g.curPParams.copy(maxBlockBodySize = BigInt(3))))(
        ledgerWith(p, 1)
      )
    withHandle {
      for
        h <- harness(p, ledger)
        result <- h.forger.step(leaderSlot(p))
        events <- h.seen
        chain <- h.chain
      yield
        assertEquals(result, Right(()))
        assertEquals(chain.tipRef, None)
        assertEquals(
          events.collect { case ForgeEvent.Defect(_, d, evicted) => (d, evicted) },
          Vector((xyz.kd5ujc.scarab.ledger.ForgeDefect.BodySize(4, BigInt(3)), Vector.empty))
        )
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Forged]))
    }
  }

  /** A key source whose write-back fails with a defect, counting its calls. */
  private def defective(cause: Throwable, calls: Ref[IO, Int]) =
    new HotKeySource[IO]:
      def read = HotKeySource.reading(IO.pure(Left(unreadable)))
      def persist(key: KesSigningKey) =
        calls.update(_ + 1) *> IO.raiseError[Persisted](cause)

  test("a slot defect retains its cause without recording a recoverable forge failure") {
    val p = pool(kesStart = 50)
    val cause = new IllegalStateException("write-back bug")
    withHandle {
      for
        calls <- Ref.of[IO, Int](0)
        h <- harness(p, ledgerWith(p, 1), source = Some(defective(cause, calls)))
        // slot 5100 is KES period 51: the key evolves and is written back
        result <- h.forger.step(5100)
        events <- h.seen
        stats <- h.forger.stats.total
      yield
        assertEquals(result, Left(Fatal.Defect(cause)))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
        assertEquals(stats.failed, 0L)
    }
  }

  test("run finishes on its first fatal outcome instead of attempting another slot") {
    val p = pool(kesStart = 50)
    val cause = new IllegalStateException("write-back bug")
    withHandle {
      for
        calls <- Ref.of[IO, Int](0)
        h <- harness(
          p,
          ledgerWith(p, 1),
          source = Some(defective(cause, calls)),
          clock = Some(IO.pure(java.time.Instant.EPOCH.plusSeconds(5100))),
          unbounded = true
        )
        result <- h.forger.run
        count <- calls.get
      yield
        assertEquals(result, Left(Fatal.Defect(cause)))
        assertEquals(count, 1)
    }
  }

  test("an intentional unreadable-key refusal keeps the credentials and permits another reload") {
    val p = pool(kesStart = 50)
    val refusal = unreadable
    withHandle {
      for
        h <- harness(p, ledgerWith(p, 1), source = Some(source(IO.pure(Left(refusal)))))
        first <- h.forger.reload
        second <- h.forger.reload
        current <- currentHot(h.forger.hot)
        events <- h.seen
      yield
        assertEquals(first, Right(()))
        assertEquals(second, Right(()))
        assertEquals(current, HotKeys.Signer.of(p.creds))
        assertEquals(
          events.collect { case ForgeEvent.KesReloadRefused(reason) => reason },
          Vector.fill(2)(ReloadRefusal.Unreadable(refusal))
        )
    }
  }

  test("reload defects, including synchronous source construction, stay fatal") {
    val p = pool(kesStart = 50)
    val cause = new IllegalStateException("key source bug")
    withHandle {
      List(source(IO.raiseError(cause)), source(throw cause)).traverse_ { keys =>
        for
          h <- harness(p, ledgerWith(p, 1), source = Some(keys))
          result <- h.forger.reload
          events <- h.seen
        yield
          assertEquals(result, Left(Fatal.Defect(cause)))
          assert(!events.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]))
      }
    }
  }

  test("reload distinguishes file absence, I/O failure and unexpected file-adapter defects") {
    val p = pool(kesStart = 50)
    val io = new IOException("filesystem unavailable")
    val bug = new IllegalStateException("file adapter bug")
    withHandle {
      List(io -> Fatal.Storage(StorageError.Io("kes", io)), bug -> Fatal.Defect(bug)).traverse_ {
        case (cause, expected) =>
          for
            h <- harness(
              p,
              ledgerWith(p, 1),
              source = Some(
                source(
                  IO.pure(
                    Left(
                      ForgeError.KeyFile("kes", ForgeKeyProblem.Io(cause))
                    )
                  )
                )
              )
            )
            result <- h.forger.reload
            events <- h.seen
          yield
            assertEquals(result, Left(expected))
            assert(!events.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]))
      }
    }
  }

  test("key persistence distinguishes filesystem failures, defects and durability invariants") {
    val cause = new IllegalStateException("key adapter bug")
    val invariant = ForgeError.KesFileFailure(
      "kes",
      xyz.kd5ujc.scarab.ledger.KesFileOperation.StageWrite,
      xyz.kd5ujc.scarab.ledger.KesFileFailureCause.NoWriteProgress
    )
    withHandle {
      List(
        ForgeError.KeyFile("kes", ForgeKeyProblem.Io(cause)) -> Fatal.Defect(cause),
        invariant -> Fatal.Internal(invariant)
      ).traverse_ { case (error, expected) =>
        val keys = new HotKeySource[IO]:
          def read = HotKeySource.reading(IO.pure(Left(unreadable)))
          def persist(key: KesSigningKey) = IO.pure(Persisted.Failed(error))
        for
          fresh <- IO(pool(kesStart = 50))
          h <- harness(fresh, ledgerWith(fresh, 1), source = Some(keys))
          result <- h.forger.step(5100)
          _ <- Forger.scoped(h.forger.hot.locked(_ => IO.unit)).timeout(3.seconds)
          events <- h.seen
        yield
          assertEquals(result, Left(expected))
          assert(!events.exists(_.isInstanceOf[ForgeEvent.Forged]))
          assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
          assertEquals(
            events.collect { case ForgeEvent.KesPersistFailed(_, cause) => cause },
            Vector(error)
          )
      }
    }
  }

  test("typed crypto implementation defects are fatal rather than reload refusals") {
    val p = pool(kesStart = 50)
    val cause = new IllegalStateException("VRF primitive bug")
    val error = ForgeError.KeyFile(
      "vrf",
      ForgeKeyProblem.Vrf(
        xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover.Failure.InternalFailure(cause)
      )
    )
    withHandle {
      for
        h <- harness(p, ledgerWith(p, 1), source = Some(source(IO.pure(Left(error)))))
        result <- h.forger.reload
        events <- h.seen
      yield
        assertEquals(result, Left(Fatal.Defect(cause)))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]))
    }
  }

  test(
    "a failed write-back after a reload poisons the evolved key for every later step and reload"
  ) {
    val p = pool(kesStart = 50)
    val cause = new IOException("disk full after evolution")
    val error = ForgeError.KeyFile("kes", ForgeKeyProblem.Io(cause))
    val expected = Fatal.Storage(StorageError.Io("kes", cause))
    withHandle {
      for
        writes <- Ref.of[IO, Int](0)
        keys = new HotKeySource[IO]:
          def read = HotKeySource.reading(
            IO(
              Right(
                HotKeySource.Read.Found(
                  p.creds.hot.copy(kes = p.creds.kes.copy),
                  p.vrfRead,
                  IO.unit
                )
              )
            )
          )
          def persist(key: KesSigningKey) =
            writes.update(_ + 1).as(Persisted.Failed(error))
        h <- harness(
          p,
          ledgerWith(p, 1),
          source = Some(keys),
          clock = Some(IO.pure(java.time.Instant.EPOCH.plusSeconds(5100)))
        )
        // the reload brings the key to period 51 in memory and writes nothing (#1101, the KES row
        // of 2026-11-18); the next slot that passes the forecast check writes it, and fails
        reload <- h.forger.reload
        _ = assertEquals(p.creds.kes.period, 1)
        byReload <- writes.get
        step <- h.forger.step(5101)
        later <- h.forger.step(5102)
        again <- h.forger.reload
        events <- h.seen
        count <- writes.get
      yield
        assertEquals(reload, Right(()))
        assertEquals(byReload, 0)
        assertEquals(step, Left(expected))
        assertEquals(later, Left(expected))
        assertEquals(again, Left(expected))
        assertEquals(count, 1)
        assertEquals(
          events.collect { case ForgeEvent.KesPersistFailed(_, cause) => cause },
          Vector(error)
        )
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Forged]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Adopted]))
    }
  }

  test("a signer queued behind a failed persistence sees the poisoned key before it can sign") {
    Settled { settle =>
      // the keys evolve in place, so each run has its own
      val p = pool(kesStart = 50)
      val cause = new IOException("disk full")
      val error = ForgeError.KeyFile("kes", ForgeKeyProblem.Io(cause))
      val expected = Fatal.Storage(StorageError.Io("kes", cause))
      for
        reporting <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        signed <- Ref.of[IO, Int](0)
        events <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        source = new HotKeySource[IO]:
          def read = HotKeySource.reading(IO.pure(Left(unreadable)))
          def persist(key: KesSigningKey) = IO.pure(Persisted.Failed(error))
        keys <- HotKeys.create[IO](
          p.creds,
          Some(source),
          config,
          event =>
            events.update(_ :+ event) *> (event match
              case _: ForgeEvent.KesPersistFailed => reporting.complete(()) *> release.get
              case _                              => IO.unit)
        )
        // the key moved to period 51 and written back once a slot of it passed the forecast check
        confirmed = Forecastable
          .check(None, BigInt(1000000), 5100)
          .fold(r => fail(r.toString), identity)
        failing <- Forger.scoped(toPeriod(keys, 51) *> keys.confirm(confirmed)).start
        _ <- reporting.get.timeout(3.seconds)
        signer <- Forger
          .scoped(
            keys.locked(c =>
              signed.update(_ + 1) *> IO(c.kes.sign(xyz.kd5ujc.scarab.codec.Bytes.empty))
            )
          )
          .start
        // the signer waits for the key the failed persistence holds
        _ <- settle
        _ <- release.complete(())
        result <- failing.joinWithNever.timeout(3.seconds)
        attempted <- signer.joinWithNever.timeout(3.seconds)
        read <- Forger.scoped(keys.certificate)
        count <- signed.get
        emitted <- events.get
      yield
        assertEquals(result, Left(expected))
        assertEquals(attempted, Left(expected))
        assertEquals(read, Left(expected))
        assertEquals(count, 0)
        assertEquals(
          emitted.collect { case ForgeEvent.KesPersistFailed(_, cause) => cause },
          Vector(error)
        )
    }
  }

  test("FileNotFoundException for an existing directory is fatal storage, not file absence") {
    val p = pool(kesStart = 50)
    val directory = java.nio.file.Files.createTempDirectory("scarab-forger-fnf")
    val cause =
      try
        val stream = new java.io.FileInputStream(directory.toFile)
        stream.close()
        fail("FileInputStream accepted a directory")
      catch case e: java.io.FileNotFoundException => e
      finally java.nio.file.Files.delete(directory)
    withHandle {
      for
        h <- harness(
          p,
          ledgerWith(p, 1),
          source = Some(
            source(
              IO.pure(
                Left(
                  ForgeError.KeyFile("kes", ForgeKeyProblem.Io(cause))
                )
              )
            )
          )
        )
        result <- h.forger.reload
        events <- h.seen
      yield
        assertEquals(result, Left(Fatal.Storage(StorageError.Io("kes", cause))))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]))
    }
  }

  test("owned scopes retain storage and internal service failures as typed fatal values") {
    val cause = StorageError.Io("utxo", new IOException("disk full"))
    for
      storage <- Forger.scoped[IO, Unit](summon[Handle[IO, NodeError]].raise(cause))
      internal <- Forger.scoped[IO, Unit](
        summon[Handle[IO, NodeError]].raise(ChainError.NoIntersection)
      )
    yield
      assertEquals(storage, Left(Fatal.Storage(cause)))
      assertEquals(internal, Left(Fatal.Internal(ChainError.NoIntersection)))
  }

  test(
    "candidate selection applies a candidate again without decoding its scripts; invalidity is skipped"
  ) {
    val fixture = xyz.kd5ujc.scarab.ledger.PlutusCase.load(
      java.nio.file.Path.of("fixtures/preprod/plutus/tx-2edd684f.json")
    )
    val conwayTx = fixture.conwayTx
    val script =
      (conwayTx.wits.scripts.values.flatMap(s =>
        xyz.kd5ujc.scarab.ledger.era.EraScript.conway
          .toPlutusScript(s)
          .map(p => xyz.kd5ujc.scarab.ledger.Script.plutus(p.kind, p.binary))
      ) ++ fixture.references.values.flatMap(_.referenceScript))
        .find(_.kind.isPlutus)
        .getOrElse(fail("fixture has no Plutus script"))
    val code = script.plutus.getOrElse(fail("fixture discarded script bytes"))
    val (raw, id) = xyz.kd5ujc.scarab.node.mempool.TxKit.tx(
      Vector(xyz.kd5ujc.scarab.ledger.TestLedger.txIn(1)),
      Vector(xyz.kd5ujc.scarab.node.mempool.TxKit.bob.address() -> BigInt(99000000)),
      BigInt(1000000),
      Vector(xyz.kd5ujc.scarab.node.mempool.TxKit.alice),
      referenceScript = Some(script.kind -> code)
    )
    val parsed =
      xyz.kd5ujc.scarab.node.mempool.MempoolState
        .read(
          xyz.kd5ujc.scarab.node.mempool
            .Submission(xyz.kd5ujc.scarab.protocol.Era.Conway.index, raw),
          xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
        )
        .fold(
          e => fail(e.message),
          {
            case xyz.kd5ujc.scarab.node.mempool.MempoolState.Read.Decoded(
                  xyz.kd5ujc.scarab.node.mempool.InEra.InConway(r)
                ) =>
              r
            case other => fail(s"unexpected read: $other")
          }
        )
    assertEquals(parsed.id, id)
    val entry = xyz.kd5ujc.scarab.node.mempool.ConwayEntries.held(raw, 0)
    val stopped = xyz.kd5ujc.scarab.plutus.BackendFailure.Uplc(
      xyz.kd5ujc.scarab.uplc.ledger.Unavailability.NoDenotation(
        xyz.kd5ujc.scarab.uplc.SemanticsVariant.E,
        Set(xyz.kd5ujc.scarab.uplc.DefaultFun.Bls12_381_G1_hashToGroup)
      )
    )
    def failing(
        reason: xyz.kd5ujc.scarab.plutus.BackendFailure
    ): xyz.kd5ujc.scarab.plutus.ScriptDecoder[cats.Id] =
      (_, _, _) => Left(xyz.kd5ujc.scarab.plutus.ScriptDecodeFailure.Unavailable(reason))
    val base = xyz.kd5ujc.scarab.node.mempool.TxKit.ledger(2)
    val limit = BlockBuilder.Limits(65536, xyz.kd5ujc.scarab.plutus.ExUnits(14000000, 10000000000L))
    // a candidate is applied again without the static checks (`reapplyTx`): its scripts are not
    // decoded again (`Babbage/Rules/Utxow.hs` 379), so a decoder that is unavailable now, or fails
    // on the transaction, gives no reason to stop or to skip it
    List(stopped, xyz.kd5ujc.scarab.plutus.BackendFailure.StackExhausted).foreach { reason =>
      val env = xyz.kd5ujc.scarab.node.mempool.TxKit.env.copy(decoder = failing(reason))
      assertEquals(
        base.selected(Vector(entry), 1001, env, limit)._1.map(_.admitted.read.id),
        Vector(id)
      )
    }
    // a candidate the rules refuse now, its input spent: left out, not withheld
    val invalid = xyz.kd5ujc.scarab.node.mempool.ConwayEntries.held(
      xyz.kd5ujc.scarab.node.mempool.TxKit.pay(9)._1,
      0
    )
    assertEquals(
      base.selected(Vector(invalid), 1001, xyz.kd5ujc.scarab.node.mempool.TxKit.env, limit),
      (Vector.empty, Vector.empty)
    )
  }

  test("cancelling key persistence releases the key lock and remains cancellation") {
    val p = pool(kesStart = 50)
    withHandle {
      for
        entered <- Deferred[IO, Unit]
        released <- Deferred[IO, Unit]
        keys = new HotKeySource[IO]:
          def read = HotKeySource.reading(IO.pure(Left(unreadable)))
          def persist(key: KesSigningKey) =
            (entered.complete(()) *> IO.never[Persisted]).guarantee(released.complete(()).void)
        h <- harness(p, ledgerWith(p, 1), source = Some(keys))
        fiber <- h.forger.step(5100).start
        _ <- entered.get.timeout(3.seconds)
        _ <- fiber.cancel
        outcome <- fiber.join
        _ <- released.get.timeout(3.seconds)
        blocked <- Forger.scoped(h.forger.hot.locked(_ => IO.unit)).timeout(3.seconds)
        events <- h.seen
      yield
        assertEquals(blocked, Left(Fatal.Internal(ForgeError.KesUpdateInterrupted)))
        assertEquals(outcome, Outcome.canceled[IO, Throwable, Either[Fatal, Unit]])
        assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]))
        assert(!events.exists(_.isInstanceOf[ForgeEvent.KesPersistFailed]))
    }
  }

  test(
    "a random source that threw under the JVM's KES leaf or VRF prover stops the node; a signature none of the leaf's attempts gave ends the slot"
  ) {
    import xyz.kd5ujc.scarab.crypto.pq.{PqKesKey, PqVrfKey}
    import xyz.kd5ujc.scarab.crypto.pq.jvm.{FnDsaLeafSigner, FnDsaSign}
    val thrown = new java.security.ProviderException("no entropy")
    val drawn = PqKesKey.Failure.Jvm(FnDsaLeafSigner.Refusal.Entropy(thrown))
    assertEquals(
      HotKeys.infrastructureFailure(ForgeError.KesEvolution(drawn)),
      Some(Fatal.Defect(thrown))
    )
    assertEquals(
      HotKeys.infrastructureFailure(ForgeError.KesKey("kes", drawn)),
      Some(Fatal.Defect(thrown))
    )
    assertEquals(
      HotKeys.infrastructureFailure(ForgeError.VrfProof(PqVrfKey.Failure.Entropy(thrown))),
      Some(Fatal.Defect(thrown))
    )
    val unsigned = PqKesKey.Failure.Jvm(FnDsaLeafSigner.Refusal.Sign(FnDsaSign.Refusal.NoSignature))
    assertEquals(HotKeys.infrastructureFailure(ForgeError.KesEvolution(unsigned)), None)
  }

  test("a JDK without SHA-512, and a read of the key files that threw, stop the node as defects") {
    val refusal = new java.security.NoSuchAlgorithmException("no SHA-512 here")
    val kesKey = ForgeError.KesKey("kes", Sum6KesSigning.Failure.Sha512Unavailable(refusal))
    assertEquals(HotKeys.infrastructureFailure(kesKey), Some(Fatal.Defect(refusal)))
    assertEquals(HotKeys.reloadFailure(kesKey), Some(Fatal.Defect(refusal)))
    val broken = new IllegalStateException("a reader that threw")
    assertEquals(
      HotKeys.infrastructureFailure(ForgeError.KeyFilesDefect(broken)),
      Some(Fatal.Defect(broken))
    )
    // a KES key that is only damaged is still the files' refusal, not a defect
    assertEquals(
      HotKeys.infrastructureFailure(ForgeError.KesKey("kes", Sum6KesSigning.Failure.Forgotten)),
      None
    )
  }
