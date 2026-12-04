// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import scala.collection.immutable.SortedSet
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.{
  AuxiliaryScripts,
  ByteStrings,
  CborRead,
  Certificate,
  DecodeField,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  Metadatum,
  Tx,
  TxBody as FlatTxBody,
  Witnesses as FlatWitnesses
}
import xyz.kd5ujc.scarab.ledger.era.{EarlyEraTestKit, KeptUpdate}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit.{AuxView, WitsView}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Shelley}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Comparisons of Shelley's transactions against the node's flat decoder at Shelley
  * ([[Tx.fromBlock]]): the era's values projected onto the flat ones, field by field
  * ([[bodyDifferences]], [[witsDifferences]], [[auxDifferences]], [[txDifferences]]).
  */
object ShelleyTestKit extends munit.Assertions:
  private val version: DecoderVersion = DecoderVersion.of(Era.Shelley)

  /** One field of the era's value against the flat value's, a difference named by the field. */
  private def check[A](field: String, era: A, flat: A): Vector[String] =
    if era == flat then Vector.empty else Vector(s"$field: era $era, flat $flat")

  def flatCert(c: ShelleyTxCert): Certificate = BabbageTestKit.flatCertRep(c.rep)

  /** Where the body projected onto the flat body's fields differs from it: the update proposal both
    * as the bytes the node stores and as its values and proposals read from them by the typed
    * update's stored reader ([[KeptUpdate.fromStored]]), the withdrawals by reward account, a pool
    * registration's parameters whole, its voting key at `layout` and its metadata hash among them,
    * and the fields of later eras, which the flat body leaves empty, compared as empty
    * ([[EarlyEraTestKit]]).
    */
  def bodyDifferences(era: ShelleyTxBody, flat: FlatTxBody, layout: StateLayout): Vector[String] =
    val pools = era.certs.flatMap(ShelleyTxCert.instance.getRegPoolTxCert)
    AlonzoTestKit.poolKeyDifferences(pools.map(_.blsKey), flat, layout) ++
      EarlyEraTestKit.poolMetadataDifferences(pools, flat) ++
      EarlyEraTestKit.withdrawalDifferences(era.withdrawals, flat) ++
      EarlyEraTestKit.proposalDifferences[Shelley](era.update, flat.update) ++
      EarlyEraTestKit.laterEraDifferences(flat) ++ Vector(
        check("raw", era.raw, flat.raw),
        check("id", era.id, flat.id),
        check("inputs", era.inputs, SortedSet.from(flat.inputs)),
        check("outputs", era.outputs.map(ShelleyTxOut.toStored), flat.outputs),
        check("fee", era.fee, Coin(flat.fee)),
        check("time to live", Option(era.ttl.toBigInt), flat.ttl),
        check("certificates", era.certs.map(flatCert), flat.certificates),
        check("update bytes", era.update.map(_.stored), flat.update),
        check(
          "update values",
          era.update.map(u => Right(u.update)),
          flat.update.map(KeptUpdate.fromStored[Shelley](_).map(_.update))
        ),
        check("auxiliary data hash", era.auxDataHash, flat.auxDataHash),
        check(
          "Allegra's and Mary's fields",
          (Option.empty[BigInt], Map.empty[Bytes, Map[Bytes, BigInt]]),
          (flat.validityStart, flat.mint)
        )
      ).flatten

  def witsView(era: ShelleyTxWits): WitsView =
    val s = ShelleyMultiSig.instance
    WitsView(
      Some(era.raw),
      era.vkeys,
      era.bootstrap,
      era.scripts.toVector.map((h, x) =>
        (h, Some(s.originalBytes(x)), s.getNativeScript(x).map(_.rep.script))
      ),
      era.scriptArrival,
      None,
      Map.empty,
      None,
      Vector.empty
    )

  /** Where the witness set projected onto the flat witnesses differs from them, each multi-sig
    * script's children among them ([[EarlyEraTestKit.childrenDifferences]]).
    */
  def witsDifferences(era: ShelleyTxWits, flat: FlatWitnesses): Vector[String] =
    val s = ShelleyMultiSig.instance
    BabbageTestKit.witsViewDifferences(witsView(era), BabbageTestKit.flatWitsView(flat)) ++
      era.scripts.toVector.flatMap((h, x) =>
        s.getNativeScript(x)
          .toVector
          .flatMap(n =>
            flat.scriptsByHash.get(h).flatMap(_.native) match
              case Some(f) => EarlyEraTestKit.childrenDifferences(n.rep, f)
              case None    => Vector(s"script ${h.hex}: no flat native tree")
          )
      )

  def auxView(era: ShelleyTxAuxData): AuxView =
    AuxView(
      era.raw,
      era.metadata.map((k, v) => k.value -> v),
      Vector.empty,
      Map.empty,
      Vector.empty
    )

  /** The auxiliary data's fields as the flat readers read them from its bytes at Shelley's version,
    * independently of the era's decoder: the flat reader accepts them ([[AuxiliaryScripts.read]]),
    * and the metadata by label (a label written twice its last metadatum), each by the flat
    * metadatum reader, its strings unbounded below version 3.
    */
  def flatAuxView(raw: Bytes): Either[LedgerDecodeError, AuxView] =
    given ByteStrings = ByteStrings.of(version)
    for
      _ <- AuxiliaryScripts.read(raw, Era.Shelley, version.value)
      metadata <- DetachedRecords.read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.auxiliaryDataAt(Era.Shelley, version.value)
      )(LedgerDecodeError.Syntax(_))(n =>
        CborRead
          .map(n, DecodeField.Metadata)
          .flatMap(
            _.traverse((k, v) =>
              (CborRead.uint(k, DecodeField.MetadataLabel), Metadatum.read(v, false)).tupled
            )
          )
          .map(_.toMap)
      )
    yield AuxView(raw, metadata, Vector.empty, Map.empty, Vector.empty)

  /** Where the auxiliary data differs from its fields as the flat readers read them from `raw`. */
  def auxDifferences(era: ShelleyTxAuxData, raw: Bytes): Vector[String] =
    flatAuxView(raw) match
      case Left(e)     => Vector(s"the flat readers refuse the auxiliary data: $e")
      case Right(flat) => BabbageTestKit.auxViewDifferences(auxView(era), flat)

  /** Where the whole transaction differs from the flat one: its body, witness set, fee size and
    * auxiliary data, and the flat transaction valid, as every transaction before Alonzo is.
    */
  def txDifferences(era: ShelleyTx, flat: Tx, layout: StateLayout): Vector[String] =
    bodyDifferences(era.body, flat.body, layout).map("body " + _) ++
      witsDifferences(era.wits, flat.witnesses).map("witnesses " + _) ++
      check("valid", true, flat.isValid) ++
      check("fee size", era.sizeTxForFeeCalculation, flat.size) ++
      check("auxiliary data's bytes", era.auxData.map(_.raw), flat.auxiliary) ++
      era.auxData
        .zip(flat.auxiliary)
        .toVector
        .flatMap((a, raw) => auxDifferences(a, raw).map("auxiliary data " + _))

  def sameBody(era: ShelleyTxBody, flat: FlatTxBody, what: String, layout: StateLayout): Unit =
    assertEquals(bodyDifferences(era, flat, layout), Vector.empty, what)

  def sameWits(era: ShelleyTxWits, flat: FlatWitnesses, what: String): Unit =
    assertEquals(witsDifferences(era, flat), Vector.empty, what)

  def sameAux(era: ShelleyTxAuxData, raw: Bytes, what: String): Unit =
    assertEquals(auxDifferences(era, raw), Vector.empty, what)

  def sameTx(era: ShelleyTx, flat: Tx, what: String, layout: StateLayout): Unit =
    assertEquals(txDifferences(era, flat, layout), Vector.empty, what)

  /** Shelley's block body of a decoded block, as the era's reader reads it
    * ([[xyz.kd5ujc.scarab.ledger.era.ShelleyBlockBody.shelleyOf]], which only the era's package
    * reaches): for the fuzz module's differential target.
    */
  def blockBody(
      decoded: xyz.kd5ujc.scarab.ledger.era.DecodedBlock,
      layout: StateLayout
  ): Either[
    xyz.kd5ujc.scarab.ledger.era.EraTxError,
    xyz.kd5ujc.scarab.ledger.era.ShelleyBlockBody[Shelley]
  ] =
    xyz.kd5ujc.scarab.ledger.era.ShelleyBlockBody.shelleyOf(decoded, layout)

  /** The production flat reader's verdict on auxiliary data at Shelley's version
    * ([[AuxiliaryScripts.read]], which only the ledger's package reaches): for the fuzz module's
    * differential target.
    */
  def flatAuxVerdict(raw: Bytes): Either[LedgerDecodeError, Unit] =
    given ByteStrings = ByteStrings.of(version)
    AuxiliaryScripts.read(raw, Era.Shelley, version.value).void
