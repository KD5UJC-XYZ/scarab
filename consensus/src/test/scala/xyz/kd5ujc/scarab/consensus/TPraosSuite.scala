// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.ledger.{Block, Genesis, TestGeometry}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.*
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState, TPraosState}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.ledger.{Header, LeaderCheck, LedgerView, Nonce, TPraosError, TPraosHeader}
import xyz.kd5ujc.scarab.ledger.{GenesisFile, GenesisSchema, GenesisState, PoolDistribution}
import xyz.kd5ujc.scarab.ledger.json.AesonFile
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, PraosVrfCertificate as Vrf}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** TPraos validation over the first 20 real Preview blocks (the oracle: a wrong nonce, seed or
  * overlay formula makes the VRF proofs fail).
  */
class TPraosSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Release11_1

  private val genesisFile = Path.of("fixtures/preview/genesis/shelley-genesis.json")
  private val genesisBytes = Files.readAllBytes(genesisFile)
  private val genesis = Genesis
    .shelley(
      AesonFile
        .read(Bytes.fromArray(genesisBytes))
        .flatMap(r => r.finish(r.json))
        .fold(e => fail(e.message), identity)
    )
    .fold(e => fail(e.message), identity)
  private val genDelegs = GenesisState.genDelegs(genesis.raw).fold(e => fail(e.message), identity)

  /** The ledger view of the genesis: its decentralisation parameter, a neutral extra entropy, its
    * genesis delegations and no pool.
    */
  private val view = LedgerView(
    GenesisSchema
      .ratio(GenesisFile.Shelley, xyz.kd5ujc.scarab.ledger.json.BoundedRatio.Unit)(
        genesis.raw.hcursor.downField("protocolParams").downField("decentralisationParam"),
        Vector("protocolParams", "decentralisationParam")
      )
      .fold(e => fail(e.message), identity),
    Nonce.Neutral,
    genDelegs,
    PoolDistribution.empty
  )
  private val config = PraosConfig(
    genesis.geometry,
    genesis.slotsPerKesPeriod,
    genesis.maxKesEvolutions,
    Leader.Fraction.checked(1, 20).toOption.get
  )
  private val initial =
    ProtocolState.initial(Era.Shelley, Blake2b.hash256.hash(Bytes.fromArray(genesisBytes)))

  private val initialTPraos: TPraosState = initial.dep match
    case ChainDepState.TPraos(t) => t
    case other                   => fail(s"expected TPraosState, got $other")

  private val headers: Vector[TPraosHeader] =
    Files
      .readAllLines(Path.of("fixtures/preview/alonzo-first-20.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(Block.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: Block.Shelley =>
        TPraosHeader.fromShelley(b.header).getOrElse(fail(s"not TPraos header: ${b.header.era}"))
      }

  private def toTPraos(h: Header.Shelley): TPraosHeader =
    TPraosHeader.fromShelley(h).getOrElse(fail(s"not TPraos header: ${h.era}"))

  test("initial nonce is the Shelley genesis hash from the node config") {
    assertEquals(
      initial.epochNonce,
      Nonce.Hash(
        Bytes
          .fromHex("363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d")
          .toOption
          .get
      )
    )
  }

  test("the first 20 Preview headers validate as active overlay slots") {
    val (last, leaders) = headers.foldLeft((initialTPraos, Vector.empty[LeaderCheck])) {
      case ((s, acc), h) =>
        TPraos.update(s, h, view, config) match
          case Right(v) => (v.state, acc :+ v.leader)
          case Left(e)  => fail(s"block ${h.blockNo} slot ${h.slot}: $e")
    }
    assertEquals(leaders.size, 20)
    assert(leaders.forall(_.isInstanceOf[LeaderCheck.Overlay]), leaders.toString)
    assertEquals(
      last.chainDep.protocol.evolvingNonce == initialTPraos.chainDep.protocol.evolvingNonce,
      false
    )
    assert(last.chainDep.protocol.ocertCounters.nonEmpty)
    assertEquals(last.chainDep.labNonce, Nonce.Hash(headers.last.prevHash.get))
  }

  private def firstError(h: TPraosHeader, ledger: LedgerView = view) =
    TPraos.update(initialTPraos, h, ledger, config).left.toOption

  private def flip(b: Bytes, i: Int): Bytes =
    Bytes(b.value.updated(i, (b.value(i) ^ 1).toByte))

  test("flipping a leader VRF proof byte is a typed leader-VRF error") {
    val h = headers.head
    val bad = toTPraos(
      h.header.copy(vrf =
        xyz.kd5ujc.scarab.ledger.HeaderVrf.TPraos(
          h.nonceCert,
          h.leaderCert.copy(proof = flip(h.leaderCert.proof, 40))
        )
      )
    )
    assert(
      firstError(bad).exists(_.isInstanceOf[TPraosError.BadLeaderVrf]),
      firstError(bad).toString
    )
  }

  test("flipping a nonce VRF output byte is a typed nonce-VRF error") {
    val h = headers.head
    val bad = toTPraos(
      h.header.copy(vrf =
        xyz.kd5ujc.scarab.ledger.HeaderVrf.TPraos(
          h.nonceCert.copy(output = flip(h.nonceCert.output, 3)),
          h.leaderCert
        )
      )
    )
    assertEquals(firstError(bad), Some(TPraosError.BadNonceVrf(Vrf.Result.OutputMismatch)))
  }

  // A header decodes with a VRF output of any length (`OutputVRF`, #712); the reference refuses it
  // in `vrfChecks` (`TPraos/Rules/Overlay.hs:168-184`, cardano-ledger f649f975), the nonce
  // certificate before the leader one.
  test("a VRF output of another length is refused by the VRF checks, nonce first") {
    val h = headers.head
    val empty = h.nonceCert.copy(output = Bytes.empty)
    val longer = h.leaderCert.copy(output = h.leaderCert.output ++ Bytes(Vector(0.toByte)))
    assertEquals(
      firstError(
        toTPraos(h.header.copy(vrf = xyz.kd5ujc.scarab.ledger.HeaderVrf.TPraos(empty, longer)))
      ),
      Some(TPraosError.BadNonceVrf(Vrf.Result.Malformed(Vrf.Failure.ClaimedOutputLength(0))))
    )
    assertEquals(
      firstError(
        toTPraos(
          h.header.copy(vrf = xyz.kd5ujc.scarab.ledger.HeaderVrf.TPraos(h.nonceCert, longer))
        )
      ),
      Some(TPraosError.BadLeaderVrf(Vrf.Result.Malformed(Vrf.Failure.ClaimedOutputLength(65))))
    )
  }

  test("a block from the wrong genesis delegate in an active overlay slot is rejected") {
    val h = headers.head
    val rotated = genDelegs.keys.toVector.sortBy(_.hex)
    val values = rotated.map(genDelegs)
    val shifted = rotated.zip(values.tail :+ values.head).toMap
    val wrong = view.copy(genDelegs = shifted)
    assert(
      firstError(h, wrong).exists(_.isInstanceOf[TPraosError.WrongGenesisColdKey]),
      firstError(h, wrong).toString
    )
  }

  test("a block in a non-active overlay slot is rejected") {
    val h = toTPraos(headers.head.header.copy(slot = BigInt(7)))
    assertEquals(firstError(h), Some(TPraosError.NotActiveOverlaySlot(7)))
  }

  test("a tampered KES signature is a typed opcert error") {
    val h = headers.head
    val bad = toTPraos(h.header.copy(kesSignature = flip(h.kesSignature, 10)))
    assert(firstError(bad).exists(_.isInstanceOf[TPraosError.OCert]), firstError(bad).toString)
  }

  test("a VRF or certificate provider defect is no verdict, not a TPraos refusal (issue 393)") {
    import xyz.kd5ujc.scarab.ledger.{OCertError, ProviderDefect, Verdicts}
    import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
    val boom = new IllegalStateException("provider broke")
    val vrfDefect = new Verdicts:
      export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, witness}
      def tpraosVrf(alpha: Bytes, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
        Vrf.Result.InternalFailure(boom)
    assertEquals(
      TPraos.update(initialTPraos, headers.head, view, config.copy(verdicts = vrfDefect)),
      Left(ProviderDefect.VrfVerifier(Vrf.Result.InternalFailure(boom)))
    )
    val kesDefect = new Verdicts:
      export Verdicts.Direct.{keyHash, praosVrf, takePrepared, tpraosVrf, witness}
      def opCert(
          header: Header.Shelley,
          slotsPerKesPeriod: BigInt,
          maxKesEvolutions: BigInt
      ): Either[OCertError | ProviderDefect, Unit] =
        Left(ProviderDefect.Kes(Sum6Kes.Failure.Defect(boom)))
    assertEquals(
      TPraos.update(initialTPraos, headers.head, view, config.copy(verdicts = kesDefect)),
      Left(ProviderDefect.Kes(Sum6Kes.Failure.Defect(boom)))
    )
  }

  test("a non-overlay slot of an unregistered issuer is rejected before any crypto") {
    val decentralised = view.copy(d = Rational(0))
    assert(
      firstError(headers.head, decentralised).exists(_.isInstanceOf[TPraosError.VrfKeyUnknown]),
      firstError(headers.head, decentralised).toString
    )
  }

  test("overlay schedule: d = 1 owns every slot, every 20th active, round robin by sorted key") {
    val keys = genDelegs.keys.toVector.sortBy(_.hex)
    val one = Rational(1)
    assert((0 until 100).forall(s => TPraos.isOverlaySlot(0, one, s)))
    assertEquals(TPraos.overlayOwner(0, keys, one, TestGeometry.f("0.05"), 0), Some(keys(0)))
    assertEquals(TPraos.overlayOwner(0, keys, one, TestGeometry.f("0.05"), 20), Some(keys(1)))
    assertEquals(TPraos.overlayOwner(0, keys, one, TestGeometry.f("0.05"), 140), Some(keys(0)))
    assertEquals(TPraos.overlayOwner(0, keys, one, TestGeometry.f("0.05"), 21), None)
  }

  test("overlay schedule: d = 1/2 owns every other slot, active every 20th overlay slot") {
    val keys = genDelegs.keys.toVector.sortBy(_.hex)
    val half = Rational(1, 2)
    assertEquals((0 until 10).filter(s => TPraos.isOverlaySlot(0, half, s)), Vector(0, 2, 4, 6, 8))
    assertEquals(TPraos.overlayOwner(0, keys, half, TestGeometry.f("0.05"), 40), Some(keys(1)))
    assertEquals(TPraos.overlayOwner(0, keys, half, TestGeometry.f("0.05"), 20), None)
    assert(!TPraos.isOverlaySlot(0, Rational(0), 5))
  }

  test("a 512-bit leader value decides like the equivalent 256-bit one") {
    val f = Leader.Fraction.checked(1, 20).toOption.get
    val stake = Leader.Fraction.checked(1, 10).toOption.get
    for n <- Seq(0, 1, 5, 40, 90, 99) do
      val v256 = BigInt(n) * (Leader.Range / 100)
      val v512 = BigInt(n) * (Leader.Range512 / 100)
      assertEquals(Leader.check(v512, stake, f, Leader.Range512), Leader.check(v256, stake, f))
  }

  test("the translation to Praos sets the previous epoch nonce to the epoch nonce (Praos.hs:763)") {
    val tpraos = initial.copy(extras =
      initial.extras.copy(previousEpochNonce = Nonce.Hash(Bytes(Vector.fill(32)(7.toByte))))
    )
    val translated = tpraos.in(Era.Babbage)
    assertEquals(translated.view.previousEpochNonce, tpraos.view.epochNonce)
    assertEquals(translated.view.epochNonce, tpraos.view.epochNonce)
    // the state of a TPraos era stays TPraos's
    assertEquals(tpraos.in(Era.Alonzo), tpraos)
  }

  test("non-overlay TPraos retains threshold validation causes") {
    val h = headers.head
    val issuer = Blake2b.hash224.hash(h.issuerVkey)
    val vrf = Blake2b.hash256.hash(h.vrfVkey)
    val pools = PoolDistribution.empty.copy(
      Map(issuer -> PoolDistribution.Stake(Rational(1), 1)),
      Map(issuer -> vrf)
    )
    val staked = view.copy(d = Rational.zero, pools = pools)
    val active = Leader.Fraction.checked(0, 1).fold(e => fail(e.message), identity)
    assertEquals(
      TPraos.update(initialTPraos, h, staked, config.copy(activeSlotsCoeff = active)),
      Left(TPraosError.LeaderThreshold(Leader.Error.NonPositiveActiveSlotsCoefficient(0, 1)))
    )
  }

  test("a pool with a share of 0 leads where f is 1, and only there") {
    // the share of every pool where no stake is active; `checkLeaderNatValue` takes any when f is 1
    val h = headers.head
    val issuer = Blake2b.hash224.hash(h.issuerVkey)
    val pools = PoolDistribution.empty.copy(
      Map(issuer -> PoolDistribution.Stake.none),
      Map(issuer -> Blake2b.hash256.hash(h.vrfVkey))
    )
    val unstaked = view.copy(d = Rational.zero, pools = pools)
    val always = Leader.Fraction.checked(1, 1).fold(e => fail(e.message), identity)
    assert(
      TPraos.update(initialTPraos, h, unstaked, config.copy(activeSlotsCoeff = always)).isRight
    )
    assertEquals(
      TPraos.update(initialTPraos, h, unstaked, config).left.toOption,
      Some(TPraosError.LeaderValueTooBig(h.slot))
    )
    // the stored share elects, whatever the amount
    val almost = Leader.Fraction.checked(999999, 1000000).fold(e => fail(e.message), identity)
    val near = config.copy(activeSlotsCoeff = almost)
    val shared = pools.copy(stake = Map(issuer -> PoolDistribution.Stake(Rational(1), 0)))
    assert(TPraos.update(initialTPraos, h, unstaked.copy(pools = shared), near).isRight)
    assert(TPraos.update(initialTPraos, h, unstaked, near).isLeft)
  }

  test("wrong protocol state and header family fail to compile on TPraos.update") {
    val wrongStateCompile = compileErrors(
      """
      def check(
          p: xyz.kd5ujc.scarab.consensus.state.PraosState,
          h: xyz.kd5ujc.scarab.ledger.TPraosHeader,
          v: LedgerView,
          c: PraosConfig
      ) = TPraos.update(p, h, v, c)
      """
    )
    assert(wrongStateCompile.contains("Found:"), wrongStateCompile)
    val wrongHeaderCompile = compileErrors(
      """
      def check(
          t: xyz.kd5ujc.scarab.consensus.state.TPraosState,
          h: xyz.kd5ujc.scarab.ledger.PraosHeader[xyz.kd5ujc.scarab.ledger.state.Conway],
          v: LedgerView,
          c: PraosConfig
      ) = TPraos.update(t, h, v, c)
      """
    )
    assert(wrongHeaderCompile.contains("Found:"), wrongHeaderCompile)
  }
