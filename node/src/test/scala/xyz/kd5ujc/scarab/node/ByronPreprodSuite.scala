// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.consensus.{BlockRef, ByronForecast, FollowerEvent, ShelleyEntry}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.InEra
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.{Block, BlockFailure, Header}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.consensus.ByronRules
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronSignatureCensus, ByronVersion}
import cats.effect.IO
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.ByronChainError
import xyz.kd5ujc.scarab.ledger.byron.ByronError

/** The whole Byron era of the public preprod testnet (45 main blocks and the epoch 0 boundary
  * block, `fixtures/preprod`) and the first Shelley blocks, replayed from the genesis files and the
  * node configuration of the network: the chain has no `TestShelleyHardForkAtEpoch`, so the epoch
  * in which it enters Shelley is derived from the Byron update proposals, votes and endorsements
  * the blocks carry.
  */
class ByronPreprodSuite extends CatsEffectSuite:
  private val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(Path.of("fixtures/preprod/genesis"))
      .fold(e => fail(e.message), identity)

  private val raws: Vector[Bytes] =
    Files
      .readAllLines(Path.of("fixtures/preprod/blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))

  private val blocks: Vector[Block] =
    raws.map(Block.decode(_, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity))

  private val byronCount = blocks.count(_.era == Era.Byron)

  private def ref(i: Int): BlockRef =
    BlockRef(
      blocks(i).header.slot,
      blocks(i).header.hash,
      blocks(i).header.blockNo,
      blocks(i).header.isBoundary
    )

  private def step(state: MirrorState, i: Int): Either[BlockFailure, MirrorState] =
    MirrorSteps.block(setup, state, blocks(i).header, raws(i))

  private lazy val states: Vector[MirrorState] =
    blocks.indices.foldLeft(Vector(setup.mirrorStart)) { (acc, i) =>
      step(acc.last, i).fold(
        f =>
          fail(
            s"block $i (${blocks(i).era}, slot ${blocks(i).header.slot}) rejected by ${f.rule.name}: ${f.reason}"
          ),
        acc :+ _
      )
    }

  test("the configuration fixes neither the Byron epoch length nor the Shelley epoch") {
    assertEquals(setup.config.firstShelleyEpoch, None)
    assert(setup.geometry.byron.derived)
    // epoch length from the Byron genesis (k = 2160), not a default
    assertEquals(setup.geometry.byron.epochSlots, BigInt(2160) * 10)
    assertEquals(setup.byronRules.get.configuredShelleyEpoch, None)
    assertEquals(setup.byronRules.get.signatureThreshold, 0.22)
    assert(setup.byronRules.get.ledger.requiresNetworkMagic)
  }

  test("Byron slots come from the genesis epoch length: the first block of epoch 1 is slot 10k") {
    val first = blocks(11).header.asInstanceOf[Header.Byron]
    assertEquals((first.epoch, first.slotInEpoch), (BigInt(1), BigInt(0)))
    assertEquals(first.slot, BigInt(2160) * 10)
    // read with another epoch length the same bytes land on another slot
    val other = Block.decode(raws(11), BigInt(50)).toOption.get.header
    assertEquals(other.slot, BigInt(50))
  }

  test("the capture is the epoch 0 boundary block, 45 main blocks, then Shelley blocks") {
    assertEquals(byronCount, 46)
    assert(blocks.take(46).forall(_.era == Era.Byron))
    assert(blocks.drop(46).forall(_.era == Era.Shelley))
    assert(blocks.head.header.isBoundary)
    assertEquals(blocks.head.header.prevHash, setup.origin)
  }

  test("every signature of preprod's Byron era is accepted, by both verification profiles") {
    val ledger = setup.byronRules.fold(fail("no Byron rules"))(_.ledger)
    val byronBlocks = blocks.collect { case b: Block.Byron => b }
    val signed = ByronSignatureCensus.genesis(ledger.magic, ledger.genesis.delegations) ++
      ByronSignatureCensus.all(ledger.magic, byronBlocks).fold(e => fail(e.toString), identity)
    val counts = signed.groupMapReduce(_.kind)(_ => 1)(_ + _)
    signed.foreach(s => assert(s.byron && s.strict, s.kind.toString))
    assertEquals(
      counts,
      Map(
        ByronSignatureCensus.Kind.GenesisCertificate -> 7,
        ByronSignatureCensus.Kind.Header -> 45,
        ByronSignatureCensus.Kind.Proposal -> 2,
        ByronSignatureCensus.Kind.Vote -> 14
      )
    )
  }

  test("every Byron block is accepted: signatures, delegation, PBFT window, body proofs, ledger") {
    assertEquals(states.size, blocks.size + 1)
    val epochs = blocks.indices.flatMap { i =>
      NodeRules.observe(setup.geometry)(states(i), states(i + 1), ref(i)).collect {
        case e: FollowerEvent.ByronEpochValidated => e
      }
    }
    assertEquals(epochs.map(_.epoch).toVector, Vector(BigInt(0), BigInt(1), BigInt(2), BigInt(3)))
    // every main block verified, on the round-robin schedule, with no transaction on this chain
    assertEquals(epochs.map(_.boundary).sum + epochs.map(_.verified).sum, 46L)
    assertEquals(epochs.map(_.verified).sum, 45L)
    assertEquals(epochs.map(_.offSchedule).sum, 0L)
    assertEquals(epochs.map(_.txs).sum, 0L)
  }

  test("the update proposals of the chain make the protocol 1.0.0 and then 2.0.0, a candidate") {
    val versions =
      (0 to byronCount).flatMap(i => states(i).consensus.byron.ledger.map(_.update.adoptedVersion))
    assertEquals(versions.head, ByronVersion.zero)
    assertEquals(
      versions.distinct,
      Vector(ByronVersion.zero, ByronVersion.from(1, 0, 0).fold(e => fail(e.message), identity))
    )
    val last = states(byronCount).consensus.byron.ledger.get
    assertEquals(
      last.update.candidates.map(_.version),
      Vector(ByronVersion.from(2, 0, 0).fold(e => fail(e.message), identity))
    )
  }

  test("the transition to Shelley is derived from the update state: epoch 4, as on the network") {
    val last = states(byronCount).consensus.byron.ledger.get
    assertEquals(ByronLedger.transition(setup.byronRules.get.ledger, last), Some(BigInt(4)))
    assertEquals(states.last.consensus.byron.firstShelleyEpoch, Some(BigInt(4)))
    assertEquals(states.last.consensus.byron.ledger, None)
    assertEquals(states(byronCount + 1).ledgerEpoch, BigInt(4))
    assertEquals(
      states.last.geometry(setup.geometry).firstShelleySlot,
      BigInt(4) * setup.geometry.byron.epochSlots
    )
  }

  test(
    "the Shelley ledger starts from the Byron UTxO; the zero-lovelace genesis outputs are dropped"
  ) {
    val after = states(byronCount + 1)
    // Eight genesis balances, seven of them zero lovelace: the ledger's Byron to Shelley translation
    // (`translateUTxOByronToShelley`) drops those, as the Haskell node does on Preview.
    assertEquals(after.utxo.size, 1)
    val byronTotal = states(byronCount).consensus.byron.ledger.get.utxo.values.map(_.value).sum
    assertEquals(after.utxo.coin, byronTotal)
    val reserves = MirrorSteps
      .ledger(after)
      .flatMap { case InEra.Of(_, l) => l.scalars.toOption.map(_.chainAccount.reserves.value) }
    assertEquals(reserves, Some(setup.genesis.maxLovelaceSupply.toBigInt - byronTotal))
  }

  test("the era entered is Shelley at epoch 4, observed once") {
    val seen = blocks.indices.flatMap { i =>
      NodeRules.observe(setup.geometry)(states(i), states(i + 1), ref(i)).collect {
        case FollowerEvent.EraEntered(from, to, _, epoch) => (from, to, epoch)
      }
    }
    assertEquals(
      seen.toVector,
      Vector((None, Era.Byron, BigInt(0)), (Some(Era.Byron), Era.Shelley, BigInt(4)))
    )
  }

  test("a Shelley block before the Byron ledger has decided on the transition is refused") {
    val early = states(30) // protocol 2.0.0 is proposed but not yet a stable candidate
    val result = step(early, byronCount)
    assert(
      result match {
        case Left(BlockFailure.TransitionUndecided(Era.Shelley)) => true
        case _                                                   => false
      },
      result.toString
    )
  }

  test("a configured Shelley epoch overrides the derivation, and Byron blocks end there") {
    val later = setup.byronRules.map(_.copy(configuredShelleyEpoch = Some(BigInt(5))))
    val firstShelley = MirrorSteps.block(
      setup,
      states(byronCount),
      blocks(byronCount).header,
      raws(byronCount),
      byron = later
    )
    // the block lies in epoch 4, before the configured epoch 5
    assert(
      firstShelley match {
        case Left(BlockFailure.ShelleyBeforeTransition(_, _, _)) => true
        case _                                                   => false
      },
      firstShelley.toString
    )
    val earlier = setup.byronRules.map(_.copy(configuredShelleyEpoch = Some(BigInt(2))))
    val lastByron =
      MirrorSteps.block(setup, states(30), blocks(30).header, raws(30), byron = earlier)
    assert(
      lastByron match {
        case Left(BlockFailure.ByronAfterTransition(_, _)) => true
        case _                                             => false
      },
      lastByron.toString
    )
  }

  test("a first Shelley epoch outside Word64 never reaches the hand-over: the header precedes it") {
    // the hand-over converts the first epoch to an `EpochNo`: a block's entry makes this check
    // before it, and a header's forecast stays in Byron before the first Shelley slot, which is
    // what `SessionEnd`'s `StateFaultInHeader` rests on
    val byronState = states(byronCount).consensus.byron
    val header = blocks(byronCount).header match
      case h: Header.Shelley => h
      case other             => fail(s"not a Shelley header: $other")
    val last = header.copy(slot = BigInt(2).pow(64) - 1)
    for
      first <- List(BigInt(2).pow(64), BigInt(-1))
      shelley <- List(header, last)
    do
      val rules = setup.byronRules.map(_.copy(configuredShelleyEpoch = Some(first)))
      val entry = ShelleyEntry.of(
        byronState.firstShelleyEpoch,
        byronState.ledger,
        shelley,
        setup.praos,
        setup.globals,
        rules
      )
      assert(
        entry.left.exists(_.isInstanceOf[BlockFailure.ShelleyBeforeTransition]),
        s"first $first, slot ${shelley.slot}: $entry"
      )
    val forecast = for
      byron <- setup.byronRules
      ledger <- byronState.ledger
    yield ByronForecast.at(
      setup.praos.geometry,
      byron.copy(configuredShelleyEpoch = Some(BigInt(2).pow(64))),
      ledger,
      last.slot
    )
    assertEquals(forecast.map(_.era), Some(Era.Byron))
  }

  test("the header and body of a Byron block are bound: a changed update payload is refused") {
    val i = 23 // the block carrying the version 2.0.0 proposal and its votes
    val b = blocks(i).asInstanceOf[Block.Byron]
    val raw = raws(i)
    val at = raw.size - 70 // inside the update payload's signatures
    val bad = Bytes(raw.value.updated(at, (raw.value(at) ^ 1).toByte))
    val result = MirrorSteps.block(setup, states(i), b.header, bad)
    assert(
      result match {
        case Left(BlockFailure.Byron(ByronChainError.Ledger(ByronError.ProofMismatch(_)))) => true
        case _                                                                             => false
      },
      result.toString
    )
  }

  test(
    "the Byron state, and the Shelley state after the hand-over, survive a snapshot round trip"
  ) {
    given cats.mtl.Ask[IO, xyz.kd5ujc.scarab.consensus.state.ConsensusMirrorEnv] =
      setup.mirrorAsk(IO.pure(Map.empty))
    val format = xyz.kd5ujc.scarab.storage.SnapshotV10.format[IO](
      xyz.kd5ujc.scarab.storage.SnapshotCheck.Full,
      xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout.Release11_1
    )
    Vector(1, 20, byronCount, byronCount + 5).traverse_ { i =>
      val state = states(i)
      for
        written <- format.encode(
          xyz.kd5ujc.scarab.storage
            .StateSnapshot(
              Some(ref(i - 1)),
              state,
              xyz.kd5ujc.scarab.storage.CheckpointBinding.Unbacked
            )
        )
        content = written.fold(r => fail(r.toString), identity)
        read <- format.decode(content)
        back = read.fold(e => fail(e.message), identity)
      yield
        assertEquals(back.anchor, Some(ref(i - 1)))
        assertEquals(back.state.consensus.byron, state.consensus.byron, s"state before block $i")
        assertEquals(back.state.utxo.size, state.utxo.size)
    }
  }

  test("PBFT is evaluated against the genesis keys in ascending hash order") {
    val keys = setup.byron.get.genesisKeys
    assertEquals(keys.size, 7)
    assertEquals(keys, keys.sortBy(_.hex))
    assertEquals(ByronRules.scheduledLeader(setup.byron.get, 7), keys(0))
    assertEquals(ByronRules.scheduledLeader(setup.byron.get, 13), keys(6))
  }
