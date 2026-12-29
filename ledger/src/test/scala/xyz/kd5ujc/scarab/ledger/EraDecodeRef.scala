// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import munit.Assertions.fail
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTx,
  EraTxError,
  IsPhase2Valid,
  MIRCert,
  MIRTarget,
  ShelleyTxCertRep
}
import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTx, AllegraTxBody, AllegraTxOut, AllegraTxWits}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoTx, AlonzoTxBody, AlonzoTxOut, AlonzoTxWits}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTx, BabbageTxBody, BabbageTxOut, BabbageTxWits}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTx, ConwayTxBody, ConwayTxOut, ConwayTxWits}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{
  DijkstraTx,
  DijkstraTxBody,
  DijkstraTxOut,
  DijkstraTxWits
}
import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTx, MaryTxBody, MaryTxOut, MaryTxWits}
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyTx, ShelleyTxBody, ShelleyTxOut, ShelleyTxWits}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Test-suite dispatch across the per-era transaction decoders, returning the decoded metadata
  * (`raw`, `id`, `bootstrap`, `auxRaw`, `size`, `isValid`) or the underlying [[LedgerDecodeError]].
  */
object EraDecodeRef:
  final case class Decoded(
      id: Bytes,
      bodyRaw: Bytes,
      witsRaw: Bytes,
      auxRaw: Option[Bytes],
      isValid: Boolean,
      bootstrap: Vector[BootstrapWitness],
      vkeysCount: Int,
      scriptsCount: Int,
      size: Long
  )

  private def unwrap[A](e: Either[EraTxError, A]): Either[LedgerDecodeError, A] =
    e.leftMap {
      case EraTxError.Decode(cause) => cause
      case other                    => fail(s"unexpected non-decode EraTxError: $other")
    }

  def bodyRaw(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Bytes] =
    bodyMeta(raw, era, layout).map(_._1)

  def bodyRawAt(
      raw: Bytes,
      era: Era,
      version: DecoderVersion,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Bytes] =
    bodyMetaAt(raw, era, version, layout).map(_._1)

  def bodyWithdrawals(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Map[RewardAccount, state.Coin]] =
    def conv(ws: state.Withdrawals): Map[RewardAccount, state.Coin] =
      ws.unWithdrawals.map((a, c) => rules.Convert.rewardAccountBack(a) -> c)
    unwrap(era match
      case Era.Shelley => ShelleyTxBody.decode(raw, layout).map(b => conv(b.withdrawals))
      case Era.Allegra => AllegraTxBody.decode(raw, layout).map(b => conv(b.rep.withdrawals))
      case Era.Mary    => MaryTxBody.decode(raw, layout).map(b => conv(b.rep.withdrawals))
      case Era.Alonzo  => AlonzoTxBody.decode(raw, layout).map(b => conv(b.withdrawals))
      case Era.Babbage => BabbageTxBody.decode(raw, layout).map(b => conv(b.withdrawals))
      case Era.Conway  => ConwayTxBody.decode(raw, layout).map(b => conv(b.withdrawals))
      case other       => fail(s"no era body decoder for $other"))

  def bodyInputsCount(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, (Int, Bytes)] = unwrap(era match
    case Era.Shelley => ShelleyTxBody.decode(raw, layout).map(b => (b.inputs.size, b.raw))
    case Era.Allegra => AllegraTxBody.decode(raw, layout).map(b => (b.rep.inputs.size, b.rep.raw))
    case Era.Mary    => MaryTxBody.decode(raw, layout).map(b => (b.rep.inputs.size, b.rep.raw))
    case Era.Alonzo  => AlonzoTxBody.decode(raw, layout).map(b => (b.spendInputs.size, b.raw))
    case Era.Babbage => BabbageTxBody.decode(raw, layout).map(b => (b.spendInputs.size, b.raw))
    case Era.Conway  => ConwayTxBody.decode(raw, layout).map(b => (b.spendInputs.size, b.raw))
    case other       => fail(s"no era body decoder for $other"))

  def bodyUpdateStored(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Option[Update]] = unwrap(era match
    case Era.Shelley => ShelleyTxBody.decode(raw, layout).map(_.update.map(_.stored))
    case Era.Allegra => AllegraTxBody.decode(raw, layout).map(_.rep.update.map(_.stored))
    case Era.Mary    => MaryTxBody.decode(raw, layout).map(_.rep.update.map(_.stored))
    case Era.Alonzo  => AlonzoTxBody.decode(raw, layout).map(_.update.map(_.stored))
    case Era.Babbage => BabbageTxBody.decode(raw, layout).map(_.update.map(_.stored))
    case other       => fail(s"no pre-Conway update in $other"))

  def bodyMirRewards(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, (Bytes, Boolean, Vector[List[BigInt]])] =
    def extract(certs: Vector[ShelleyTxCertRep]): (Boolean, Vector[List[BigInt]]) =
      val hasMir = certs.exists {
        case ShelleyTxCertRep.ShelleyTxCertMir(_) => true
        case _                                    => false
      }
      val rewards = certs.collect {
        case ShelleyTxCertRep.ShelleyTxCertMir(MIRCert(_, MIRTarget.StakeAddressesMIR(m))) =>
          m.values.toList.map(_.value)
      }
      (hasMir, rewards)
    unwrap(era match
      case Era.Shelley =>
        ShelleyTxBody.decode(raw, layout).map { b =>
          val (m, rs) = extract(b.certs.toVector.map(_.rep))
          (b.raw, m, rs)
        }
      case Era.Allegra =>
        AllegraTxBody.decode(raw, layout).map { b =>
          val (m, rs) = extract(b.rep.certs.toVector.map(_.rep))
          (b.rep.raw, m, rs)
        }
      case Era.Mary =>
        MaryTxBody.decode(raw, layout).map { b =>
          val (m, rs) = extract(b.rep.certs.toVector.map(_.rep))
          (b.rep.raw, m, rs)
        }
      case Era.Alonzo =>
        AlonzoTxBody.decode(raw, layout).map { b =>
          val (m, rs) = extract(b.certs.toVector.map(_.rep))
          (b.raw, m, rs)
        }
      case Era.Babbage =>
        BabbageTxBody.decode(raw, layout).map { b =>
          val (m, rs) = extract(b.certs.toVector.map(_.rep))
          (b.raw, m, rs)
        }
      case other => fail(s"no MIR certificate in $other"))

  def bodyId(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Bytes] =
    bodyMeta(raw, era, layout).map(_._2)

  private def decodeDijkstraBody(raw: Bytes): Either[EraTxError, DijkstraTxBody[era.TxLevel.Top]] =
    val wrapped = raw.value match
      case bs =>
        Bytes.fromArray(
          Array(0x84.toByte) ++ bs.toArray ++ Array(0xa0.toByte, 0xf6.toByte, 0xf5.toByte)
        )
    Cbor
      .decode(wrapped, Cbor.Limits.Unbounded)
      .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
      .flatMap(DijkstraTx.inBlock)
      .map(_.body)

  def bodyMeta(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, (Bytes, Bytes)] =
    bodyMetaAt(raw, era, DecoderVersion.of(era), layout)

  def bodyMetaAt(
      raw: Bytes,
      era: Era,
      version: DecoderVersion,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, (Bytes, Bytes)] = unwrap(era match
    case Era.Shelley => ShelleyTxBody.decodeAt(raw, layout, version).map(b => (b.raw, b.id))
    case Era.Allegra => AllegraTxBody.decodeAt(raw, layout, version).map(b => (b.rep.raw, b.rep.id))
    case Era.Mary    => MaryTxBody.decodeAt(raw, layout, version).map(b => (b.rep.raw, b.rep.id))
    case Era.Alonzo  => AlonzoTxBody.decodeAt(raw, layout, version).map(b => (b.raw, b.id))
    case Era.Babbage => BabbageTxBody.decodeAt(raw, layout, version).map(b => (b.raw, b.id))
    case Era.Conway  => ConwayTxBody.decodeAt(raw, layout, version).map(b => (b.raw, b.id))
    case Era.Dijkstra => decodeDijkstraBody(raw).map(b => (b.raw, b.id))
    case other        => fail(s"no era body decoder for $other"))

  def bodyOutputs(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, (Bytes, Bytes, Vector[TxOut])] = unwrap(era match
    case Era.Shelley =>
      ShelleyTxBody
        .decode(raw, layout)
        .map(b => (b.raw, b.id, b.outputs.map(ShelleyTxOut.toStored)))
    case Era.Allegra =>
      AllegraTxBody
        .decode(raw, layout)
        .map(b => (b.rep.raw, b.rep.id, b.rep.outputs.map(AllegraTxOut.toStored)))
    case Era.Mary =>
      MaryTxBody
        .decode(raw, layout)
        .map(b => (b.rep.raw, b.rep.id, b.rep.outputs.map(MaryTxOut.toStored)))
    case Era.Alonzo =>
      AlonzoTxBody.decode(raw, layout).map(b => (b.raw, b.id, b.outputs.map(AlonzoTxOut.toStored)))
    case Era.Babbage =>
      BabbageTxBody
        .decode(raw, layout)
        .map(b => (b.raw, b.id, b.outputs.map(s => BabbageTxOut.toStored(s.value))))
    case Era.Conway =>
      ConwayTxBody
        .decode(raw, layout)
        .map(b => (b.raw, b.id, b.outputs.map(s => ConwayTxOut.toStored(s.value))))
    case Era.Dijkstra =>
      decodeDijkstraBody(raw).map(b =>
        given xyz.kd5ujc.scarab.ledger.era.EraTxBody.dijkstra.Level[
          xyz.kd5ujc.scarab.ledger.era.TxLevel.Top
        ] =
          xyz.kd5ujc.scarab.ledger.era.EraTxBody.dijkstra.top
        val outs =
          xyz.kd5ujc.scarab.ledger.era.EraTxBody.dijkstra
            .outputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)
        val id =
          xyz.kd5ujc.scarab.ledger.era.EraTxBody.dijkstra
            .id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)
        (b.raw, id, outs.map(DijkstraTxOut.toStored))
      )
    case other => fail(s"no era body decoder for $other"))

  def witsMeta(
      raw: Bytes,
      era: Era
  ): Either[LedgerDecodeError, (Bytes, Vector[BootstrapWitness], Int, Int)] = unwrap(era match
    case Era.Shelley =>
      ShelleyTxWits.decode(raw).map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case Era.Allegra =>
      AllegraTxWits.decode(raw).map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case Era.Mary =>
      MaryTxWits.decode(raw).map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case Era.Alonzo =>
      AlonzoTxWits.decode(raw).map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case Era.Babbage =>
      BabbageTxWits.decode(raw).map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case Era.Conway =>
      ConwayTxWits.decode(raw).map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case Era.Dijkstra =>
      Cbor
        .decode(raw, Cbor.Limits.Unbounded)
        .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
        .flatMap(DijkstraTxWits.decode(_))
        .map(w => (w.raw, w.bootstrap, w.vkeys.size, w.scripts.size))
    case other => fail(s"no era witness decoder for $other"))

  def witsMetaAt(
      raw: Bytes,
      era: Era,
      version: DecoderVersion
  ): Either[LedgerDecodeError, (Bytes, Vector[BootstrapWitness], Vector[(Bytes, Bytes)], Int)] =
    era match
      case Era.Shelley =>
        unwrap(
          ShelleyTxWits
            .decodeAt(raw, version)
            .map(w =>
              (w.raw, w.bootstrap, w.vkeys.toVector.map(v => (v.vkey, v.signature)), w.scripts.size)
            )
        )
      case Era.Allegra =>
        unwrap(
          AllegraTxWits
            .decodeAt(raw, version)
            .map(w =>
              (w.raw, w.bootstrap, w.vkeys.toVector.map(v => (v.vkey, v.signature)), w.scripts.size)
            )
        )
      case Era.Mary =>
        unwrap(
          MaryTxWits
            .decodeAt(raw, version)
            .map(w =>
              (w.raw, w.bootstrap, w.vkeys.toVector.map(v => (v.vkey, v.signature)), w.scripts.size)
            )
        )
      case Era.Alonzo =>
        unwrap(
          AlonzoTxWits
            .decodeAt(raw, version)
            .map(w =>
              (w.raw, w.bootstrap, w.vkeys.toVector.map(v => (v.vkey, v.signature)), w.scripts.size)
            )
        )
      case Era.Babbage =>
        unwrap(
          BabbageTxWits
            .decodeAt(raw, version)
            .map(w =>
              (w.raw, w.bootstrap, w.vkeys.toVector.map(v => (v.vkey, v.signature)), w.scripts.size)
            )
        )
      case Era.Conway =>
        unwrap(
          ConwayTxWits
            .decodeAt(raw, version)
            .map(w =>
              (w.raw, w.bootstrap, w.vkeys.toVector.map(v => (v.vkey, v.signature)), w.scripts.size)
            )
        )
      case Era.Dijkstra =>
        Cbor
          .decode(raw, Cbor.Limits.Unbounded)
          .leftMap(LedgerDecodeError.Syntax(_))
          .flatMap(n =>
            unwrap(
              DijkstraTxWits
                .decode(n)
                .map(w =>
                  (
                    w.raw,
                    w.bootstrap,
                    w.vkeys.toVector.map(v => (v.vkey, v.signature)),
                    w.scripts.size
                  )
                )
            )
          )
      case Era.Byron => unwrap(fail(s"no era witness decoder for ${Era.Byron}"))

  def witsRaw(raw: Bytes, era: Era): Either[LedgerDecodeError, Bytes] =
    witsMeta(raw, era).map(_._1)

  def witsRawAt(
      raw: Bytes,
      era: Era,
      version: DecoderVersion
  ): Either[LedgerDecodeError, Bytes] = unwrap(era match
    case Era.Shelley => ShelleyTxWits.decodeAt(raw, version).map(_.raw)
    case Era.Allegra => AllegraTxWits.decodeAt(raw, version).map(_.raw)
    case Era.Mary    => MaryTxWits.decodeAt(raw, version).map(_.raw)
    case Era.Alonzo  => AlonzoTxWits.decodeAt(raw, version).map(_.raw)
    case Era.Babbage => BabbageTxWits.decodeAt(raw, version).map(_.raw)
    case Era.Conway  => ConwayTxWits.decodeAt(raw, version).map(_.raw)
    case Era.Dijkstra =>
      Cbor
        .decode(raw, Cbor.Limits.Unbounded)
        .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
        .flatMap(DijkstraTxWits.decode(_))
        .map(_.raw)
    case other => fail(s"no era witness decoder for $other"))

  def witsBootstrap(raw: Bytes, era: Era): Either[LedgerDecodeError, Vector[BootstrapWitness]] =
    witsMeta(raw, era).map(_._2)

  def fromBlock(
      t: Block.Transaction,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Decoded] =
    fromBlockAt(t, era, DecoderVersion.of(era), layout)

  def fromBlockAt(
      t: Block.Transaction,
      era: Era,
      version: DecoderVersion,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Decoded] = unwrap(era match
    case Era.Shelley =>
      ShelleyTx
        .decodeAt(t, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            true,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Allegra =>
      AllegraTx
        .decodeAt(t, layout, version)
        .map(tx =>
          Decoded(
            tx.body.rep.id,
            tx.body.rep.raw,
            tx.wits.raw,
            tx.auxData.map(_.rep.raw),
            true,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Mary =>
      MaryTx
        .decodeAt(t, layout, version)
        .map(tx =>
          Decoded(
            tx.body.rep.id,
            tx.body.rep.raw,
            tx.wits.raw,
            tx.auxData.map(_.rep.raw),
            true,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Alonzo =>
      AlonzoTx
        .decodeAt(t, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            tx.isValid == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Babbage =>
      BabbageTx
        .decodeAt(t, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            tx.isValid == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Conway =>
      ConwayTx
        .decodeAt(t, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            tx.isValid == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Dijkstra =>
      val validByte = if t.isValid then 0xf5.toByte else 0xf4.toByte
      val auxBytes = t.auxiliaryData.fold(Array(0xf6.toByte))(_.value.toArray)
      val arr = Bytes.fromArray(
        Array(
          0x84.toByte
        ) ++ t.body.value.toArray ++ t.witnesses.value.toArray ++ auxBytes :+ validByte
      )
      Cbor
        .decode(arr, Cbor.Limits.Unbounded)
        .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
        .flatMap(DijkstraTx.inBlock)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            EraTx.dijkstra.isValid(tx) == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxF
          )
        )
    case other => fail(s"no era block tx decoder for $other"))

  def fromEnvelope(
      raw: Bytes,
      era: Era,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Decoded] =
    fromEnvelopeAt(raw, era, DecoderVersion.of(era), layout)

  def fromEnvelopeAt(
      raw: Bytes,
      era: Era,
      version: DecoderVersion,
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Decoded] = unwrap(era match
    case Era.Shelley =>
      ShelleyTx
        .fromEnvelopeAt(raw, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            true,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Allegra =>
      AllegraTx
        .fromEnvelopeAt(raw, layout, version)
        .map(tx =>
          Decoded(
            tx.body.rep.id,
            tx.body.rep.raw,
            tx.wits.raw,
            tx.auxData.map(_.rep.raw),
            true,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Mary =>
      MaryTx
        .fromEnvelopeAt(raw, layout, version)
        .map(tx =>
          Decoded(
            tx.body.rep.id,
            tx.body.rep.raw,
            tx.wits.raw,
            tx.auxData.map(_.rep.raw),
            true,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Alonzo =>
      AlonzoTx
        .fromEnvelopeAt(raw, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            tx.isValid == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Babbage =>
      BabbageTx
        .fromEnvelopeAt(raw, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            tx.isValid == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Conway =>
      ConwayTx
        .fromEnvelopeAt(raw, layout, version)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            tx.isValid == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxForFeeCalculation
          )
        )
    case Era.Dijkstra =>
      DijkstraTx
        .fromSubmission(raw)
        .map(tx =>
          Decoded(
            tx.body.id,
            tx.body.raw,
            tx.wits.raw,
            tx.auxData.map(_.raw),
            EraTx.dijkstra.isValid(tx) == IsPhase2Valid.Phase2Valid,
            tx.wits.bootstrap,
            tx.wits.vkeys.size,
            tx.wits.scripts.size,
            tx.sizeTxF
          )
        )
    case other => fail(s"no era envelope tx decoder for $other"))
