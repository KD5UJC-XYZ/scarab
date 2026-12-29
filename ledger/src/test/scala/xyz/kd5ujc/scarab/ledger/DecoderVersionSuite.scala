// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{Decoder, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.collection.immutable.SortedMap
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational}
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayGovCert,
  EraTxCert,
  EraTxError,
  KeptUpdate,
  MIRCert,
  MIRPot,
  MIRTarget,
  PoolCert,
  ShelleyTxCertRep
}
import xyz.kd5ujc.scarab.ledger.state.DeltaCoin
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraCert
import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTx, AllegraTxAuxData, AllegraTxWits}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoTxAuxData, AlonzoTxBody, AlonzoTxWits}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTxAuxData, BabbageTxBody, BabbageTxWits}
import xyz.kd5ujc.scarab.ledger.era.conway.{
  ConwayTx,
  ConwayTxAuxData,
  ConwayTxBody,
  ConwayTxCert,
  ConwayTxWits
}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraTx, DijkstraTxWits}
import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTx, MaryTxAuxData, MaryTxBody}
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyTx, ShelleyTxAuxData, ShelleyTxWits}
import xyz.kd5ujc.scarab.plutus.{ExUnits, PlutusLanguage}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** An explicit decoder version. [[DecoderVersion.at]] builds one of an era's range, `ProtVerLow` to
  * `ProtVerHigh`
  * (`libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:87-141`,
  * cardano-ledger f649f975), and refuses any other; the era's entry points read at whatever version
  * they are given, as `decodeFull'` does
  * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:93-100`).
  *
  * At f649f975 no decoder branches inside an era's range: the decoders branch at versions 2, 7, 9
  * and 12 (`ifDecoderVersionAtLeast`, `whenDecoderVersionAtLeast`), 3 (`decodeMetadatum`'s `> 2`),
  * 12 (`decodeAnnSet`'s `>= 12`) and 5, 7, 9 and 12 (`guardPlutus`), against ranges of Alonzo 5 to
  * 6, Babbage 7 to 8 and Conway 9 to 11. So every version of an era gives the verdict and the value
  * its lowest gives; a refusal can still differ in the version it names (an auxiliary Plutus script
  * refused before its language's version, `AuxiliaryScriptProtocol`), which no line of these
  * corpora reaches. That a version reaches each place that branches on it is shown by reading a
  * part across the branch it meets, at 9 or at 12, through each entry point.
  */
class DecoderVersionSuite extends FunSuite:
  import DecoderVersionSuite.*

  private val reference: Map[Era, (Int, Int)] = Map(
    Era.Byron -> (0, 1),
    Era.Shelley -> (2, 2),
    Era.Allegra -> (3, 3),
    Era.Mary -> (4, 4),
    Era.Alonzo -> (5, 6),
    Era.Babbage -> (7, 8),
    Era.Conway -> (9, 11),
    Era.Dijkstra -> (12, 12)
  )

  test("an era's range is ProtVerLow to ProtVerHigh, from Shelley its lowest the era's version") {
    assertEquals(reference.keySet, Era.values.toSet)
    for era <- Era.values do
      val range = DecoderVersion.range(era)
      assertEquals((range.low, range.high), reference(era), s"$era")
      assertEquals(DecoderVersion.high(era).value, range.high, s"$era: eraProtVerHigh")
      assertEquals(range.versions.map(_.value), (range.low to range.high).toVector, s"$era")
    for era <- Era.values.filterNot(_ == Era.Byron) do
      assertEquals(DecoderVersion.range(era).low, DecoderVersion.of(era).value, s"$era")
    // the readers of Shelley-shaped parts read a Byron era as Shelley, outside Byron's own range
    assertEquals(DecoderVersion.of(Era.Byron), DecoderVersion.of(Era.Shelley))
    assert(!DecoderVersion.range(Era.Byron).contains(DecoderVersion.of(Era.Byron).value))
  }

  test("every version of an era's range is built, and from Shelley the lowest is the era's own") {
    for
      era <- Era.values
      major <- DecoderVersion.range(era).low to DecoderVersion.range(era).high
    do assertEquals(DecoderVersion.at(era, major).map(_.value), Right(major), s"$era $major")
    for era <- Era.values.filterNot(_ == Era.Byron) do
      assertEquals(
        DecoderVersion.at(era, DecoderVersion.of(era).value),
        Right(DecoderVersion.of(era))
      )
  }

  test("a version outside an era's range is refused, with the era and its range") {
    for era <- Era.values do
      val range = DecoderVersion.range(era)
      for major <- Vector(range.low - 1, range.high + 1, DecoderVersion.MaxVersion + 1) do
        assertEquals(
          DecoderVersion.at(era, major),
          Left(DecoderVersion.OutOfRange(era, major, range)),
          s"$era $major"
        )
    assertEquals(
      DecoderVersion.at(Era.Conway, 12).leftMap(_.range),
      Left(DecoderVersion.Range(9, 11))
    )
    assertEquals(
      DecoderVersion.at(Era.Byron, 2).leftMap(_.range),
      Left(DecoderVersion.Range(0, 1))
    )
  }

  private val at8 = version(Era.Babbage, 8)
  private val at9 = DecoderVersion.of(Era.Conway)
  private val at11 = DecoderVersion.high(Era.Conway)
  private val at12 = DecoderVersion.Dijkstra

  private def unwrap[A](e: Either[EraTxError, A]): Either[LedgerDecodeError, A] = e match
    case Right(a)                       => Right(a)
    case Left(EraTxError.Decode(cause)) => Left(cause)
    case Left(other)                    => fail(s"unexpected non-decode EraTxError: $other")

  private def decodeParamUpdate(encoded: String, era: Era, v: DecoderVersion) =
    given ByteStrings = ByteStrings.of(v)
    CborRead
      .map(node(hex(encoded)), DecodeField.ParameterUpdate)
      .flatMap(ParamUpdate.read(_, era, v))

  private def decodeTxOut(rawHex: String, era: Era, v: DecoderVersion) =
    given ByteStrings = ByteStrings.of(v)
    TxOut.decode(
      node(hex(rawHex)),
      Address.Mode.at(v),
      TxOut.Forms.of(era),
      ScriptKind.newest(era),
      Value.Decoding.of(era, v)
    )

  private def decodeVoting(rawHex: String, v: DecoderVersion) =
    given ByteStrings = ByteStrings.of(v)
    VotingProcedures.decode(node(hex(rawHex)), v)

  private def decodeConwayCert(n: Node, v: DecoderVersion): Either[EraTxError, ConwayTxCert] =
    ConwayTxCert
      .read(n, v)
      .leftMap(EraTxError.Decode(_))
      .flatMap(ConwayTxCert.build(_, v, StateLayout.Node11_1))

  private def blockTx(t: Block.Transaction): Node =
    val validByte = if t.isValid then 0xf5.toByte else 0xf4.toByte
    val auxBytes = t.auxiliaryData.fold(Array(0xf6.toByte))(_.value.toArray)
    node(
      Bytes.fromArray(
        Array(
          0x84.toByte
        ) ++ t.body.value.toArray ++ t.witnesses.value.toArray ++ auxBytes :+ validByte
      )
    )

  test("output addresses follow version 7 while their value type and forms follow the era") {
    val at6 = DecoderVersion.high(Era.Alonzo)
    val at7 = DecoderVersion.of(Era.Babbage)
    val address = "60" + "11" * 28
    val trailing = "581e" + address + "00"
    for era <- Shelley do
      val rawOut = "82" + trailing + "00"
      assertEquals(
        decodeTxOut(rawOut, era, at6).map(_.address.raw),
        Right(hex(address)),
        s"$era at 6 crops trailing address bytes"
      )
      assertEquals(
        decodeTxOut(rawOut, era, at7),
        Left(LedgerDecodeError.AddressLength(DecodeField.EnterpriseAddressLength, 29, 30)),
        s"$era at 7 requires the whole address"
      )
      val multiasset = "82581d" + address + "8200a0"
      if era.ordinal < Era.Mary.ordinal then
        assertEquals(
          decodeTxOut(multiasset, era, at9),
          Left(LedgerDecodeError.MultiAssetNotAllowed(DecodeField.OutputValue))
        )
      else assert(decodeTxOut(multiasset, era, at9).isRight, s"$era retains MaryValue")
      val mapOutput = "a200581d" + address + "0100"
      assertEquals(
        decodeTxOut(mapOutput, era, at6).isRight,
        era.ordinal >= Era.Babbage.ordinal
      )
  }

  test("multi-asset quantities and cost models follow version 9 independently of era") {
    val address = "581d60" + "11" * 28
    val zeroAsset = "a1581c" + "22" * 28 + "a14000"
    for era <- Vector(Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway) do
      val rawOut = "82" + address + "8200" + zeroAsset
      assertEquals(
        decodeTxOut(rawOut, era, at8).map(_.value.assets.size),
        Right(0)
      )
      assertEquals(
        decodeTxOut(rawOut, era, at9),
        Left(LedgerDecodeError.ZeroQuantity(DecodeField.OutputValue))
      )
    val zeroBody = hex("a30080018182" + address + "8200" + zeroAsset + "0200")
    assertEquals(
      unwrap(BabbageTxBody.decode(zeroBody, StateLayout.Node11_1))
        .map(_.outputs.map(_.value.rep.value.assets.size)),
      Right(Vector(0))
    )
    assertEquals(
      unwrap(ConwayTxBody.decode(zeroBody, StateLayout.Node11_1)),
      Left(LedgerDecodeError.ZeroQuantity(DecodeField.OutputValue))
    )
    // CostModels.hs:311-337 at f649f975: short V1 is refused below 9, retained from 9.
    val shortModel = "a112a10080"
    for era <- Vector(Era.Alonzo, Era.Babbage) do
      assertEquals(
        decodeParamUpdate(shortModel, era, at8),
        Left(LedgerDecodeError.CostModelLength(0, 166, 0))
      )
      assert(decodeParamUpdate(shortModel, era, at9).isRight, s"$era at 9 reads an open cost model")
    val proposal = hex("8400581de0" + "00" * 28 + "8400f6" + shortModel + "f682605820" + "00" * 32)
    assertEquals(
      Proposal.decode(node(proposal), at8),
      Left(LedgerDecodeError.CostModelLength(0, 166, 0))
    )
    assert(Proposal.decode(node(proposal), at9).isRight)
  }

  test("pointer normalization and collateral-return addresses follow the supplied version") {
    val address = "40" + "11" * 28 + "90808080000000"
    val normalized = hex("40" + "11" * 28 + "000000")
    val output = "825824" + address + "00"
    for era <- Vector(Era.Alonzo, Era.Babbage, Era.Conway) do
      assertEquals(
        decodeTxOut(output, era, at8).map(_.address.raw),
        Right(normalized)
      )
      assertEquals(
        decodeTxOut(output, era, at9),
        Left(LedgerDecodeError.Pointer(Ptr.Failure.OutOfRange))
      )
    val collateralOut = "82581e60" + "11" * 28 + "0000"
    assert(decodeTxOut(collateralOut, Era.Babbage, DecoderVersion.high(Era.Alonzo)).isRight)
    assertEquals(
      decodeTxOut(collateralOut, Era.Babbage, at8),
      Left(LedgerDecodeError.AddressLength(DecodeField.EnterpriseAddressLength, 29, 30))
    )
    val collateral = hex("a400800180020010" + collateralOut)
    assertEquals(
      unwrap(BabbageTxBody.decode(collateral, StateLayout.Node11_1)),
      Left(LedgerDecodeError.AddressLength(DecodeField.EnterpriseAddressLength, 29, 30))
    )
    assertEquals(
      unwrap(ConwayTxBody.decode(collateral, StateLayout.Node11_1)),
      Left(LedgerDecodeError.AddressLength(DecodeField.EnterpriseAddressLength, 29, 30))
    )
  }

  test("Mary values at version 12 allow indefinite pairs and require a non-empty asset map") {
    val address = "581d60" + "11" * 28
    val assets = "a1581c" + "22" * 28 + "a14001"
    for era <- Vector(Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway) do
      val indefiniteOut = "82" + address + "9f00" + assets + "ff"
      assertEquals(
        decodeTxOut(indefiniteOut, era, at11),
        Left(LedgerDecodeError.IndefiniteLength(DecodeField.OutputValue))
      )
      assertEquals(
        decodeTxOut(indefiniteOut, era, at12).map(_.value),
        decodeTxOut("82" + address + "8200" + assets, era, at11).map(_.value)
      )
      assert(decodeTxOut("82" + address + "8200" + assets, era, at12).isRight)
      assert(decodeTxOut("82" + address + "8200a0", era, at11).isRight)
      assertEquals(
        decodeTxOut("82" + address + "8200a0", era, at12),
        Left(LedgerDecodeError.Empty(DecodeField.OutputValue))
      )
    val indefiniteBody = hex("a30080018182" + address + "9f00" + assets + "ff0200")
    assertEquals(
      unwrap(ConwayTxBody.decode(indefiniteBody, StateLayout.Node11_1)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.OutputValue))
    )
    assert(EraDecodeRef.bodyMeta(indefiniteBody, Era.Dijkstra).isRight)
  }

  test("Mary-family mint maps must be non-empty from version 12") {
    for era <- Vector(Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway) do
      given ByteStrings = ByteStrings.of(at11)
      assert(
        Value
          .multiasset(
            node(hex("a0")),
            DecodeField.Mint,
            signed = true,
            Value.Decoding.of(era, at11)
          )
          .isRight
      )
      assertEquals(
        Value.multiasset(
          node(hex("a0")),
          DecodeField.Mint,
          signed = true,
          Value.Decoding.of(era, at12)
        )(using ByteStrings.of(at12)),
        Left(LedgerDecodeError.Empty(DecodeField.Mint))
      )
    val raw = hex("a400800180020009a0")
    assert(unwrap(MaryTxBody.decode(raw, StateLayout.Node11_1)).isRight)
    assert(unwrap(AlonzoTxBody.decode(raw, StateLayout.Node11_1)).isRight)
    assert(unwrap(BabbageTxBody.decode(raw, StateLayout.Node11_1)).isRight)
    assertEquals(
      unwrap(ConwayTxBody.decode(raw, StateLayout.Node11_1)),
      Left(LedgerDecodeError.Empty(DecodeField.Mint))
    )
    assertEquals(
      EraDecodeRef.bodyMeta(raw, Era.Dijkstra),
      Left(LedgerDecodeError.Empty(DecodeField.Mint))
    )
  }

  // Version-12 record branches at cardano-ledger f649f975:
  // Plutus/ExUnits.hs:195-230; Conway/Governance/Procedures.hs:182-190,456-466,522-534,985-995;
  // BaseTypes.hs:996-1004; Alonzo/TxAuxData.hs:217-257.
  test("redeemer execution units accept indefinite pairs only from version 12") {
    val raw = hex("a105a182000082009f0000ff")
    val extraUnit = hex("a105a1820000820083000000")
    val rawArray = hex("a10581840000009f0000ff")
    assertEquals(
      unwrap(AlonzoTxWits.decode(rawArray)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.ExUnits))
    )
    assertEquals(
      unwrap(BabbageTxWits.decode(rawArray)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.ExUnits))
    )
    assertEquals(
      unwrap(ConwayTxWits.decode(rawArray)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.ExUnits))
    )
    assertEquals(
      unwrap(ConwayTxWits.decode(raw)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.ExUnits))
    )
    def checkVersions[A](decode: (Bytes, DecoderVersion) => Either[EraTxError, A])(
        rows: A => Vector[(Int, BigInt, Bytes, ExUnits)]
    ): Unit =
      assertEquals(
        unwrap(decode(raw, at11)),
        Left(LedgerDecodeError.IndefiniteLength(DecodeField.ExUnits))
      )
      assertEquals(
        unwrap(decode(raw, at12)).map(rows),
        Right(Vector((0, BigInt(0), hex("00"), ExUnits.zero)))
      )
      assertEquals(
        unwrap(decode(extraUnit, at12)),
        Left(LedgerDecodeError.ArrayLength(DecodeField.ExUnits, 2, 3))
      )
    checkVersions(AlonzoTxWits.decodeAt)(_.redeemers.entries.toVector.map { case (p, (d, u)) =>
      (p.tag, p.ix.value, d.originalBytes, u)
    })
    checkVersions(BabbageTxWits.decodeAt)(_.redeemers.entries.toVector.map { case (p, (d, u)) =>
      (p.tag, p.ix.value, d.originalBytes, u)
    })
    checkVersions(ConwayTxWits.decodeAt(_, _))(_.redeemers.entries.toVector.map {
      case (p, (d, u)) =>
        (p.tag, p.ix.value, d.originalBytes, u)
    })
    assertEquals(
      unwrap(DijkstraTxWits.decode(node(raw))).map(_.redeemers.entries.toVector.map {
        case (p, (d, u)) => (p.tag, p.ix.value, d.originalBytes, u)
      }),
      Right(Vector((0, BigInt(0), hex("00"), ExUnits.zero)))
    )
    assertEquals(
      unwrap(DijkstraTxWits.decode(node(extraUnit))),
      Left(LedgerDecodeError.ArrayLength(DecodeField.ExUnits, 2, 3))
    )
  }

  private val zeroHash = "00" * 32
  private val reward = "581de0" + "00" * 28
  private val anchor = "82605820" + zeroHash
  private val expectedAnchor = Anchor("", hex(zeroHash))
  private val expectedAccount =
    RewardAccount.decode(hex("e0" + "00" * 28)).fold(e => fail(e.toString), identity)

  private def proposalBody(proposal: String): Bytes = hex("a40080018002001481" + proposal)
  private def proposal(action: String, anch: String = anchor): String =
    "8400" + reward + action + anch

  test("proposal procedures, action IDs, constitutions and anchors follow version 12") {
    val id = "9f5820" + zeroHash + "00ff"
    val previous = Some(GovActionId(hex(zeroHash), 0))
    val cases = Vector(
      (
        "9f00" + reward + "8106" + anchor + "ff",
        DecodeField.ProposalProcedure,
        GovAction.Info,
        expectedAnchor
      ),
      (
        proposal("8203" + id),
        DecodeField.GovernanceActionId,
        GovAction.NoConfidence(previous),
        expectedAnchor
      ),
      (
        proposal("8400" + id + "a0f6"),
        DecodeField.GovernanceActionId,
        GovAction.ParameterChange(previous, ConwayParamUpdate.empty, None),
        expectedAnchor
      ),
      (
        proposal("8301" + id + "820900"),
        DecodeField.GovernanceActionId,
        GovAction.HardFork(previous, 9, 0),
        expectedAnchor
      ),
      (
        proposal("8504" + id + "80a0d81e820101"),
        DecodeField.GovernanceActionId,
        GovAction.UpdateCommittee(previous, Set.empty, Map.empty, Rational.one),
        expectedAnchor
      ),
      (
        proposal("8305" + id + "82" + anchor + "f6"),
        DecodeField.GovernanceActionId,
        GovAction.NewConstitution(previous, None, expectedAnchor),
        expectedAnchor
      ),
      (
        proposal("8305f69f" + anchor + "f6ff"),
        DecodeField.Constitution,
        GovAction.NewConstitution(None, None, expectedAnchor),
        expectedAnchor
      ),
      (
        proposal("8106", "9f605820" + zeroHash + "ff"),
        DecodeField.Anchor,
        GovAction.Info,
        expectedAnchor
      ),
      (
        proposal("8305f6829f605820" + zeroHash + "fff6"),
        DecodeField.Anchor,
        GovAction.NewConstitution(None, None, expectedAnchor),
        expectedAnchor
      )
    )
    for (encoded, site, action, anch) <- cases do
      val raw = proposalBody(encoded)
      assertEquals(
        unwrap(ConwayTxBody.decode(raw, StateLayout.Node11_1)),
        Left(LedgerDecodeError.IndefiniteLength(site))
      )
      assertEquals(
        Proposal.decode(node(hex(encoded)), at11),
        Left(LedgerDecodeError.IndefiniteLength(site))
      )
      assertEquals(
        Proposal.decode(node(hex(encoded)), at12),
        Right(Proposal(0, expectedAccount, action, anch))
      )
      assert(EraDecodeRef.bodyMeta(raw, Era.Dijkstra).isRight)
  }

  test("voting action IDs, voting procedures and their anchors follow version 12") {
    val id = "825820" + zeroHash + "00"
    val cases = Vector(
      ("9f5820" + zeroHash + "00ff", "8201f6", DecodeField.GovernanceActionId, None),
      (id, "9f01f6ff", DecodeField.VotingProcedure, None),
      (id, "82019f605820" + zeroHash + "ff", DecodeField.Anchor, Some(expectedAnchor))
    )
    for (actionId, procedure, site, anch) <- cases do
      val votesHex = "a18204581c" + "00" * 28 + "a1" + actionId + procedure
      val raw = hex("a400800180020013" + votesHex)
      assertEquals(
        unwrap(ConwayTxBody.decode(raw, StateLayout.Node11_1)),
        Left(
          LedgerDecodeError.Voting(
            VotingProcedures.DecodeError.InvalidStructure(LedgerDecodeError.IndefiniteLength(site))
          )
        )
      )
      assertEquals(
        decodeVoting(votesHex, at11),
        Left(
          VotingProcedures.DecodeError.InvalidStructure(LedgerDecodeError.IndefiniteLength(site))
        )
      )
      assertEquals(
        decodeVoting(votesHex, at12),
        Right(
          Vector(
            Voter.Pool(hex("00" * 28)) -> Vector(
              GovActionId(hex(zeroHash), 0) -> VotingProcedure(Vote.Yes, anch)
            )
          )
        )
      )
      assert(EraDecodeRef.bodyMeta(raw, Era.Dijkstra).isRight)
  }

  test("certificate anchors follow version 12") {
    val certHex = "830f8200581c" + "00" * 28 + "9f605820" + zeroHash + "ff"
    val raw = hex("a40080018002000481" + certHex)
    assertEquals(
      unwrap(ConwayTxBody.decode(raw, StateLayout.Node11_1)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.Anchor))
    )
    assertEquals(
      unwrap(decodeConwayCert(node(hex(certHex)), at11)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.Anchor))
    )
    assertEquals(
      unwrap(decodeConwayCert(node(hex(certHex)), at12)),
      Right(
        ConwayTxCert.ConwayTxCertGov(
          ConwayGovCert.ConwayResignCommitteeColdKey(
            state.Credential.KeyHashObj(
              state.KeyHash
                .fromBytes[state.ColdCommittee](hex("00" * 28))
                .fold(e => fail(s"$e"), identity)
            ),
            Some(expectedAnchor)
          )
        )
      )
    )
    assert(EraDecodeRef.bodyMeta(raw, Era.Dijkstra).isRight)
  }

  private def proposedParams(p: Proposal): Vector[ConwayParam] =
    p.action match
      case GovAction.ParameterChange(_, update, _) => update.params
      case _                                       => Vector.empty

  test("parameter prices and both execution-unit limits accept indefinite records from 12") {
    val zero = ExUnits.zero
    val one = Rational.one
    val cases = Vector(
      (19, "9fd81e820101d81e820101ff", DecodeField.Prices, ConwayParam.Prices(one, one)),
      (20, "9f0000ff", DecodeField.MaxTxExUnits, ConwayParam.MaxTxExUnits(zero)),
      (21, "9f0000ff", DecodeField.MaxBlockExUnits, ConwayParam.MaxBlockExUnits(zero))
    )
    for (key, encoded, site, expected) <- cases do
      val update = "a1" + f"$key%02x" + encoded
      for era <- Vector(Era.Alonzo, Era.Babbage) do
        assertEquals(
          decodeParamUpdate(update, era, at11),
          Left(LedgerDecodeError.IndefiniteLength(site))
        )
        assertEquals(
          decodeParamUpdate(update, era, at12),
          Right(ParamUpdate(Map(key -> hex(encoded))))
        )
      val prop = proposal("8400f6" + update + "f6")
      val raw = proposalBody(prop)
      assertEquals(
        unwrap(ConwayTxBody.decode(raw, StateLayout.Node11_1)),
        Left(LedgerDecodeError.IndefiniteLength(site))
      )
      assertEquals(
        Proposal.decode(node(hex(prop)), at11),
        Left(LedgerDecodeError.IndefiniteLength(site))
      )
      assertEquals(
        Proposal.decode(node(hex(prop)), at12).map(proposedParams),
        Right(Vector(expected))
      )
  }

  // BoundedRatio switches from decodeInteger to Word64 components before reduction:
  // BaseTypes.hs:416-427; Binary/Decoding/DecCBOR.hs:214-225 at f649f975.
  private def unsignedFailure(site: DecodeSite, encoded: String): LedgerDecodeError =
    LedgerDecodeError.Expected(site, LedgerDecodeError.Shape.Unsigned, node(hex(encoded)).value)

  test("bounded rational components are unsigned at 12 in pool margins and committee quorums") {
    val negative = "d81e822020"
    val registration =
      "8a03581c" + "00" * 28 + "5820" + zeroHash + "0000" + negative + reward + "8080f6"
    assertEquals(
      unwrap(decodeConwayCert(node(hex(registration)), at11)).map {
        case ConwayTxCert.ConwayTxCertPool(PoolCert.RegPool(p)) => p.margin.rational
        case other                                              => fail(s"$other")
      },
      Right(Rational.one)
    )
    assertEquals(
      unwrap(decodeConwayCert(node(hex(registration)), at12)),
      Left(unsignedFailure(DecodeField.PoolMargin, "20"))
    )
    assertEquals(
      DijkstraCert.decode(node(hex(registration))),
      Left(unsignedFailure(DecodeField.PoolMargin, "20"))
    )
    val prop = proposal("8504f680a0" + negative)
    assertEquals(
      Proposal.decode(node(hex(prop)), at11).map(_.action),
      Right(GovAction.UpdateCommittee(None, Set.empty, Map.empty, Rational.one))
    )
    assertEquals(
      Proposal.decode(node(hex(prop)), at12),
      Left(unsignedFailure(DecodeField.Quorum, "20"))
    )
  }

  test("bounded rationals in every parameter path use the supplied version") {
    val ratio = "d81e822020"
    val one = Rational.one
    val zero = Rational.zero
    val pool =
      PoolVotingThresholds.fromVector(Vector.fill(5)(one)).fold(e => fail(e.toString), identity)
    val drep =
      DRepVotingThresholds.fromVector(Vector.fill(10)(one)).fold(e => fail(e.toString), identity)
    val cases = Vector(
      (9, ratio, DecodeField.A0, ConwayParam.A0(one)),
      (10, ratio, DecodeField.Rho, ConwayParam.Rho(one)),
      (11, ratio, DecodeField.Tau, ConwayParam.Tau(one)),
      (19, "82" + ratio + "d81e820001", DecodeField.PriceMem, ConwayParam.Prices(one, zero)),
      (19, "82d81e820001" + ratio, DecodeField.PriceSteps, ConwayParam.Prices(zero, one)),
      (25, "85" + ratio * 5, DecodeField.PoolVotingThresholds, ConwayParam.PoolThresholds(pool)),
      (26, "8a" + ratio * 10, DecodeField.DRepVotingThresholds, ConwayParam.DRepThresholds(drep)),
      (
        33,
        ratio,
        DecodeField.MinFeeRefScriptCostPerByte,
        ConwayParam.MinFeeRefScriptCostPerByte(one)
      )
    )
    for (key, encoded, site, expected) <- cases do
      val keyBytes = if key < 24 then f"$key%02x" else "18" + f"$key%02x"
      val update = "a1" + keyBytes + encoded
      val prop = proposal("8400f6" + update + "f6")
      // The previous decoder's exact typed values are also the stored reader's contract.
      assertEquals(
        ConwayParamUpdate.decodeStored(node(hex(update))).map(_.params),
        Right(Vector(expected))
      )
      assertEquals(
        Proposal.decode(node(hex(prop)), at11).map(proposedParams),
        Right(Vector(expected))
      )
      assertEquals(Proposal.decode(node(hex(prop)), at12), Left(unsignedFailure(site, "20")))
      val legacyEras = Shelley.filter(e =>
        e != Era.Conway && (key < 19 || e.ordinal >= Era.Alonzo.ordinal) && key < 25
      )
      for era <- legacyEras do
        assertEquals(
          decodeParamUpdate(update, era, at11),
          Right(ParamUpdate(Map(key -> hex(encoded))))
        )
        assertEquals(decodeParamUpdate(update, era, at12), Left(unsignedFailure(site, "20")))
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo) do
      assertEquals(
        decodeParamUpdate("a10c" + ratio, era, at11),
        Right(ParamUpdate(Map(12 -> hex(ratio))))
      )
      assertEquals(
        decodeParamUpdate("a10c" + ratio, era, at12),
        Left(unsignedFailure(DecodeField.D, "20"))
      )
  }

  test("version-12 rational components refuse bignums even when reduction would fit") {
    val big = "c249010000000000000000"
    val prop = proposal("8400f6a109d81e82" + big + big + "f6")
    assertEquals(
      Proposal.decode(node(hex(prop)), at11).map(proposedParams),
      Right(Vector(ConwayParam.A0(Rational.one)))
    )
    assertEquals(Proposal.decode(node(hex(prop)), at12), Left(unsignedFailure(DecodeField.A0, big)))
    val valid = proposal("8400f6a109d81e9f0101fff6")
    for v <- Vector(at11, at12) do
      assertEquals(
        Proposal.decode(node(hex(valid)), v).map(proposedParams),
        Right(Vector(ConwayParam.A0(Rational.one)))
      )
  }

  test("Alonzo-family auxiliary list records and Plutus V4 are accepted from version 12") {
    given ByteStrings = ByteStrings.of(at12)
    assertEquals(
      AuxiliaryScripts
        .read(hex("d90103a1058140"), Era.Conway, at12.value)
        .map(_.map(s => (s.language, s.code, s.hash))),
      Right(
        Vector(
          (
            PlutusLanguage.V4,
            hex(""),
            hex("65fc709a5e019b8aba76f6977c1c8770e4b36fa76f434efc588747b7")
          )
        )
      )
    )
    def submit(aux: String) = hex("84a3008001800200a0f5" + aux)
    val indefinite = "9fa080ff"
    assertEquals(
      unwrap(ConwayTx.fromEnvelope(submit(indefinite), StateLayout.Node11_1)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.AuxiliaryData))
    )
    assertEquals(
      unwrap(DijkstraTx.fromSubmission(submit(indefinite))).map(_.auxData.map(_.raw)),
      Right(Some(hex(indefinite)))
    )
    val v4 = "d90103a1058140"
    assertEquals(
      unwrap(ConwayTx.fromEnvelope(submit(v4), StateLayout.Node11_1)),
      Left(LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, 9, 12, 12))
    )
    assertEquals(
      unwrap(DijkstraTx.fromSubmission(submit(v4))).map(_.auxData.map(_.raw)),
      Right(Some(hex(v4)))
    )
    val v4Parts = Block.Transaction(hex("a3008001800200"), hex("a0"), Some(hex(v4)), true)
    val v4Envelope = submit(v4)
    val v3Parts =
      Block.Transaction(hex("a3008001800200"), hex("a0"), Some(hex("d90103a1048140")), true)
    for era <- Vector(Era.Alonzo, Era.Babbage, Era.Conway) do
      assertEquals(
        AuxiliaryScripts.read(hex(indefinite), era, at11.value)(using ByteStrings.of(at11)),
        Left(LedgerDecodeError.IndefiniteLength(DecodeField.AuxiliaryData))
      )
      assert(AuxiliaryScripts.read(hex(indefinite), era, at12.value).isRight)
      val expectedV4 =
        LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, at11.value, 12, 12)
      assertEquals(
        AuxiliaryScripts.read(hex(v4), era, at11.value)(using ByteStrings.of(at11)),
        Left(expectedV4)
      )
      val overwrittenBlock =
        DetachedRecordsReferenceSuite.block(
          era,
          hex("81a3008001800200" + "81a0" + "a200" + v4 + "00a0" + "80")
        )
      assertEquals(
        Block.decodeShelley(overwrittenBlock, _ => at8),
        Left(
          ChainError.Decode(
            DecodeField.Block,
            LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, 8, 12, 12)
          )
        )
      )
      val v4Dup = "d90103a205800580"
      val expectedV4At8 =
        LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, 8, 12, 12)
      assertEquals(
        AuxiliaryScripts.read(hex(v4Dup), era, at8.value)(using ByteStrings.of(at8)),
        Left(expectedV4At8)
      )
      assertEquals(
        EraDecodeRef.fromEnvelopeAt(hex("84a3008001800200a0f5" + v4Dup), era, at8),
        Left(expectedV4At8)
      )
      val overwrittenDupBlock =
        DetachedRecordsReferenceSuite.block(
          era,
          hex("81a3008001800200" + "81a0" + "a200" + v4Dup + "00a0" + "80")
        )
      assertEquals(
        Block.decodeShelley(overwrittenDupBlock, _ => at8),
        Left(ChainError.Decode(DecodeField.Block, expectedV4At8))
      )
      assert(AuxiliaryScripts.read(hex(v4), era, at12.value).isRight)
      assertEquals(
        EraDecodeRef.fromBlockAt(v4Parts, era, at11),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, 11, 12, 12))
      )
      assertEquals(
        EraDecodeRef.fromEnvelopeAt(v4Envelope, era, at11),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, 11, 12, 12))
      )
      assertEquals(
        EraDecodeRef.fromBlockAt(v4Parts, era, at12).map(_.auxRaw),
        Right(Some(hex(v4)))
      )
      assertEquals(
        EraDecodeRef.fromEnvelopeAt(v4Envelope, era, at12).map(_.auxRaw),
        Right(Some(hex(v4)))
      )
      assertEquals(
        EraDecodeRef.fromBlockAt(v3Parts, era, at8),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, 8, 9, 11))
      )
      assertEquals(
        EraDecodeRef.fromBlockAt(v3Parts, era, at9).map(_.auxRaw),
        Right(Some(hex("d90103a1048140")))
      )
  }

  // Allegra/TxAuxData.hs:185-210 always uses RecD; Mary/TxAuxData.hs:27-28 uses that type
  // (cardano-ledger f649f975). Only Alonzo's type changes its list reader at version 12.
  test("auxiliary indefinite lists at version 12 are restricted to the Alonzo family") {
    val auxiliary = hex("9fa080ff")
    val parts = Block.Transaction(hex("a3008001800200"), hex("a0"), Some(auxiliary), true)
    val envelope = hex("83a3008001800200a09fa080ff")
    val refused = LedgerDecodeError.IndefiniteLength(DecodeField.AuxiliaryData)
    for era <- Vector(Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway) do
      assertEquals(EraDecodeRef.fromBlock(parts, era), Left(refused), s"$era default block")
      assertEquals(
        EraDecodeRef.fromEnvelope(envelope, era),
        Left(refused),
        s"$era default envelope"
      )
      for version <- Vector(DecoderVersion.of(era), at11, at12) do
        given ByteStrings = ByteStrings.of(version)
        val expected: Either[LedgerDecodeError, Unit] =
          Either.cond(
            version.atLeast(12) && era.ordinal >= Era.Alonzo.ordinal,
            (),
            refused
          )
        assertEquals(
          EraDecodeRef.fromBlockAt(parts, era, version).void,
          expected,
          s"$era at ${version.value}: block"
        )
        assertEquals(
          EraDecodeRef.fromEnvelopeAt(envelope, era, version).void,
          expected,
          s"$era at ${version.value}: submission"
        )
        assertEquals(
          AuxiliaryScripts.read(auxiliary, era, version.value).void,
          expected,
          s"$era at ${version.value}: auxiliary"
        )
    assertEquals(
      unwrap(DijkstraTx.inBlock(blockTx(parts))).map(_.auxData.map(_.raw)),
      Right(Some(auxiliary))
    )
    assertEquals(
      unwrap(DijkstraTx.fromSubmission(envelope)).map(_.auxData.map(_.raw)),
      Right(Some(auxiliary))
    )
    val definite = hex("82a080")
    assertEquals(
      unwrap(DijkstraTx.inBlock(blockTx(parts.copy(auxiliaryData = Some(definite)))))
        .map(_.auxData.map(_.raw)),
      Right(Some(definite))
    )
  }

  for era <- Vector(Era.Allegra, Era.Mary) do
    test(s"$era auxiliary data retains detached RecD fields at version 12") {
      val auxiliary = hex("9fffa080")
      val parts = Block.Transaction(hex("a3008001800200"), hex("a0"), Some(auxiliary), true)
      val envelope = hex("83a3008001800200a09fffa080")
      val block = DetachedRecordsReferenceSuite.block(
        era,
        hex("81") ++ parts.body ++ hex("81") ++ parts.witnesses ++ hex("a100") ++ auxiliary
      )
      def transactions(decoded: Block): Vector[Block.Transaction] = decoded match
        case b: Block.Shelley => b.transactions
        case _                => Vector.empty

      assertEquals(EraDecodeRef.fromBlock(parts, era).map(_.auxRaw), Right(Some(auxiliary)))
      assertEquals(EraDecodeRef.fromEnvelope(envelope, era).map(_.auxRaw), Right(Some(auxiliary)))
      assertEquals(Block.decodeShelley(block).map(transactions), Right(Vector(parts)))
      for version <- Vector(DecoderVersion.of(era), at11, at12) do
        given ByteStrings = ByteStrings.of(version)
        assertEquals(
          AuxiliaryScripts.read(auxiliary, era, version.value),
          Right(Vector.empty),
          s"${version.value}: auxiliary"
        )
        assertEquals(
          Block.decodeShelley(block, _ => version).map(transactions),
          Right(Vector(parts)),
          s"${version.value}: whole block"
        )
    }

  test("historical auxiliary types refuse tag 259 and V4 even at version 12") {
    for
      era <- Vector(Era.Shelley, Era.Allegra, Era.Mary)
      auxiliary <- Vector(hex("d90103a0"), hex("d90103a1058140"))
    do
      val body = hex(if era == Era.Shelley then "a40080018002000300" else "a3008001800200")
      val parts = Block.Transaction(body, hex("a0"), Some(auxiliary), true)
      val envelope = hex("83") ++ body ++ hex("a0") ++ auxiliary
      val refused = LedgerDecodeError.Expected(
        DecodeField.AuxiliaryData,
        if era == Era.Shelley then LedgerDecodeError.Shape.Map
        else LedgerDecodeError.Shape.ArrayOrMap,
        node(auxiliary).value
      )
      val readBlock = era match
        case Era.Shelley => unwrap(ShelleyTx.decode(parts, StateLayout.Node11_1))
        case Era.Allegra => unwrap(AllegraTx.decode(parts, StateLayout.Node11_1))
        case Era.Mary    => unwrap(MaryTx.decode(parts, StateLayout.Node11_1))
        case other       => fail(s"unexpected era: $other")
      val readEnv = era match
        case Era.Shelley => unwrap(ShelleyTx.fromEnvelope(envelope, StateLayout.Node11_1))
        case Era.Allegra => unwrap(AllegraTx.fromEnvelope(envelope, StateLayout.Node11_1))
        case Era.Mary    => unwrap(MaryTx.fromEnvelope(envelope, StateLayout.Node11_1))
        case other       => fail(s"unexpected era: $other")
      assertEquals(readBlock, Left(refused), s"$era default block")
      assertEquals(readEnv, Left(refused), s"$era default envelope")
      for version <- Vector(DecoderVersion.of(era), at11, at12) do
        given ByteStrings = ByteStrings.of(version)
        assertEquals(AuxiliaryScripts.read(auxiliary, era, version.value), Left(refused))
  }

  test("witness script languages remain tied to the era") {
    val plutusV2 = hex("a1068140")
    assertEquals(
      unwrap(AlonzoTxWits.decode(plutusV2)),
      Left(LedgerDecodeError.UnsupportedLanguage(ScriptKind.PlutusV2, ScriptKind.PlutusV1))
    )
    assert(BabbageTxWits.decode(plutusV2).isRight)
    val timelock = hex("a10181820400")
    assert(unwrap(ShelleyTxWits.decode(timelock)) match {
      case Left(
            LedgerDecodeError.NativeScript(
              NativeScript.DecodeError.Malformed(LedgerDecodeError.TaggedArity(_, _, _))
            )
          ) =>
        true
      case _ => false
    })
    assert(AllegraTxWits.decode(timelock).isRight)
  }

  test("Alonzo+ witness sets refuse duplicate vkeys, native scripts and datums from version 12") {
    val vkey = "825820" + "11" * 32 + "5840" + "22" * 64
    val script = "8200581c" + "33" * 28
    val cases = Vector(
      ("a10082" + vkey + vkey, DecodeField.VkeyWitnesses),
      ("a10182" + script + script, DecodeField.NativeScripts),
      ("a104820000", DecodeField.Datums)
    )
    val eras: Vector[(String, (Bytes, DecoderVersion) => Either[LedgerDecodeError, Unit])] =
      Vector(
        ("Alonzo", (raw, v) => unwrap(AlonzoTxWits.decodeAt(raw, v).void)),
        ("Babbage", (raw, v) => unwrap(BabbageTxWits.decodeAt(raw, v).void)),
        ("Conway", (raw, v) => unwrap(ConwayTxWits.decodeAt(raw, v).void))
      )
    for
      (eraName, decodeWits) <- eras
      (raw, field) <- cases
    do
      assert(decodeWits(hex(raw), at11).isRight, s"$eraName $field at 11")
      assertEquals(
        decodeWits(hex(raw), at12),
        Left(LedgerDecodeError.DuplicateElement(field)),
        s"$eraName $field at 12"
      )
    for (raw, field) <- cases do
      assertEquals(
        unwrap(DijkstraTxWits.decode(node(hex(raw)))),
        Left(LedgerDecodeError.DuplicateElement(field))
      )
    for (eraName, decodeWits) <- eras do
      assert(decodeWits(hex("a10080"), at8).isRight, s"$eraName empty vkeys at 8")
      assertEquals(
        decodeWits(hex("a10080"), at9),
        Left(LedgerDecodeError.Empty(DecodeField.VkeyWitnesses)),
        s"$eraName empty vkeys at 9"
      )
    assertEquals(
      ShelleyTxWits.decode(hex("a10082" + vkey + vkey)).map(_.vkeys.size),
      Right(1)
    )
    assert(ShelleyTxWits.decode(hex("a10080")).isRight)
    assert(unwrap(ShelleyTxWits.decode(hex("a100d9010280"))) match {
      case Left(
            LedgerDecodeError
              .Expected(DecodeField.VkeyWitnesses, LedgerDecodeError.Shape.Array, _)
          ) =>
        true
      case _ => false
    })
  }

  test("redeemers must use the map form from version 12, retaining last-wins map entries") {
    val listed = hex("a1058184000000820000")
    val mapped = hex("a105a282000082008200008200008201820000")
    val eras: Vector[
      (String, (Bytes, DecoderVersion) => Either[LedgerDecodeError, Vector[Bytes]])
    ] = Vector(
      (
        "Alonzo",
        (raw, v) =>
          unwrap(AlonzoTxWits.decodeAt(raw, v)).map(
            _.redeemers.entries.values.map(_._1.originalBytes).toVector
          )
      ),
      (
        "Babbage",
        (raw, v) =>
          unwrap(BabbageTxWits.decodeAt(raw, v)).map(
            _.redeemers.entries.values.map(_._1.originalBytes).toVector
          )
      ),
      (
        "Conway",
        (raw, v) =>
          unwrap(ConwayTxWits.decodeAt(raw, v)).map(
            _.redeemers.entries.values.map(_._1.originalBytes).toVector
          )
      )
    )
    for (eraName, decodeRedeemers) <- eras do
      assertEquals(decodeRedeemers(listed, at8).map(_ => ()), Right(()), s"$eraName listed at 8")
      assertEquals(
        decodeRedeemers(listed, at11).map(_ => ()),
        Right(()),
        s"$eraName listed at 11"
      )
      assertEquals(
        decodeRedeemers(listed, at12),
        Left(
          LedgerDecodeError.Expected(
            DecodeField.Redeemers,
            LedgerDecodeError.Shape.Map,
            node(hex("8184000000820000")).value
          )
        ),
        s"$eraName listed at 12"
      )
      assertEquals(
        decodeRedeemers(mapped, at8),
        Left(
          LedgerDecodeError.Expected(
            DecodeField.Redeemers,
            LedgerDecodeError.Shape.Array,
            node(hex("a282000082008200008200008201820000")).value
          )
        ),
        s"$eraName mapped at 8"
      )
      assert(decodeRedeemers(mapped, at9).isRight, s"$eraName mapped at 9")
      assert(decodeRedeemers(hex("a10580"), at8).isRight, s"$eraName empty redeemers at 8")
      assertEquals(
        decodeRedeemers(hex("a10580"), at9),
        Left(LedgerDecodeError.Empty(DecodeField.Redeemers)),
        s"$eraName empty redeemers at 9"
      )
      assertEquals(
        decodeRedeemers(mapped, at12),
        Right(Vector(hex("01"))),
        s"$eraName mapped last-wins at 12"
      )
  }

  test("a body reads its inputs, withdrawals and certificates at the version given (9)") {
    val duplicate = LedgerDecodeError.DuplicateElement(DecodeField.Inputs)
    // `decodeSetEnforceNoDuplicates` from 9 (`Decoder.hs`, f649f975); `Set.fromList` below it
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(duplicateInputs, StateLayout.Node11_1, at8))
        .map(_.spendInputs.size),
      Right(1)
    )
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(duplicateInputs, StateLayout.Node11_1, at9)),
      Left(duplicate)
    )
    assertEquals(
      unwrap(ConwayTxBody.decode(duplicateInputs, StateLayout.Node11_1)),
      Left(duplicate)
    )
    for v <- DecoderVersion.range(Era.Conway).versions do
      assertEquals(
        unwrap(ConwayTxBody.decodeAt(duplicateInputs, StateLayout.Node11_1, v)),
        Left(duplicate),
        s"${v.value}"
      )
    // the same account withdrawn twice: refused from 9, the last kept below it
    val withdrawals = hex("a400800180020005a2" + account + "00" + account + "01")
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(withdrawals, StateLayout.Node11_1, at8))
        .map(_.withdrawals.unWithdrawals.size),
      Right(1)
    )
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(withdrawals, StateLayout.Node11_1, at9)),
      Left(LedgerDecodeError.DuplicateElement(DecodeField.Withdrawals))
    )
    for (eraName, decodeBody) <- Vector(
        (
          "Alonzo",
          (raw: Bytes, v: DecoderVersion) =>
            unwrap(AlonzoTxBody.decodeAt(raw, StateLayout.Node11_1, v))
              .map(_.withdrawals.unWithdrawals.size)
        ),
        (
          "Babbage",
          (raw: Bytes, v: DecoderVersion) =>
            unwrap(BabbageTxBody.decodeAt(raw, StateLayout.Node11_1, v))
              .map(_.withdrawals.unWithdrawals.size)
        )
      )
    do
      assertEquals(decodeBody(withdrawals, at8), Right(1), s"$eraName withdrawals at 8")
      assertEquals(
        decodeBody(withdrawals, at9),
        Left(LedgerDecodeError.DuplicateElement(DecodeField.Withdrawals)),
        s"$eraName withdrawals at 9"
      )
    val dupProposers = hex("82a2581c" + "11" * 28 + "a0581c" + "11" * 28 + "a000")
    assertEquals(
      KeptUpdate
        .decodeAt[xyz.kd5ujc.scarab.ledger.state.Alonzo](node(dupProposers), at8)
        .map(_.update.proposals.updates.size),
      Right(1)
    )
    assertEquals(
      KeptUpdate.decodeAt[xyz.kd5ujc.scarab.ledger.state.Alonzo](node(dupProposers), at9),
      Left(LedgerDecodeError.DuplicateElement(DecodeField.ProposedUpdates))
    )
    val dupCerts = hex("a4008001800200048282008200581c" + "11" * 28 + "82008200581c" + "11" * 28)
    val taggedEmptyCerts = hex("a400800180020004d9010280")
    for (eraName, certsCount) <- Vector(
        (
          "Alonzo",
          (raw: Bytes, v: DecoderVersion) =>
            unwrap(AlonzoTxBody.decodeAt(raw, StateLayout.Node11_1, v)).map(_.certs.size)
        ),
        (
          "Babbage",
          (raw: Bytes, v: DecoderVersion) =>
            unwrap(BabbageTxBody.decodeAt(raw, StateLayout.Node11_1, v)).map(_.certs.size)
        )
      )
    do
      assertEquals(
        certsCount(dupCerts, at9),
        Right(2),
        s"$eraName StrictSeq keeps duplicate certs at 9"
      )
      assert(
        certsCount(taggedEmptyCerts, at9) match {
          case Left(
                LedgerDecodeError
                  .Expected(DecodeField.Certificates, LedgerDecodeError.Shape.Array, _)
              ) =>
            true
          case _ => false
        },
        s"$eraName StrictSeq refuses tag 258 at 9"
      )
    // the body's certificates are read at the body's version
    val certificates = hex("a40080018002000481") ++ registration
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(certificates, StateLayout.Node11_1, at8))
        .map(_.certs.toVector.flatMap(EraTxCert.conway.getRegPoolTxCert).map(_.owners.size)),
      Right(Vector(1))
    )
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(certificates, StateLayout.Node11_1, at9)),
      Left(LedgerDecodeError.DuplicateElement(DecodeField.PoolOwners))
    )
    // `a40080018002000480` has key 4 present with an empty certificate set, so even at
    // version 8 `ConwayTxBody` refuses it as `Empty(Certificates)`, whereas `a3008001800200`
    // omits key 4 and is accepted
    assert(ConwayTxBody.decodeAt(hex("a3008001800200"), StateLayout.Node11_1, at8).isRight)
    assertEquals(
      unwrap(ConwayTxBody.decodeAt(hex("a40080018002000480"), StateLayout.Node11_1, at8)),
      Left(LedgerDecodeError.Empty(DecodeField.Certificates))
    )
  }

  test("a certificate reads its pool owners and its anchor's url at the version given (9)") {
    assertEquals(
      unwrap(decodeConwayCert(node(registration), at8)).map {
        case ConwayTxCert.ConwayTxCertPool(PoolCert.RegPool(p)) => p.owners.size
        case _                                                  => 0
      },
      Right(1)
    )
    assertEquals(
      unwrap(decodeConwayCert(node(registration), at9)),
      Left(LedgerDecodeError.DuplicateElement(DecodeField.PoolOwners))
    )
    // `textDecCBOR 64` below 9 and 128 from it (`BaseTypes.hs:644-697`, f649f975)
    val url = "7864" + "61" * 100
    val drep = node(hex("841082" + "00581c" + "11" * 28 + "0082" + url + "5820" + "22" * 32))
    assertEquals(
      unwrap(decodeConwayCert(drep, at8)),
      Left(LedgerDecodeError.TextTooLong(DecodeField.AnchorUrl, 64, 100))
    )
    assert(decodeConwayCert(drep, at9).isRight)
    val alonzoUrl65 = ReferenceCorpus
      .load(ReferenceCorpus.Corpus.UrlLength)
      .fold(e => fail(e.toString), identity)
      .find(_.id == "alonzo-body-pool-registration-metadata-url-65-bytes")
      .getOrElse(fail("missing alonzo 65-byte url case"))
    for v <- List(DecoderVersion.of(Era.Alonzo), at8) do
      assertEquals(
        unwrap(AlonzoTxBody.decodeAt(alonzoUrl65.raw, StateLayout.Node11_1, v)),
        Left(LedgerDecodeError.TextTooLong(DecodeField.PoolMetadataURL, 64, 65))
      )
      assertEquals(
        EraDecodeRef.bodyMetaAt(alonzoUrl65.raw, Era.Alonzo, v),
        Left(LedgerDecodeError.TextTooLong(DecodeField.PoolMetadataURL, 64, 65))
      )
    assert(AlonzoTxBody.decodeAt(alonzoUrl65.raw, StateLayout.Node11_1, at9).isRight)
    assert(EraDecodeRef.bodyMetaAt(alonzoUrl65.raw, Era.Alonzo, at9).isRight)
  }

  test("a witness set reads its lists and chain codes at the version given (9, 12)") {
    // `decodeNonEmptyList` from 9 (`Alonzo/TxWits.hs`, f649f975)
    val empty = hex("a10080")
    assertEquals(
      unwrap(ConwayTxWits.decodeAt(empty, at8)).map(_.vkeys.toVector),
      Right(Vector.empty)
    )
    assertEquals(
      unwrap(ConwayTxWits.decodeAt(empty, at9)),
      Left(LedgerDecodeError.Empty(DecodeField.VkeyWitnesses))
    )
    // `DecCBOR ChainCode` checks 32 bytes from 12 (`Keys/Bootstrap.hs:72-78`, f649f975)
    for v <- DecoderVersion.range(Era.Conway).versions do
      assertEquals(
        unwrap(ConwayTxWits.decodeAt(chainCode31, v)).map(_.bootstrap.map(_.chainCode.size)),
        Right(Vector(31)),
        s"${v.value}"
      )
    assertEquals(
      unwrap(ConwayTxWits.decodeAt(chainCode31, at12)),
      Left(LedgerDecodeError.ByteLength(DecodeField.ChainCode, 32, 31))
    )
  }

  test("a transaction reads its body and auxiliary data at the version given (9)") {
    assertEquals(
      unwrap(ConwayTx.fromEnvelopeAt(transaction, StateLayout.Node11_1, at8))
        .map(_.body.spendInputs.size),
      Right(1)
    )
    assertEquals(
      unwrap(ConwayTx.fromEnvelopeAt(transaction, StateLayout.Node11_1, at9)),
      Left(LedgerDecodeError.DuplicateElement(DecodeField.Inputs))
    )
    // a metadata label written twice: refused from 9 (`decodeMetadata`, `Metadata.hs`, f649f975)
    val label0 = Unsigned.lit[Unsigned.Width.W64](0)
    given Ordering[Unsigned[Unsigned.Width.W64]] = Ordering.by(_.value)
    val labels = hex("a200010002")
    val duplicateLabels = LedgerDecodeError.DuplicateKey(DecodeField.MetadataLabels)
    val whole = hex("84a3008001800200a0f5") ++ labels
    assertEquals(
      ConwayTx.fromEnvelopeAt(whole, StateLayout.Node11_1, at8).map(_.auxData.map(_.metadata)),
      Right(Some(SortedMap(label0 -> Metadatum.Num(2))))
    )
    assertEquals(
      unwrap(ConwayTx.fromEnvelopeAt(whole, StateLayout.Node11_1, at9)),
      Left(duplicateLabels)
    )
    val parts = Block.Transaction(hex("a3008001800200"), hex("a0"), Some(labels), true)
    assertEquals(
      ConwayTx.decodeAt(parts, StateLayout.Node11_1, at8).map(_.auxData.map(_.metadata)),
      Right(Some(SortedMap(label0 -> Metadatum.Num(2))))
    )
    assertEquals(
      unwrap(ConwayTx.decodeAt(parts, StateLayout.Node11_1, at9)),
      Left(duplicateLabels)
    )
    val longMeta = hex("a1007841" + "61" * 65)
    val at2 = DecoderVersion.of(Era.Shelley)
    val at3 = DecoderVersion.of(Era.Allegra)
    val auxDecoders: Vector[
      (
          String,
          (Bytes, DecoderVersion) => Either[LedgerDecodeError, SortedMap[Unsigned[
            Unsigned.Width.W64
          ], Metadatum]]
      )
    ] =
      Vector(
        ("Shelley", (raw, v) => unwrap(ShelleyTxAuxData.decodeAt(raw, v).map(_.metadata))),
        ("Allegra", (raw, v) => unwrap(AllegraTxAuxData.decodeAt(raw, v).map(_.rep.metadata))),
        ("Mary", (raw, v) => unwrap(MaryTxAuxData.decodeAt(raw, v).map(_.rep.metadata))),
        ("Alonzo", (raw, v) => unwrap(AlonzoTxAuxData.decodeAt(raw, v).map(_.metadata))),
        ("Babbage", (raw, v) => unwrap(BabbageTxAuxData.decodeAt(raw, v).map(_.metadata))),
        ("Conway", (raw, v) => unwrap(ConwayTxAuxData.decodeAt(raw, v).map(_.metadata)))
      )
    for (eraName, decodeAux) <- auxDecoders do
      assertEquals(
        decodeAux(labels, at8),
        Right(SortedMap(label0 -> Metadatum.Num(2))),
        s"$eraName duplicate labels at 8"
      )
      assertEquals(
        decodeAux(labels, at9),
        Left(duplicateLabels),
        s"$eraName duplicate labels at 9"
      )
      assert(decodeAux(longMeta, at2).isRight, s"$eraName 65-byte metadatum at 2")
      assertEquals(
        decodeAux(longMeta, at3),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.MetadataByteLength, 65, 0, 64)),
        s"$eraName 65-byte metadatum at 3"
      )
    val mirCred = "8200581c" + "11" * 28
    val dupMir = hex("82068200a2" + mirCred + "01" + mirCred + "02")
    xyz.kd5ujc.scarab.ledger.era.ShelleyTxCerts
      .decode(node(dupMir), at8, StateLayout.Node11_1) match
      case Right(
            ShelleyTxCertRep.ShelleyTxCertMir(
              MIRCert(MIRPot.ReservesMIR, MIRTarget.StakeAddressesMIR(m))
            )
          ) =>
        assertEquals(m.values.toVector, Vector(DeltaCoin(2)))
      case other => fail(s"expected MIR reserves cert with last amount 2 at v8, got $other")
    assertEquals(
      unwrap(
        xyz.kd5ujc.scarab.ledger.era.ShelleyTxCerts
          .decode(node(dupMir), at9, StateLayout.Node11_1)
      ),
      Left(LedgerDecodeError.DuplicateKey(DecodeField.MIRMap))
    )
  }

  test("a header reads its byte strings at the version given (12)") {
    // `decodeBytes` takes a chunked string from 12 only (`Decoder.hs:350-373`, f649f975)
    val definite = hex("82" + headerBody + "5901c0" + "08" * 448)
    val chunked = hex("82" + headerBody + "5f" + ("5900e0" + "08" * 224) * 2 + "ff")
    val read = Header.fromRaw(Era.Conway, definite).map(_.signable)
    assert(read.isRight, s"$read")
    assert(Header.fromRaw(Era.Conway, chunked, at11) match {
      case Left(
            ChainError
              .Decode(DecodeField.Header, LedgerDecodeError.IndefiniteLength(DecodeField.Header))
          ) =>
        true
      case _ => false
    })
    assertEquals(Header.fromRaw(Era.Conway, chunked, at12).map(_.signable), read)
  }

  test("a block passes its explicit version to the header's byte-string decoder") {
    val chunked = hex("82" + headerBody + "5f" + ("5900e0" + "08" * 224) * 2 + "ff")
    val raw = hex("820785") ++ chunked ++ hex("8080a080")
    val header = Header.fromRaw(Era.Conway, chunked, at12).fold(e => fail(s"$e"), identity)
    assert(Block.decodeShelley(raw) match {
      case Left(
            ChainError
              .Decode(DecodeField.Header, LedgerDecodeError.IndefiniteLength(DecodeField.Header))
          ) =>
        true
      case _ => false
    })
    assert(Block.decodeShelley(raw, _ => at11) match {
      case Left(
            ChainError
              .Decode(DecodeField.Header, LedgerDecodeError.IndefiniteLength(DecodeField.Header))
          ) =>
        true
      case _ => false
    })
    assertEquals(
      Block.decodeShelley(raw, _ => at12).map {
        case b: Block.Shelley => b.header
        case other            => fail(s"expected Shelley block, got $other")
      },
      Right(header)
    )
  }

  test("both transaction entry points pass their explicit version to the witness decoder") {
    val parts = Block.Transaction(hex("a3008001800200"), chainCode31, None, true)
    val raw = TxEnvelope.envelope(parts)
    val refused = Left(LedgerDecodeError.ByteLength(DecodeField.ChainCode, 32, 31))
    assertEquals(
      EraDecodeRef.fromBlockAt(parts, Era.Conway, at11).map(_.bootstrap.map(_.chainCode.size)),
      Right(Vector(31))
    )
    assertEquals(
      EraDecodeRef.fromEnvelopeAt(raw, Era.Conway, at11).map(_.bootstrap.map(_.chainCode.size)),
      Right(Vector(31))
    )
    assertEquals(EraDecodeRef.fromBlockAt(parts, Era.Conway, at12), refused)
    assertEquals(EraDecodeRef.fromEnvelopeAt(raw, Era.Conway, at12), refused)
  }

  test("a block reads its records, header and auxiliary data at the version given (9, 12)") {
    // a block body whose auxiliary data names the one transaction twice: `decodeIntMap` refuses it
    // from 9 and keeps the last entry below it
    val aux = DetachedRecordsReferenceSuite.block(
      Era.Conway,
      hex("81a0" + "81a0" + "a2" + "00a10001" + "00a10002" + "80")
    )
    assertEquals(
      Block.decodeShelley(aux, _ => at8).map {
        case b: Block.Shelley => b.transactions.map(_.auxiliaryData)
        case _                => Vector.empty
      },
      Right(Vector(Some(hex("a10002"))))
    )
    assertEquals(
      Block.decodeShelley(aux, _ => at9),
      Left(
        ChainError.Decode(
          DecodeField.Block,
          LedgerDecodeError.DuplicateKey(DecodeField.AuxiliaryData)
        )
      )
    )
    // a block whose header is a detached record: read at every version under Release11_1 (which
    // uses RecD unconditionally, f649f975 Praos/BlockHeader.hs:203-229), below version 12 under
    // Release11_2 (RecD there, decodeRecordNamed from 12: cardano-protocol 0.2.0.3, 526942ec
    // BlockHeader.hs:207-248) and refused at 12 under Release11_2 and Leios (decodeRecordNamed,
    // DetachedRecords.Shapes)
    val detached = rows
      .find(r => r.source == "header-decoding" && r.name == "babbage block detached header")
      .map(r => hex("8206") ++ r.raw)
      .getOrElse(fail("no detached Babbage block in the header-decoding corpus"))
    for v <- DecoderVersion.range(Era.Babbage).versions do
      assert(Block.decodeShelley(detached, _ => v).isRight, s"${v.value}")
    assert(Block.decodeShelley(detached, _ => at12).isRight, "no-build decodeShelley at v12")
    assert(Block.decode(detached, BigInt(21600), _ => at12).isRight, "no-build decode at v12")
    assert(Block.decodeShelley(detached, _ => at12, ReferenceBuild.Release11_1).isRight)
    for v <- DecoderVersion.range(Era.Babbage).versions do
      assert(
        Block.decodeShelley(detached, _ => v, ReferenceBuild.Release11_2).isRight,
        s"Release11_2 at ${v.value}"
      )
    for build <- Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios) do
      assert(
        Block.decodeShelley(detached, _ => at12, build) match {
          case Left(
                ChainError.Decode(
                  DecodeField.Block,
                  LedgerDecodeError.Syntax(Cbor.Error.TrailingBytes)
                )
              ) =>
            true
          case _ => false
        },
        build.toString
      )
  }

  test("Shelley's outer detached transaction record still reads at version 12") {
    val row = rows
      .find(r =>
        r.source == "recd-detached" && r.name == "shelley transaction detached transaction"
      )
      .getOrElse(fail("missing recorded detached Shelley transaction"))
    assert(accepted(read(row, None)))
    assert(accepted(read(row, Some(at12))))
  }

  test("a body, a witness set and a transaction read detached records below 12 only") {
    for kind <- Vector(Kind.Body, Kind.Witnesses, Kind.Transaction) do
      val detached = rows.filter(r =>
        r.source == "recd-detached" && r.era == Era.Conway && r.kind == kind &&
          DetachedRecords.mayHold(r.raw) && accepted(read(r, None))
      )
      assert(detached.nonEmpty, s"no accepted detached Conway $kind")
      assert(
        detached.exists(r => !accepted(read(r, Some(at12)))),
        s"every detached Conway $kind read at 12"
      )
  }

  private val rows: Vector[Row] = load.fold(e => fail(e.toString), identity)

  test("the corpora hold each Shelley-based era's bodies, witness sets, transactions and headers") {
    for era <- Shelley do
      for kind <- Vector(Kind.Body, Kind.Transaction) do
        assert(rows.exists(r => r.era == era && r.kind == kind), s"no $era $kind")
      assert(
        rows.exists(r => r.era == era && Set(Kind.Witnesses, Kind.Transaction).contains(r.kind)),
        s"no $era witness set"
      )
    for era <- Vector(Era.Shelley, Era.Alonzo, Era.Babbage, Era.Conway) do
      for kind <- Vector(Kind.Header, Kind.Block) do
        assert(rows.exists(r => r.era == era && r.kind == kind), s"no $era $kind")
    for era <- Vector(Era.Alonzo, Era.Babbage, Era.Conway) do
      assert(rows.exists(r => r.era == era && r.kind == Kind.BlockBody), s"no $era block body")
  }

  for era <- Shelley do
    test(s"every version of $era's range reads the corpora as its own version does") {
      val own = rows.filter(_.era == era)
      for
        row <- own
        v <- DecoderVersion.range(era).versions
      do
        assertEquals(
          read(row, Some(v)),
          read(row, None),
          s"${row.source}: ${row.name} at ${v.value}"
        )
    }

object DecoderVersionSuite:
  val Shelley: Vector[Era] =
    Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)

  def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => sys.error(e.toString), identity)

  def node(b: Bytes): xyz.kd5ujc.scarab.codec.Node =
    CborRead.decode(b).fold(e => sys.error(e.toString), identity)

  def version(era: Era, major: Int): DecoderVersion =
    DecoderVersion.at(era, major).fold(e => sys.error(e.toString), identity)

  private val input = "825820" + "11" * 32 + "00"

  /** A testnet key reward account. */
  private val account = "581de0" + "11" * 28

  /** A pool registration whose two owners are one key: `decodeSet` refuses it from 9. */
  val registration: Bytes =
    val owner = "581c" + "11" * 28
    hex(
      "8a03581c" + "00" * 28 + "5820" + "00" * 32 + "0000d81e820001581de0" + "00" * 28 + "82" +
        owner + owner + "80" + "f6"
    )

  /** A Praos header body of protocol version 9.0 (`Praos/BlockHeader.hs:203-229`, f649f975). */
  val headerBody: String =
    "8a" + "01" + "02" + "f6" + "5820" + "03" * 32 + "5820" + "04" * 32 + "82" + "5840" +
      "01" * 64 + "5850" + "02" * 80 + "00" + "5820" + "05" * 32 + "84" + "5820" + "06" * 32 +
      "00" + "00" + "5840" + "07" * 64 + "82" + "09" + "00"

  /** Whether an entry point read a line. */
  def accepted(r: Read): Boolean = r match
    case Read.Body(result)                => result.isRight
    case Read.Witnesses(result)           => result.isRight
    case Read.Transaction(result)         => result.isRight
    case Read.Header(result)              => result.isRight
    case Read.Block(result, transactions) => result.isRight && transactions.forall(_.isRight)

  /** A Conway body of one input written twice, no outputs and no fee. */
  val duplicateInputs: Bytes = hex("a300" + "82" + input + input + "0180" + "0200")

  /** A Conway transaction of that body, an empty witness set and no auxiliary data. */
  val transaction: Bytes = hex("84") ++ duplicateInputs ++ hex("a0f5f6")

  /** A witness set of one bootstrap witness whose chain code is 31 bytes. */
  val chainCode31: Bytes =
    hex("a10281845820" + "22" * 32 + "5840" + "33" * 64 + "581f" + "44" * 31 + "41a0")

  enum Kind(val wire: String):
    case Body extends Kind("body")
    case Witnesses extends Kind("witnesses")
    case Transaction extends Kind("transaction")
    case Header extends Kind("header")
    case Block extends Kind("block")
    case BlockBody extends Kind("blockbody")

  /** A line of a reference corpus, of a part one of the entry points reads. */
  final case class Row(source: String, name: String, era: Era, kind: Kind, raw: Bytes)

  /** What an entry point read from a line at a version (`None`: the era's own), refusals included.
    */
  enum Read:
    case Body(result: Either[LedgerDecodeError, Bytes])
    case Witnesses(result: Either[LedgerDecodeError, Bytes])
    case Transaction(result: Either[LedgerDecodeError, EraDecodeRef.Decoded])
    case Header(result: Either[ChainError, xyz.kd5ujc.scarab.ledger.Header.Shelley])
    case Block(
        result: Either[ChainError, xyz.kd5ujc.scarab.ledger.Block],
        transactions: Vector[Either[LedgerDecodeError, EraDecodeRef.Decoded]]
    )

  def read(row: Row, at: Option[DecoderVersion]): Read =
    val era = row.era
    def blockOf(raw: Bytes) =
      val block = at.fold(xyz.kd5ujc.scarab.ledger.Block.decodeShelley(raw))(v =>
        xyz.kd5ujc.scarab.ledger.Block.decodeShelley(raw, _ => v)
      )
      val transactions = block.toOption.toVector.flatMap {
        case b: xyz.kd5ujc.scarab.ledger.Block.Shelley =>
          b.transactions.map(t =>
            at.fold(EraDecodeRef.fromBlock(t, era))(EraDecodeRef.fromBlockAt(t, era, _))
          )
        case _ => Vector.empty
      }
      Read.Block(block, transactions)
    row.kind match
      case Kind.Body =>
        Read.Body(
          at.fold(EraDecodeRef.bodyRaw(row.raw, era))(EraDecodeRef.bodyRawAt(row.raw, era, _))
        )
      case Kind.Witnesses =>
        Read.Witnesses(
          at.fold(EraDecodeRef.witsRaw(row.raw, era))(EraDecodeRef.witsRawAt(row.raw, era, _))
        )
      case Kind.Transaction =>
        Read.Transaction(
          at.fold(EraDecodeRef.fromEnvelope(row.raw, era))(
            EraDecodeRef.fromEnvelopeAt(row.raw, era, _)
          )
        )
      case Kind.Header =>
        Read.Header(
          at.fold(xyz.kd5ujc.scarab.ledger.Header.fromRaw(era, row.raw))(
            xyz.kd5ujc.scarab.ledger.Header.fromRaw(era, row.raw, _)
          )
        )
      case Kind.Block =>
        blockOf(hex("82" + f"${era.blockTag}%02x") ++ row.raw)
      case Kind.BlockBody =>
        blockOf(DetachedRecordsReferenceSuite.block(era, row.raw))

  /** The corpora of the reference's verdicts on each era's parts, read by the decoders of each. */
  val Sources: Vector[String] = Vector(
    "era-decoders",
    "recd-detached",
    "recd-records",
    "tx-envelope",
    "header-decoding"
  )

  enum LoadError:
    case Unreadable(path: Path, cause: Throwable)
    case Line(path: Path, number: Int, cause: io.circe.Error)

  private val eras: Map[String, Era] = Era.values.map(e => e.toString.toLowerCase -> e).toMap

  /** A line of a part this suite reads, of a Shelley-based era; any other is `None`. */
  private def line(source: String): Decoder[Option[Row]] = Decoder.instance { c =>
    for
      name <- c.get[String]("name")
      era <- c.get[String]("era").map(eras.get)
      kind <- c.get[String]("kind").map(k => Kind.values.find(_.wire == k))
      raw <- c
        .get[String]("bytes")
        .flatMap(h =>
          Bytes.fromHex(h).leftMap(e => io.circe.DecodingFailure(s"bytes: $e", c.history))
        )
    yield (era.filter(Shelley.contains), kind).mapN((e, k) => Row(source, name, e, k, raw))
  }

  def load: Either[LoadError, Vector[Row]] =
    Sources.flatTraverse { source =>
      val path = Path.of(s"fixtures/reference/$source/cases.jsonl")
      Either
        .catchNonFatal(Files.readAllLines(path).asScala.toVector)
        .leftMap(LoadError.Unreadable(path, _))
        .flatMap(
          _.zipWithIndex
            .filter(_._1.nonEmpty)
            .traverse((text, i) =>
              parser
                .decode[Option[Row]](text)(using line(source))
                .leftMap(LoadError.Line(path, i + 1, _))
            )
            .map(_.flatten)
        )
    }
