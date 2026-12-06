// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import scala.collection.immutable.SortedSet
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  AuxiliaryScripts,
  ByteStrings,
  Certificate,
  DecoderVersion,
  LedgerDecodeError,
  ReferenceCorpus,
  Tx,
  TxBody as FlatTxBody,
  TxOut as FlatTxOut,
  Witnesses as FlatWitnesses
}
import xyz.kd5ujc.scarab.ledger.era.{
  AllegraTxBodyRep,
  DecodedBlock,
  EarlyEraTestKit,
  EraTxError,
  KeptUpdate,
  ShelleyBlockBody,
  Timelock,
  TxCert
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit.{AuxView, WitsView}
import xyz.kd5ujc.scarab.ledger.era.mary.{
  MaryTimelock,
  MaryTx,
  MaryTxAuxData,
  MaryTxBody,
  MaryTxCert,
  MaryTxOut,
  MaryTxWits
}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Coin, EraTag, Mary, StakePoolParams}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Comparisons of Allegra's and Mary's transactions against the node's flat decoder at each era
  * ([[Tx.fromBlock]]): the era's values projected onto the flat ones, field by field
  * ([[allegraBodyDifferences]], [[maryBodyDifferences]], the witness sets', the auxiliary data's
  * and the whole transactions'), and the era's block body readers, which only the era's package
  * reaches: for `AllegraMaryTxDifferentialSuite` and the fuzz module's differential targets.
  */
object AllegraMaryTestKit extends munit.Assertions:
  /** One field of the era's value against the flat value's, a difference named by the field. */
  private def check[A](field: String, era: A, flat: A): Vector[String] =
    if era == flat then Vector.empty else Vector(s"$field: era $era, flat $flat")

  /** Where the body the two eras share, projected onto the flat body's fields, differs from it: the
    * update proposal as the bytes the node stores (its values and its proposals each era's caller
    * compares, read by the typed update's stored reader, [[KeptUpdate.fromStored]]), the
    * withdrawals by reward account, a pool registration's parameters whole, its voting key at
    * `layout` and its metadata hash among them, and the fields of later eras, which the flat body
    * leaves empty, compared as empty ([[EarlyEraTestKit]]).
    */
  private def sharedDifferences[E <: EraTag, M](
      era: AllegraTxBodyRep[E, M],
      flat: FlatTxBody,
      layout: StateLayout,
      outputs: Vector[FlatTxOut],
      certs: Vector[Certificate],
      pools: Vector[StakePoolParams],
      mint: Map[Bytes, Map[Bytes, BigInt]]
  ): Vector[String] =
    AlonzoTestKit.poolKeyDifferences(pools.map(_.blsKey), flat, layout) ++
      EarlyEraTestKit.poolMetadataDifferences(pools, flat) ++
      EarlyEraTestKit.withdrawalDifferences(era.withdrawals, flat) ++
      EarlyEraTestKit.laterEraDifferences(flat) ++ Vector(
        check("raw", era.raw, flat.raw),
        check("id", era.id, flat.id),
        check("inputs", era.inputs, SortedSet.from(flat.inputs)),
        check("outputs", outputs, flat.outputs),
        check("fee", era.fee, Coin(flat.fee)),
        check("validity end", era.vldt.invalidHereafter, flat.ttl),
        check("validity start", era.vldt.invalidBefore, flat.validityStart),
        check("certificates", certs, flat.certificates),
        check("update bytes", era.update.map(_.stored), flat.update),
        check("auxiliary data hash", era.auxDataHash, flat.auxDataHash),
        check("mint", mint, flat.mint)
      ).flatten

  /** Where Allegra's body projected onto the flat body's fields differs from it, nothing minted. */
  def allegraBodyDifferences(
      era: AllegraTxBody,
      flat: FlatTxBody,
      layout: StateLayout
  ): Vector[String] =
    val r = era.rep
    sharedDifferences(
      r,
      flat,
      layout,
      r.outputs.map(AllegraTxOut.toStored),
      r.certs.map(c => BabbageTestKit.flatCertRep((c: TxCert[Allegra]).rep)),
      r.certs.flatMap(AllegraTxCert.instance.getRegPoolTxCert),
      Map.empty
    ) ++ check(
      "update values",
      r.update.map(u => Right(u.update)),
      flat.update.map(KeptUpdate.fromStored[Allegra](_).map(_.update))
    ) ++ EarlyEraTestKit.proposalDifferences[Allegra](r.update, flat.update)

  /** Where Mary's body projected onto the flat body's fields differs from it, its mint among them.
    */
  def maryBodyDifferences(era: MaryTxBody, flat: FlatTxBody, layout: StateLayout): Vector[String] =
    val r = era.rep
    sharedDifferences(
      r,
      flat,
      layout,
      r.outputs.map(MaryTxOut.toStored),
      r.certs.map(c => BabbageTestKit.flatCertRep((c: TxCert[Mary]).rep)),
      r.certs.flatMap(MaryTxCert.instance.getRegPoolTxCert),
      r.mint
    ) ++ check(
      "update values",
      r.update.map(u => Right(u.update)),
      flat.update.map(KeptUpdate.fromStored[Mary](_).map(_.update))
    ) ++ EarlyEraTestKit.proposalDifferences[Mary](r.update, flat.update)

  def allegraWitsView(era: AllegraTxWits): WitsView =
    val s = AllegraTimelock.instance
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

  def maryWitsView(era: MaryTxWits): WitsView =
    val s = MaryTimelock.instance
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

  /** Where each time-lock script's children differ from the flat script's of the same hash
    * ([[EarlyEraTestKit.childrenDifferences]]).
    */
  private def childrenDifferences(
      era: Vector[(Bytes, Option[Timelock])],
      flat: FlatWitnesses
  ): Vector[String] =
    era.flatMap((h, t) =>
      t.toVector.flatMap(rep =>
        flat.scriptsByHash.get(h).flatMap(_.native) match
          case Some(f) => EarlyEraTestKit.childrenDifferences(rep, f)
          case None    => Vector(s"script ${h.hex}: no flat native tree")
      )
    )

  /** Where Allegra's witness set projected onto the flat witnesses differs from them, its time-lock
    * scripts' children among them.
    */
  def allegraWitsDifferences(era: AllegraTxWits, flat: FlatWitnesses): Vector[String] =
    val s = AllegraTimelock.instance
    BabbageTestKit.witsViewDifferences(allegraWitsView(era), BabbageTestKit.flatWitsView(flat)) ++
      childrenDifferences(
        era.scripts.toVector.map((h, x) => h -> s.getNativeScript(x).map(_.rep)),
        flat
      )

  /** Where Mary's witness set projected onto the flat witnesses differs from them, as
    * [[allegraWitsDifferences]].
    */
  def maryWitsDifferences(era: MaryTxWits, flat: FlatWitnesses): Vector[String] =
    val s = MaryTimelock.instance
    BabbageTestKit.witsViewDifferences(maryWitsView(era), BabbageTestKit.flatWitsView(flat)) ++
      childrenDifferences(
        era.scripts.toVector.map((h, x) => h -> s.getNativeScript(x).map(_.rep)),
        flat
      )

  def allegraAuxView(era: AllegraTxAuxData): AuxView =
    AuxView(
      era.rep.raw,
      era.rep.metadata.map((k, v) => k.value -> v),
      era.rep.nativeScripts.map(t => t.rep.raw -> t.rep.script),
      Map.empty,
      Vector.empty
    )

  def maryAuxView(era: MaryTxAuxData): AuxView =
    AuxView(
      era.rep.raw,
      era.rep.metadata.map((k, v) => k.value -> v),
      era.rep.nativeScripts.map(t => t.rep.raw -> t.rep.script),
      Map.empty,
      Vector.empty
    )

  /** The production flat reader's verdict on auxiliary data at `era` 's decoder version
    * ([[AuxiliaryScripts.read]], which only the ledger's package reaches).
    */
  def flatAuxVerdict(raw: Bytes, era: Era): Either[LedgerDecodeError, Unit] =
    val version = DecoderVersion.of(era)
    given ByteStrings = ByteStrings.of(version)
    AuxiliaryScripts.read(raw, era, version.value).void

  /** Where the auxiliary data differs from its fields as the flat readers read them from `raw` at
    * `era` 's decoder version ([[BabbageTestKit.flatAuxView]]): its metadata and its native
    * scripts, each script's children among them ([[EarlyEraTestKit.childrenDifferences]]).
    */
  private def auxDifferences(
      era: AuxView,
      scripts: Vector[Timelock],
      raw: Bytes,
      at: Era
  ): Vector[String] =
    BabbageTestKit.flatAuxView(raw, DecoderVersion.of(at), at) match
      case Left(e) => Vector(s"the flat readers refuse the auxiliary data: $e")
      case Right(flat) =>
        BabbageTestKit.auxViewDifferences(era, flat) ++
          scripts.zip(flat.native).flatMap((t, f) => EarlyEraTestKit.childrenDifferences(t, f._2))

  def allegraAuxDifferences(era: AllegraTxAuxData, raw: Bytes): Vector[String] =
    auxDifferences(allegraAuxView(era), era.rep.nativeScripts.map(_.rep), raw, Era.Allegra)

  def maryAuxDifferences(era: MaryTxAuxData, raw: Bytes): Vector[String] =
    auxDifferences(maryAuxView(era), era.rep.nativeScripts.map(_.rep), raw, Era.Mary)

  /** Where the whole Allegra transaction differs from the flat one: its body, witness set, fee size
    * and auxiliary data, and the flat transaction valid, as every transaction before Alonzo is.
    */
  def allegraTxDifferences(era: AllegraTx, flat: Tx, layout: StateLayout): Vector[String] =
    allegraBodyDifferences(era.body, flat.body, layout).map("body " + _) ++
      allegraWitsDifferences(era.wits, flat.witnesses).map("witnesses " + _) ++
      check("valid", true, flat.isValid) ++
      check("fee size", era.sizeTxForFeeCalculation, flat.size) ++
      check("auxiliary data's bytes", era.auxData.map(_.rep.raw), flat.auxiliary) ++
      era.auxData
        .zip(flat.auxiliary)
        .toVector
        .flatMap((a, raw) => allegraAuxDifferences(a, raw).map("auxiliary data " + _))

  /** Where the whole Mary transaction differs from the flat one, as [[allegraTxDifferences]]. */
  def maryTxDifferences(era: MaryTx, flat: Tx, layout: StateLayout): Vector[String] =
    maryBodyDifferences(era.body, flat.body, layout).map("body " + _) ++
      maryWitsDifferences(era.wits, flat.witnesses).map("witnesses " + _) ++
      check("valid", true, flat.isValid) ++
      check("fee size", era.sizeTxForFeeCalculation, flat.size) ++
      check("auxiliary data's bytes", era.auxData.map(_.rep.raw), flat.auxiliary) ++
      era.auxData
        .zip(flat.auxiliary)
        .toVector
        .flatMap((a, raw) => maryAuxDifferences(a, raw).map("auxiliary data " + _))

  /** Allegra's block body of a decoded block, as the era's reader reads it
    * ([[ShelleyBlockBody.allegraOf]], which only the era's package reaches).
    */
  def allegraBlockBody(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Allegra]] =
    ShelleyBlockBody.allegraOf(decoded, layout)

  /** Mary's block body of a decoded block, as the era's reader reads it
    * ([[ShelleyBlockBody.maryOf]], which only the era's package reaches).
    */
  def maryBlockBody(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Mary]] =
    ShelleyBlockBody.maryOf(decoded, layout)

  /** The rows of the reference's decoder corpora ([[ReferenceCorpus]], which only the ledger's
    * package reaches) of one era, accepted and refused, by what each is read as.
    */
  final case class ReferenceRows(
      bodies: Vector[Array[Byte]],
      witnesses: Vector[Array[Byte]],
      transactions: Vector[Array[Byte]]
  )

  /** The rows of the reference's decoder corpora at `era`: for the fuzz module's seeds. */
  def referenceRows(era: Era): ReferenceRows =
    val rows = ReferenceCorpus.Corpus.values.toVector.flatMap(c =>
      ReferenceCorpus.load(c).fold(e => fail(s"${c.directory}: $e"), _.filter(_.era == era))
    )
    def of(kind: ReferenceCorpus.Kind) = rows.filter(_.kind == kind).map(_.raw.toArray)
    ReferenceRows(
      of(ReferenceCorpus.Kind.Body),
      of(ReferenceCorpus.Kind.Witnesses),
      of(ReferenceCorpus.Kind.Transaction)
    )
