// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import java.nio.file.{Files, Path}
import io.circe.{Decoder, Json}
import io.circe.parser.parse
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.*
import cats.data.NonEmptyChain
import xyz.kd5ujc.scarab.ledger.era.{EraCertsRun, EraTx, EraTxOut, PreConwayPool, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.DelegsEra
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoPredFailure,
  InjectShelleyUtxoFailure,
  LedgerMempoolEra,
  MaryUtxo,
  PoolEnv,
  ShelleyDelegsPredFailure,
  ShelleyDelplPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyUtxo,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  UtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.Test
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellStateCodecs
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyPoolPredFailure

import HaskellStateCodecs.given

/** Exact released native POOL outcomes and pre-Alonzo UTXO predicate bytes for #141. */
class RemainingPredicateReferenceSuite extends FunSuite:
  private given ProtVer = ProtVer(Word64.fromUnsigned(9), Word64.zero)
  private val dir = Path.of("fixtures/reference/remaining-predicates")
  private def rows(name: String): Vector[Json] =
    parse(Files.readString(dir.resolve(name)))
      .flatMap(_.as[Vector[Json]])
      .fold(e => fail(e.toString), identity)
  private def field[A: Decoder](row: Json, name: String): A =
    row.hcursor.get[A](name).fold(e => fail(e.toString), identity)
  private def hex(value: String): Bytes = Bytes.fromHex(value).fold(e => fail(e.toString), identity)
  private def params(value: String): PoolParams =
    summon[Codec[PoolParams]].decodeBytes(hex(value)).fold(e => fail(e.render), identity)
  private def poolState(value: String): PState =
    summon[Codec[PState]].decodeBytes(hex(value)).fold(e => fail(e.render), identity)

  test("native capture provenance binds the committed inputs, outputs and oracle sources") {
    val provenance = parse(Files.readString(dir.resolve("provenance.json")))
      .fold(e => fail(e.toString), identity)
    val files = field[Map[String, String]](provenance, "files")
    files.foreach { (name, expected) =>
      val actual = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(Files.readAllBytes(Path.of(name)))
        .map(b => f"${b & 0xff}%02x")
        .mkString
      assertEquals(actual, expected, name)
    }
    assertEquals(field[Boolean](provenance, "ruleSourcePatched"), false)
    assertEquals(
      field[String](provenance, "ledgerSourceCommit"),
      "f649f9751074d2ab3de033fc3912f29c9862c1f5"
    )
  }

  test(
    "native POOL reference agrees on all version gates, boundaries, re-registrations and complete failure lists"
  ) {
    val fixtures = rows("pool.json")
    assertEquals(fixtures.size, 43)
    fixtures.foreach { row =>
      val name = field[String](row, "name")
      val pp = TestLedger
        .params(field[Int](row, "major"))
        .copy(
          protocolMinor = field[BigInt](row, "minor"),
          minPoolCost = field[BigInt](row, "minCost"),
          poolDeposit = 0
        )
      val result = field[Json](row, "result")
      val empty = Empty.ledgerState[Conway](pp).cert.pState
      field[Int](row, "major") match
        case 2     => eraPool[Shelley](name, pp, empty, row, result)
        case 3     => eraPool[Allegra](name, pp, empty, row, result)
        case 4     => eraPool[Mary](name, pp, empty, row, result)
        case 5 | 6 => eraPool[Alonzo](name, pp, empty, row, result)
        case 7 | 8 => eraPool[Babbage](name, pp, empty, row, result)
        case _     => conwayPool(name, pp, empty, row, result)
    }
  }

  /** A row of a protocol version before Conway on Shelley's POOL of its era (`EraCertsRun.poolIn`,
    * `Shelley/Rules/Pool.hs`, cardano-ledger f649f975), at the root as the native harness applies
    * it, every failure accumulated: the reference's state, or each failure's bytes the reference's,
    * written as Conway's CERTS writes the same POOL failure (`8201 8202` before it, the shared POOL
    * encoding), and reaching clients in every Shelley-based era.
    */
  private def eraPool[E <: EraTag](
      name: String,
      pp: ProtocolParams,
      empty: PState,
      row: Json,
      result: Json
  )(using d: DelegsEra[E]): Unit =
    import xyz.kd5ujc.scarab.ledger.era.PoolCert as EraPoolCert
    import xyz.kd5ujc.scarab.ledger.era.rules.{ConwayCertPredFailure, ConwayCertsPredFailure}
    val env = PoolEnv[E](EpochNo.fromBigInt(5).fold(e => fail(s"$e"), identity), d.pparams(pp))
    def judge(state: PState, p: PoolParams) =
      EraCertsRun
        .poolIn[E](TestLedger.globals, env, state, EraPoolCert.RegPool(Build.stakePoolParams(p)))(
          using
          d.p,
          d.inject
        )
        .fold(e => fail(s"$name defect: $e"), identity)
    val before = field[Option[String]](row, "previous").fold(empty)(old =>
      judge(empty, params(old)).fold(e => fail(s"$name prior registration: $e"), _._1)
    )
    judge(before, params(field[String](row, "params"))) match
      case Right((state, _)) =>
        assert(field[Boolean](result, "accepted"), name)
        assertEquals(state, poolState(field[String](result, "stateCbor")), name)
      case Left(failures) =>
        assert(!field[Boolean](result, "accepted"), name)
        val conway = failures.toChain.toVector.map(f => retype[E, Conway](d.pool(f)))
        val actual = conway.map(f =>
          ConwayFailureCbor
            .certs(
              ConwayCertsPredFailure
                .CertFailure[Conway](ConwayCertPredFailure.PoolFailure[Conway](f))
            )
            .fold(e => fail(s"$name: $e"), identity)
        )
        val expected =
          field[Vector[String]](result, "failureCbor").map(b => hex("8201" + "8202" + b))
        assertEquals(actual, expected, name)
        conway.zip(field[Vector[String]](result, "failureCbor")).foreach { (f, bytes) =>
          clientEncodings(name, f, hex(bytes))
        }

  /** POOL's failure of one era as another's: the same constructor and values (its family is
    * Shelley's in every era).
    */
  private def retype[E <: EraTag, F <: EraTag](
      f: ShelleyPoolPredFailure[E]
  ): ShelleyPoolPredFailure[F] =
    f match
      case ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL(p) =>
        ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[F](p)
      case ShelleyPoolPredFailure.StakePoolRetirementWrongEpochPOOL(current, latest) =>
        ShelleyPoolPredFailure.StakePoolRetirementWrongEpochPOOL[F](current, latest)
      case ShelleyPoolPredFailure.StakePoolCostTooLowPOOL(m) =>
        ShelleyPoolPredFailure.StakePoolCostTooLowPOOL[F](m)
      case ShelleyPoolPredFailure.WrongNetworkPOOL(m, p) =>
        ShelleyPoolPredFailure.WrongNetworkPOOL[F](m, p)
      case ShelleyPoolPredFailure.PoolMedataHashTooBig(p, size) =>
        ShelleyPoolPredFailure.PoolMedataHashTooBig[F](p, size)
      case ShelleyPoolPredFailure.VRFKeyHashAlreadyRegistered(p, v) =>
        ShelleyPoolPredFailure.VRFKeyHashAlreadyRegistered[F](p, v)

  /** A row of Conway's protocol versions on Conway's era POOL (`EraCertsRun.pool`), at the root as
    * the native harness applies it, every failure accumulated: the reference's state, or each of
    * its failures as [[ConwayFailureCbor]] writes it under CERTS's `CertFailure` (1) and CERT's
    * `PoolFailure` (2) (`Conway/Rules/Certs.hs:167` and `Conway/Rules/Cert.hs:268`, cardano-ledger
    * f649f975), the POOL failure's bytes the reference's.
    */
  private def conwayPool(
      name: String,
      pp: ProtocolParams,
      empty: PState,
      row: Json,
      result: Json
  ): Unit =
    import xyz.kd5ujc.scarab.ledger.era.{EraCertsRun, PParams, PoolCert as EraPoolCert}
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayPParams
    import xyz.kd5ujc.scarab.ledger.era.rules.{
      ConwayCertPredFailure,
      ConwayCertsPredFailure,
      PoolEnv
    }
    val env = PoolEnv[Conway](
      EpochNo.fromBigInt(5).fold(e => fail(s"$e"), identity),
      PParams[Conway](ConwayPParams.fromStored(pp).fold(e => fail(s"$name: $e"), identity))
    )
    def judge(state: PState, p: PoolParams) =
      EraCertsRun
        .pool(TestLedger.globals, env, state, EraPoolCert.RegPool(Build.stakePoolParams(p)))
        .fold(e => fail(s"$name defect: $e"), identity)
    val before = field[Option[String]](row, "previous").fold(empty)(old =>
      judge(empty, params(old)).fold(e => fail(s"$name prior registration: $e"), _._1)
    )
    judge(before, params(field[String](row, "params"))) match
      case Right((state, _)) =>
        assert(field[Boolean](result, "accepted"), name)
        assertEquals(state, poolState(field[String](result, "stateCbor")), name)
      case Left(failures) =>
        assert(!field[Boolean](result, "accepted"), name)
        val actual = failures.toChain.toVector.map(f =>
          ConwayFailureCbor
            .certs(
              ConwayCertsPredFailure
                .CertFailure[Conway](ConwayCertPredFailure.PoolFailure[Conway](f))
            )
            .fold(e => fail(s"$name: $e"), identity)
        )
        val expected =
          field[Vector[String]](result, "failureCbor").map(b => hex("8201" + "8202" + b))
        assertEquals(actual, expected, name)
        // The shared POOL encoding must reach clients in every Shelley-based era.
        failures.toChain.toVector.zip(field[Vector[String]](result, "failureCbor")).foreach {
          (f, bytes) => clientEncodings(name, f, hex(bytes))
        }

  /** The LocalTxSubmission refusal of one POOL failure in every Shelley-based era ends with the
    * POOL failure's bytes `bytes`: under DELEGS's DELPL in LEDGER before Conway
    * ([[LedgerFailureCbor]]), under CERTS's CERT in Conway ([[ConwayFailureCbor]]).
    */
  private def clientEncodings(
      name: String,
      era: ShelleyPoolPredFailure[Conway],
      bytes: Bytes
  ): Unit =
    import xyz.kd5ujc.scarab.ledger.era.rules.{
      ConwayCertPredFailure,
      ConwayCertsPredFailure,
      ConwayLedgerPredFailure
    }
    def encoded[E <: EraTag](e: LedgerMempoolEra[E], f: ShelleyLedgerPredFailure[E]): Bytes =
      LedgerFailureCbor
        .applyTxError(e, NonEmptyChain.one(f))
        .fold(error => fail(s"$name ${e}: $error"), identity)
    val earlier = Vector(
      Era.Shelley -> encoded(
        LedgerMempoolEra.SShelley,
        ShelleyLedgerPredFailure.DelegsFailure[Shelley](
          ShelleyDelegsPredFailure.DelplFailure[Shelley](
            ShelleyDelplPredFailure.PoolFailure[Shelley](retype[Conway, Shelley](era))
          )
        )
      ),
      Era.Allegra -> encoded(
        LedgerMempoolEra.SAllegra,
        ShelleyLedgerPredFailure.DelegsFailure[Allegra](
          ShelleyDelegsPredFailure.DelplFailure[Allegra](
            ShelleyDelplPredFailure.PoolFailure[Allegra](retype[Conway, Allegra](era))
          )
        )
      ),
      Era.Mary -> encoded(
        LedgerMempoolEra.SMary,
        ShelleyLedgerPredFailure.DelegsFailure[Mary](
          ShelleyDelegsPredFailure.DelplFailure[Mary](
            ShelleyDelplPredFailure.PoolFailure[Mary](retype[Conway, Mary](era))
          )
        )
      ),
      Era.Alonzo -> encoded(
        LedgerMempoolEra.SAlonzo,
        ShelleyLedgerPredFailure.DelegsFailure[Alonzo](
          ShelleyDelegsPredFailure.DelplFailure[Alonzo](
            ShelleyDelplPredFailure.PoolFailure[Alonzo](retype[Conway, Alonzo](era))
          )
        )
      ),
      Era.Babbage -> encoded(
        LedgerMempoolEra.SBabbage,
        ShelleyLedgerPredFailure.DelegsFailure[Babbage](
          ShelleyDelegsPredFailure.DelplFailure[Babbage](
            ShelleyDelplPredFailure.PoolFailure[Babbage](retype[Conway, Babbage](era))
          )
        )
      )
    )
    earlier.foreach((e, reason) => assert(reason.hex.endsWith(bytes.hex), s"$name $e"))
    val conway = ConwayFailureCborCheck.direct(
      Vector(
        ConwayLedgerPredFailure.ConwayCertsFailure[Conway](
          ConwayCertsPredFailure.CertFailure[Conway](ConwayCertPredFailure.PoolFailure[Conway](era))
        )
      )
    )
    assert(conway.hex.endsWith(bytes.hex), s"$name ${Era.Conway}")

  /** The failure the era's UTXO reports for a failure of Shelley's predicate, as captured. The
    * capture calls `Shelley.validateOutputBootAddrAttrsTooBig` itself, before the era's UTXO
    * injects its failure: from Allegra, `shelleyToAllegraUtxoPredFailure` makes
    * `OutputBootAddrAttrsTooBig` (`[10, outputs]`, `Shelley/Rules/Utxo.hs`) Allegra's
    * `OutputTooBigUTxO` (`[12, outputs]`) with the same outputs (`Allegra/Rules/Utxo.hs:351,387`,
    * cardano-ledger f649f975; #832). The reference-refusal corpus records that injected failure
    * from the node itself. `WrongNetwork` is the same constructor in both.
    */
  private def injected(era: Era, native: Bytes): Bytes =
    if era != Era.Shelley && native.take(2) == Bytes(Vector(0x82, 0x0a).map(_.toByte)) then
      Bytes(Vector(0x82, 0x0c).map(_.toByte)) ++ native.drop(2)
    else native

  /** The network and attribute predicates of era `E` 's UTXO on the outputs of the transaction of
    * `parts` (on `network`), each failure injected as the era's UTXO reports it and in LEDGER's
    * UTXOW as the era's refusal writes it ([[LedgerFailureCbor]]), in two ways:
    *
    *   - the isolated predicates, the first failure in their source order (`validateWrongNetwork`
    *     before `validateOutputBootAddrAttrsTooBig`, `Shelley/Rules/Utxo.hs`, cardano-ledger
    *     f649f975; Allegra's the same);
    *   - the era's LEDGER as the pool judges the transaction ([[PreConwayPool.judgeIn]], from an
    *     empty ledger under the parameters of `major`): every network and attribute failure it
    *     reports (`isOutputCheck`), in its order and as often as it reports each, at UTXO's level
    *     of the era's encoding. UTXO is two levels below LEDGER, so its failures come out the last
    *     recorded first (`Judgment.flatten`): the attributes', then the network's.
    *
    * The isolated first is none where both predicates hold; the LEDGER's are empty where it reports
    * neither.
    */
  private def firstOutputFailure[E <: EraTag](
      era: LedgerMempoolEra[E],
      parts: Block.Transaction,
      major: Int,
      network: Int,
      inject: InjectShelleyUtxoFailure[E],
      isOutputCheck: ShelleyLedgerPredFailure[E] => Boolean
  )(using
      t: EraTx[E],
      o: EraTxOut[E],
      utxow: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
      pool: PreConwayPool.Of[E],
      sbe: ShelleyBasedEra[E]
  ): (Option[Bytes], Vector[Bytes]) =
    val tx = pool.decode(parts).fold(e => fail(s"$e"), identity)
    val outs = t.bodyOf.outputs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )
    val net = Network.of(BigInt(network)).getOrElse(fail(s"network $network"))
    def inLedger(f: ShelleyUtxoPredFailure[E]): ShelleyLedgerPredFailure[E] =
      ShelleyLedgerPredFailure.UtxowFailure[E](
        utxow.flip(ShelleyUtxowPredFailure.UtxoFailure[E](inject.injectFailure(f)))
      )
    def encoded(f: ShelleyLedgerPredFailure[E]): Bytes =
      LedgerFailureCbor
        .applyTxError(era, NonEmptyChain.one(f))
        .fold(e => fail(s"$e"), identity)
    val isolated: Vector[ShelleyLedgerPredFailure[E]] =
      (Test.failures(ShelleyUtxo.validateWrongNetwork[E](net, outs)).toVector.map(_.head) ++
        Test.failures(ShelleyUtxo.validateOutputBootAddrAttrsTooBig[E](outs)).toVector.map(_.head))
        .map(inLedger)
    val pp = TestLedger.params(major)
    val judged = PreConwayPool
      .judgeIn[E](
        Build.ledgerState[E](pp),
        ChainAccountState(Coin.zero, Coin.zero),
        pp,
        parts,
        TestLedger.env.copy(network = network)
      )
      .fold(identity, _ => Vector.empty)
    (isolated.headOption.map(encoded), judged.filter(isOutputCheck).map(f => utxoOf(encoded(f))))

  /** The failure of UTXO in the refusal `reason`, unwrapped from the hard-fork era, the failure
    * list, LEDGER and UTXOW: the native UTXO bytes, with the original bootstrap output's.
    */
  private def utxoOf(reason: Bytes): Bytes =
    def array(bytes: Bytes): Vector[xyz.kd5ujc.scarab.codec.Node] =
      Cbor
        .decode(bytes)
        .fold(
          e => fail(e.toString),
          _.value match
            case CborValue.Arr(xs) => xs
            case other             => fail(s"array expected: $other")
        )
    val hfc = array(reason).headOption.getOrElse(fail("HFC error"))
    val list = array(hfc.original)(1)
    val ledger = array(list.original).headOption.getOrElse(fail("LEDGER error"))
    val utxow = array(ledger.original)(1)
    array(utxow.original)(1).original

  /** Shelley's LEDGER failures of its network and attribute predicates. */
  private def shelleyOutputCheck(f: ShelleyLedgerPredFailure[Shelley]): Boolean = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w) =>
      (w: ShelleyUtxowPredFailure[Shelley]) match
        case ShelleyUtxowPredFailure.UtxoFailure(u) =>
          (u: ShelleyUtxoPredFailure[Shelley]) match
            case ShelleyUtxoPredFailure.WrongNetwork(_, _)           => true
            case ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(_) => true
            case _                                                   => false
        case _ => false
    case _ => false

  /** Allegra's and Mary's LEDGER failures of their network and attribute predicates, the
    * attributes' as 11.1 injects Shelley's (`OutputTooBigUTxO`; the bodies' values are lovelace).
    */
  private def allegraOutputCheck[E <: EraTag](f: ShelleyLedgerPredFailure[E])(using
      utxow: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
      utxo: xyz.kd5ujc.scarab.ledger.era.rules.UtxoPredFailure[E] =:= AllegraUtxoPredFailure[E]
  ): Boolean = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w) =>
      utxow(w) match
        case ShelleyUtxowPredFailure.UtxoFailure(u) =>
          utxo(u) match
            case AllegraUtxoPredFailure.WrongNetwork(_, _)           => true
            case AllegraUtxoPredFailure.OutputTooBigUTxO(_)          => true
            case AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(_) => true
            case _                                                   => false
        case _ => false
    case _ => false

  test("native early-era bootstrap predicates and exact NtC failure bytes match") {
    val fixtures = rows("outputs.json")
    assertEquals(fixtures.size, 36)
    // the bodies whose captures fail both predicates, where the order decides
    def refused(row: Json, predicate: String) =
      !field[Boolean](field[Json](row, predicate), "accepted")
    assertEquals(fixtures.count(row => refused(row, "addresses") && refused(row, "attributes")), 6)
    fixtures.foreach { row =>
      val major = field[Int](row, "protocolMajor")
      val era = major match
        case 2     => Era.Shelley
        case 3     => Era.Allegra
        case 4     => Era.Mary
        case other => fail(s"unsupported fixture era $other")
      val bodyBytes = hex(field[String](row, "body"))
      val parts = Block.Transaction(bodyBytes, hex("a0"), None, true)
      // the era's UTXO's network and attribute predicates, in its order (`Shelley/Rules/Utxo.hs`,
      // `validateWrongNetwork` before `validateOutputBootAddrAttrsTooBig`; Allegra's the same), the
      // first failure in the era's encoding under 11.1, the era's injection of Shelley's failure
      def check(network: Int): (Option[Bytes], Vector[Bytes]) = major match
        case 2 =>
          firstOutputFailure[Shelley](
            LedgerMempoolEra.SShelley,
            parts,
            major,
            network,
            ShelleyUtxo.injectShelleyFailure(ReferenceBuild.Release11_1),
            shelleyOutputCheck
          )
        case 3 =>
          firstOutputFailure[Allegra](
            LedgerMempoolEra.SAllegra,
            parts,
            major,
            network,
            AllegraUtxo.injectShelleyFailure(ReferenceBuild.Release11_1),
            allegraOutputCheck[Allegra]
          )
        case 4 =>
          firstOutputFailure[Mary](
            LedgerMempoolEra.SMary,
            parts,
            major,
            network,
            MaryUtxo.injectShelleyFailure(ReferenceBuild.Release11_1),
            allegraOutputCheck[Mary]
          )
        case other => fail(s"unsupported major $other")
      val outputAddressRaw = (major match
        case 2 =>
          xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxBody
            .decode(bodyBytes, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .map(b =>
              xyz.kd5ujc.scarab.ledger.era.EraTxOut.shelley
                .address(
                  xyz.kd5ujc.scarab.ledger.era.EraTxBody.shelley
                    .outputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using
                      xyz.kd5ujc.scarab.ledger.era.EraTxBody.shelley.top
                    )
                    .head
                )
                .raw
            )
        case 3 =>
          xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxBody
            .decode(bodyBytes, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .map(b =>
              xyz.kd5ujc.scarab.ledger.era.EraTxOut.allegra
                .address(
                  xyz.kd5ujc.scarab.ledger.era.EraTxBody.allegra
                    .outputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using
                      xyz.kd5ujc.scarab.ledger.era.EraTxBody.allegra.top
                    )
                    .head
                )
                .raw
            )
        case 4 =>
          xyz.kd5ujc.scarab.ledger.era.mary.MaryTxBody
            .decode(bodyBytes, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .map(b =>
              xyz.kd5ujc.scarab.ledger.era.EraTxOut.mary
                .address(
                  xyz.kd5ujc.scarab.ledger.era.EraTxBody.mary
                    .outputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using
                      xyz.kd5ujc.scarab.ledger.era.EraTxBody.mary.top
                    )
                    .head
                )
                .raw
            )
        case other => fail(s"unsupported major $other")
      ).fold(e => fail(e.toString), identity)
      val outputNetwork = xyz.kd5ujc.scarab.ledger.byron.ByronAddress
        .decode(outputAddressRaw)
        .fold(e => fail(e.toString), _.network)
      // Isolate attributes by agreeing on network; then both predicates, isolated in their
      // source order and as the era's LEDGER reports them: Shelley and Allegra/Mary run the
      // network check before the attributes, so where both captured predicates fail the network's
      // failure is the first recorded, and the LEDGER reports it last
      val (attributes, attributesInLedger) = check(outputNetwork)
      val (ordered, orderedInLedger) = check(field[Int](row, "network"))
      val addresses = field[Json](row, "addresses")
      // the capture's failure of a predicate at UTXO's level, as the era's UTXO reports it
      def captured(j: Json): Vector[Bytes] =
        if field[Boolean](j, "accepted") then Vector.empty
        else
          Vector(
            injected(
              era,
              hex(
                field[Vector[String]](j, "failureCbor").headOption
                  .getOrElse(fail("native output predicate failure"))
              )
            )
          )
      val capturedAttributes = captured(field[Json](row, "attributes"))
      // every network and attribute failure the era's LEDGER reports, in its order and as often:
      // an accepted body's none, so a failure the reference's predicates do not give fails here
      assertEquals(
        attributesInLedger.map(_.hex),
        capturedAttributes.map(_.hex),
        s"$major attributes in LEDGER"
      )
      assertEquals(
        orderedInLedger.map(_.hex),
        (capturedAttributes ++ captured(addresses)).map(_.hex),
        s"$major ordered in LEDGER"
      )
      val checks = Vector(("attributes", attributes, false), ("ordered", ordered, true))
      for (name, checked, inOrder) <- checks do
        val expected =
          if inOrder && !field[Boolean](addresses, "accepted") then addresses
          else field[Json](row, "attributes")
        // the first failure UTXO records is the first in the source order
        checked match
          case None => assert(field[Boolean](expected, "accepted"), s"$major $name")
          case Some(reason) =>
            assert(!field[Boolean](expected, "accepted"), s"$major $name")
            val native = field[Vector[String]](expected, "failureCbor").headOption
              .getOrElse(fail("native output predicate failure"))
            assertEquals(utxoOf(reason), injected(era, hex(native)), s"$major $name")
    }
  }
