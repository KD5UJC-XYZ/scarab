// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.LeiosHeaderChain
import xyz.kd5ujc.scarab.consensus.state.ProtocolState
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.ledger.{Block, Header, LeiosHeader, PraosHeader}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.HfcHeader
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate

/** The header rules over the first 1,100 headers of the public Leios testnet as restarted on
  * 2026-10-18, from its genesis (`fixtures/leios/testnet/headers-from-origin.tsv`; provenance in
  * `fixtures/leios/README.md`), each read by its era as the testnet's build reads it
  * ([[LeiosHeader.byEra]]; every one is a Dijkstra Leios header): epoch 0 and the start of epoch 1,
  * all led by the one pool the genesis seats, whose stake is the whole of the distribution. Every
  * operational certificate, KES signature and VRF proof is verified, under epoch nonces evolved
  * from the hash of the Shelley genesis file, and every header's leader value is compared with the
  * pool's threshold. These historical headers use the hash of the whole original encoding. The W49
  * case uses the signed Conway-to-Dijkstra devnet chain and its own genesis.
  */
class LeiosHeaderChainSuite extends munit.CatsEffectSuite:
  private val dir = Path.of("fixtures", "leios", "testnet")

  private val setup: NodeSetup =
    RecordedLeiosSetup
      .fromConfigFile(dir.resolve("config").resolve("config.json"))
      .fold(e => fail(e.message), identity)
  private val config = setup.praos
  private val stake =
    LeiosHeaderChain.StakePolicy(
      setup.mirrorStart
        .ledger(None)
        .toOption
        .flatten
        .fold(fail("the start state has no ledger state")) { case InEra.Of(_, l) =>
          l.leaderPools(nextEpoch = false)
        },
      LeiosHeaderChain.GenesisEpochs
    )
  // the chain starts in Dijkstra: the checker's own initialisation, as `LeiosCheckMain` runs it
  private val initial = LeiosHeaderChain
    .initial(setup.mirrorStart.protocol)
    .fold(e => fail(e.toString), identity)

  /** The original testnet hashed the complete serialized header. Preserve its signed predecessor
    * and KES bytes and derive this historical point from the original before using the unchanged
    * Praos validation rules. W49's production decoder derives its own hash from the body and raw
    * KES signature (cardano-ledger `7e72138b`, `Cardano/Protocol/Leios/BlockHeader.hs:237-252`).
    */
  private def historical(raw: Bytes): PraosHeader[Dijkstra] =
    val h = LeiosHeader.decode(raw).fold(e => fail(e.message), identity)
    h.copy(hash = Blake2b.hash256.hash(raw)).asPraosHeader

  private val headers: Vector[PraosHeader[Dijkstra]] =
    Files
      .readAllLines(dir.resolve("headers-from-origin.tsv"))
      .asScala
      .toVector
      .filterNot(l => l.startsWith("#") || l.isEmpty)
      .map { l =>
        val row = l.split('\t')
        val envelope = Bytes.fromHex(row(4)).fold(e => fail(e.message), identity)
        HfcHeader.decode(envelope) match
          case Right(dijkstra: HfcHeader.Dijkstra) =>
            val header = historical(dijkstra.raw)
            assertEquals(header.hash.hex, row(3))
            header
          case other => fail(other.toString)
      }

  private def run(
      hs: Vector[PraosHeader[Dijkstra]],
      from: LeiosHeaderChain.State = initial
  ): Either[(Int, LeiosHeaderChain.Fault), LeiosHeaderChain.State] =
    @tailrec def go(
        i: Int,
        s: LeiosHeaderChain.State
    ): Either[(Int, LeiosHeaderChain.Fault), LeiosHeaderChain.State] =
      if i >= hs.size then Right(s)
      else
        LeiosHeaderChain.step(config, stake)(s, hs(i)) match
          case Left(f)  => Left(i -> f)
          case Right(n) => go(i + 1, n)
    go(0, from)

  private def corrupt(raw: Bytes, at: Int): PraosHeader[Dijkstra] =
    val bit = Bytes(Vector((raw.toArray(at) ^ 1).toByte))
    historical(raw.take(at) ++ bit ++ raw.drop(at + 1))

  test(
    "the node setup reads the genesis: Praos parameters, one seated pool, the hash of the file"
  ) {
    assertEquals(config.slotsPerKesPeriod, BigInt(129600))
    assertEquals(config.maxKesEvolutions, BigInt(62))
    assertEquals(config.geometry.epochSize, BigInt(21600))
    assertEquals(stake.genesis.stake.size, 1)
    assertEquals(stake.genesis.total, BigInt(900000000)) // the delegated funds of `extraConfig`
    assertEquals(
      setup.identity.shelleyGenesis.hex,
      "d1b19e006c1198fb7ac9d53073c1a9f77acb1a9474c92310006ae4418290cda3"
    ) // the ShelleyGenesisHash of the published config.json
  }

  test("all 1,100 historical headers from Origin validate with their original point hashes") {
    run(headers) match
      case Right(s) =>
        assertEquals(s.length, 1100L)
        assertEquals(s.leadership, LeiosHeaderChain.Leadership(threshold = 1100, unchecked = 0))
        assertEquals(s.tip.map(_.blockNo), Some(BigInt(1099)))
        // the headers cross the first epoch boundary (slot 21,600), so the nonces evolved once
        assertEquals(s.protocol.epoch, BigInt(1))
        assertNotEquals(s.protocol.epochNonce, initial.protocol.epochNonce)
      case Left((i, f)) => fail(s"header $i: $f")
  }

  test("the W49 signed chain validates from its own Conway genesis through its Dijkstra boundary") {
    val dir = Path.of("fixtures", "dijkstra-devnet-w49")
    val setup = NodeSetup
      .fromDirectory(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios)(dir.resolve("genesis"))
      .fold(e => fail(e.message), identity)
    val from =
      LeiosHeaderChain.initial(setup.mirrorStart.protocol).fold(e => fail(e.toString), identity)
    val pools = setup.mirrorStart.ledger(None).toOption.flatten.fold(fail("no genesis ledger")) {
      case InEra.Of(_, l) => l.leaderPools(nextEpoch = false)
    }
    val stake = LeiosHeaderChain.StakePolicy(pools, LeiosHeaderChain.GenesisEpochs)
    val rows = Files.readAllLines(dir.resolve("blocks.tsv")).asScala.toVector.drop(1)
    val chain = rows.map { line =>
      val row = line.split('\t')
      val block = Bytes.fromHex(row(4)).fold(e => fail(e.message), identity)
      val h = Block
        .decode(block, setup.praos.geometry.byron.epochSlots)
        .fold(e => fail(e.message), _.header)
      assertEquals(h.hash.hex, row(3))
      h match
        case s: Header.Shelley =>
          PraosHeader.fromShelley(s).getOrElse(fail("expected Praos header"))
        case _ => fail("expected Shelley-based block")
    }
    def step(s: LeiosHeaderChain.State, h: PraosHeader.InPraosEra) = h match
      case PraosHeader.InPraosEra.Of(header) => LeiosHeaderChain.step(setup.praos, stake)(s, header)
    val states = chain.scanLeft(from)((s, h) => step(s, h).fold(e => fail(e.toString), identity))
    assertEquals(states.last.leadership, LeiosHeaderChain.Leadership(49, 0))
    assertEquals(states.last.tip.map(_.blockNo), Some(BigInt(48)))
    assertEquals(states(36).protocol.epoch, BigInt(0))
    assertEquals(states(37).protocol.epoch, BigInt(1))
    assertNotEquals(states(36).protocol.epochNonce, states(37).protocol.epochNonce)
    assert(
      step(states(36), chain(37)).left
        .exists(_.isInstanceOf[LeiosHeaderChain.Fault.PrevHashDiffers])
    )
    assert(
      step(states(37), chain(36)).left
        .exists(_.isInstanceOf[LeiosHeaderChain.Fault.PrevHashDiffers])
    )
  }

  test("a chain from another genesis hash fails at the first VRF proof") {
    val other = LeiosHeaderChain
      .initial(ProtocolState.initial(Era.Conway, Bytes(Vector.fill(32)(7.toByte))))
      .fold(e => fail(e.toString), identity)
    run(headers.take(3), other) match
      case Left(
            (0, LeiosHeaderChain.Fault.Praos(_: xyz.kd5ujc.scarab.ledger.PraosError.VrfRejected))
          ) =>
        ()
      case other => fail(other.toString)
  }

  test("a missing header, a repeated header and a swapped pair break the chain link") {
    assertEquals(
      run(headers.take(2) ++ headers.drop(3).take(2)).left.map(_._2),
      Left(
        LeiosHeaderChain.Fault.PrevHashDiffers(Some(headers(1).hash), headers(3).prevHash)
      )
    )
    assert(
      run(headers.take(2) :+ headers(1)).left
        .exists(_._2.isInstanceOf[LeiosHeaderChain.Fault.PrevHashDiffers])
    )
    assert(run(Vector(headers(1), headers(0))) match {
      case Left((_, LeiosHeaderChain.Fault.PrevHashDiffers(None, Some(_)))) => true
      case _                                                                => false
    })
    assertEquals(
      run(headers.drop(1).take(1)).left.map(_._2),
      Left(LeiosHeaderChain.Fault.PrevHashDiffers(None, headers(1).prevHash))
    )
  }

  test(
    "a flipped bit in the KES signature, the VRF proof or the certificate is refused by the Praos rules"
  ) {
    val h = headers(5)
    val raw = h.raw
    // locate the fields by their bytes in the encoding
    val kes = raw.size - 448
    val proof = h.vrfCert.proof
    val vrfProof = raw.hex.indexOf(proof.hex) / 2
    val sigma = raw.hex.indexOf(h.opCert.sigma.hex) / 2
    Vector("KES" -> (kes + 3), "VRF" -> (vrfProof + 7), "opcert" -> (sigma + 9)).foreach {
      (what, at) =>
        val bad = corrupt(raw, at)
        val prefix = headers.take(5)
        run(prefix :+ bad) match
          case Left((5, LeiosHeaderChain.Fault.Praos(_))) => ()
          case other                                      => fail(s"$what: $other")
    }
  }

  test("a header in the wrong slot is refused: the VRF input is the slot") {
    val h = headers(5)
    val moved = PraosHeader
      .fromShelley(h.header.copy(era = Era.Dijkstra, slot = h.slot + 1), ShelleyBasedEra.SDijkstra)
      .getOrElse(fail("expected PraosHeader"))
    // the Praos view holds the decoded fields, so the signed bytes and the VRF input now disagree
    assert(run(headers.take(5) :+ moved) match {
      case Left(
            (
              _,
              LeiosHeaderChain.Fault.Praos(
                xyz.kd5ujc.scarab.ledger.PraosError
                  .VrfRejected(PraosVrfCertificate.Result.ProofRejected(_))
              )
            )
          ) =>
        true
      case _ => false
    })
  }

  test("a block number that does not follow, and a slot that does not advance, are typed") {
    val h = headers(2)
    val badBlockNo = PraosHeader
      .fromShelley(
        h.header.copy(era = Era.Dijkstra, blockNo = BigInt(9)),
        ShelleyBasedEra.SDijkstra
      )
      .getOrElse(fail("expected PraosHeader"))
    val badSlot = PraosHeader
      .fromShelley(
        h.header.copy(era = Era.Dijkstra, slot = headers(1).slot),
        ShelleyBasedEra.SDijkstra
      )
      .getOrElse(fail("expected PraosHeader"))
    assertEquals(
      run(headers.take(2) :+ badBlockNo).left.map(_._2),
      Left(LeiosHeaderChain.Fault.BlockNumberNotSuccessor(BigInt(2), BigInt(9)))
    )
    assertEquals(
      run(headers.take(2) :+ badSlot).left.map(_._2),
      Left(LeiosHeaderChain.Fault.SlotNotAfterTip(headers(1).slot, headers(1).slot))
    )
  }

  test("LeiosHeaderChain.initial rejects PBFT state and translates TPraos state") {
    val pbft = ProtocolState(
      xyz.kd5ujc.scarab.consensus.state.ChainDepState
        .PBft(xyz.kd5ujc.scarab.consensus.state.PBftState.empty),
      xyz.kd5ujc.scarab.consensus.state.ProtocolExtras(0, xyz.kd5ujc.scarab.ledger.Nonce.Neutral)
    )
    assertEquals(
      LeiosHeaderChain.initial(pbft),
      Left(
        LeiosHeaderChain.InitialError
          .UnsupportedProtocol(xyz.kd5ujc.scarab.ledger.HeaderProtocolKind.PBft)
      )
    )

    val byronConfig = Path.of("fixtures", "eras", "genesis", "configuration.yaml")
    val missingHeaders = Path.of("fixtures", "leios", "does-not-exist-headers.gz")
    assertEquals(
      xyz.kd5ujc.scarab.node.tools.LeiosCheckMain.check(missingHeaders, byronConfig, None),
      Left(
        xyz.kd5ujc.scarab.node.tools.LeiosCheckMain.SetupError.InitialProtocol(
          LeiosHeaderChain.InitialError
            .UnsupportedProtocol(xyz.kd5ujc.scarab.ledger.HeaderProtocolKind.PBft)
        )
      )
    )

    assertEquals(headers.head.eraWitness, ShelleyBasedEra.SDijkstra)
    assertEquals(headers.head.era, Era.Dijkstra)
    assertEquals(headers.head.header.era, Era.Dijkstra)

    val tpraos = ProtocolState.initial(Era.Shelley, Bytes(Vector.fill(32)(5.toByte)))
    val translated = LeiosHeaderChain.initial(tpraos).fold(e => fail(e.toString), identity)
    assertEquals(translated.protocol.epochNonce, tpraos.epochNonce)
    assertEquals(translated.protocol.praos.previousEpochNonce, tpraos.epochNonce)
  }

  test("LeiosCheckMain CLI refuses Byron-origin setup with PBFT before opening missing headers") {
    import cats.effect.ExitCode

    val byronConfig = Path.of("fixtures", "eras", "genesis", "configuration.yaml")
    val missingHeaders = Path.of("fixtures", "leios", "does-not-exist-headers.gz")
    xyz.kd5ujc.scarab.node.tools.LeiosCheckMain
      .run(List("check", "--headers", missingHeaders.toString, "--config", byronConfig.toString))
      .map(code => assertEquals(code, ExitCode.Error))
  }

  test("LeiosHeaderChain.step applies 3k/f window for Babbage headers vs 4k/f for Conway") {
    import java.time.Instant
    import xyz.kd5ujc.scarab.consensus.Praos
    import xyz.kd5ujc.scarab.consensus.PraosConfig
    import xyz.kd5ujc.scarab.crypto.Blake2b
    import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
    import xyz.kd5ujc.scarab.crypto.vrf.{Draft03Prover, PraosLeaderThreshold as Leader}
    import xyz.kd5ujc.scarab.ledger.{
      EpochGeometry,
      Header,
      HeaderVrf,
      PoolDistribution,
      TestGeometry,
      TestLedger,
      VrfCert
    }

    val geom = EpochGeometry(
      Instant.EPOCH,
      1000,
      TestGeometry.slots(100),
      TestGeometry.k(2),
      TestGeometry.f("0.5")
    )
    val cfg = PraosConfig(geom, 100, 62, Leader.Fraction.checked(1, 2).toOption.get)
    val genesisHash = Bytes(Vector.fill(32)(11.toByte))
    val startState = LeiosHeaderChain
      .initial(ProtocolState.initial(Era.Conway, genesisHash))
      .fold(e => fail(e.toString), identity)
    // genesisEpochs = 0 uses StakeView.Unknown so any valid VRF+KES passes regardless of leader draw
    val stakeUnknown = LeiosHeaderChain.StakePolicy(
      PoolDistribution.empty,
      genesisEpochs = BigInt(0)
    )
    val cold = TestLedger.key()
    val kes = Sum6KesSigning.generate(Bytes(Vector.fill(32)(13.toByte))).toOption.get
    val vrfSk = Draft03Prover.SigningKey.fromSeed(Bytes(Vector.fill(32)(17.toByte))).toOption.get
    def be8(n: Long) = Array.tabulate[Byte](8)(i => (n >> (8 * (7 - i))).toByte)
    val opSignable = Bytes.fromArray(kes.verificationKey.toArray ++ be8(0) ++ be8(0))
    val oc = Header.OpCert(kes.verificationKey, 0, 0, cold.sign(opSignable))
    val slot86 = BigInt(86)
    val alpha = Praos
      .vrfInput(startState.protocol.epochNonce, slot86)
      .flatMap(PraosVrfCertificate.alpha)
      .fold(e => fail(e.toString), identity)
    val proved = vrfSk.prove(alpha).fold(e => fail(e.toString), identity)
    val vrfCert = VrfCert(proved.output, proved.proof)
    val body = Bytes(Vector.fill(32)(23.toByte))
    val kesSig = kes.sign(body).fold(e => fail(e.toString), identity)
    val wire = Header.Shelley(
      era = Era.Babbage,
      raw = body,
      signable = body,
      hash = Blake2b.hash256.hash(body),
      blockNo = BigInt(0),
      slot = slot86,
      prevHash = None,
      issuerVkey = cold.vkey,
      vrfVkey = vrfSk.publicKey,
      vrf = HeaderVrf.Praos(vrfCert),
      bodySize = BigInt(0),
      bodyHash = Bytes.empty,
      opCert = oc,
      protocolVersion = (8, 0),
      kesSignature = kesSig
    )
    val babbageHeader =
      PraosHeader
        .fromShelley(wire, ShelleyBasedEra.SBabbage)
        .getOrElse(fail("expected Babbage PraosHeader"))
    val conwayHeader =
      PraosHeader
        .fromShelley(wire.copy(era = Era.Conway), ShelleyBasedEra.SConway)
        .getOrElse(fail("expected Conway PraosHeader"))

    // Slot 86 in epoch [0, 100): 86 + 12 (3k/f) = 98 < 100 => Babbage updates candidateNonce;
    // 86 + 16 (4k/f) = 102 >= 100 => Conway freezes candidateNonce.
    val afterBabbage = LeiosHeaderChain
      .step(cfg, stakeUnknown)(startState, babbageHeader)
      .fold(f => fail(s"Babbage step failed: $f"), identity)
    val afterConway = LeiosHeaderChain
      .step(cfg, stakeUnknown)(startState, conwayHeader)
      .fold(f => fail(s"Conway step failed: $f"), identity)

    assertEquals(
      afterBabbage.protocol.praos.candidateNonce,
      afterBabbage.protocol.praos.evolvingNonce
    )
    assertNotEquals(
      afterBabbage.protocol.praos.candidateNonce,
      startState.protocol.praos.candidateNonce
    )
    assertEquals(
      afterConway.protocol.praos.candidateNonce,
      startState.protocol.praos.candidateNonce
    )
  }
end LeiosHeaderChainSuite
