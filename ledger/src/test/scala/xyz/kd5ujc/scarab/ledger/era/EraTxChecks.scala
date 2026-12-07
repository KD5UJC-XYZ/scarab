// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.Id
import munit.Assertions.fail
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  LedgerDefect,
  ProtocolParams,
  TxIn,
  TxOut as FlatTxOut,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoPParams, AlonzoTx}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTx}
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxow,
  AlonzoUtxowPredFailure,
  BabbageUtxow,
  BabbageUtxowPredFailure,
  ShelleyUtxow,
  ShelleyUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyPParams, ShelleyTx}
import xyz.kd5ujc.scarab.ledger.rules.Test
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Alonzo, Babbage, Conway, EraTag, Mary, Shelley}
import xyz.kd5ujc.scarab.plutus.ScriptDecoder
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The predicates of UTXOW every era from Shelley to Conway runs on a transaction alike, run on the
  * transaction an era's decoder reads (at the 11.1 build's layout), for the suites that hold them
  * to the reference's verdicts: `validateMetadata` (`Shelley/Rules/Utxow.hs:427-443`,
  * cardano-ledger f649f975), which the UTXOW of every era calls ([[ShelleyUtxow]],
  * `Alonzo/Rules/Utxow.hs`, `Babbage/Rules/Utxow.hs`, `Conway/Rules/Utxow.hs`),
  * `validateVerifiedWits` (`:390-407`), which they all call too, and `validateScriptsWellFormed`
  * (`Babbage/Rules/Utxow.hs:234-251`), which only Babbage's and Conway's call. Each runs at the era
  * its caller names, with that era's parameters read from the stored ones.
  */
object EraTxChecks:
  private val layout = StateLayout.Node11_1

  private def read[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)

  private def failures[A](test: Test[A]): Vector[A] =
    Test.failures(test).map(_.toChain.toVector).getOrElse(Vector.empty)

  /** The era the chain's eras run a transaction in at the protocol major `major`: Shelley's at 2,
    * Allegra's at 3, Mary's at 4, Alonzo's at 5 and 6, Babbage's at 7 and 8, Conway's from 9.
    */
  def eraAt(major: Int): Era =
    if major <= 2 then Era.Shelley
    else if major == 3 then Era.Allegra
    else if major == 4 then Era.Mary
    else if major <= 6 then Era.Alonzo
    else if major <= 8 then Era.Babbage
    else Era.Conway

  /** The transaction of `parts` as `era`'s decoder reads it. */
  enum Read:
    case Parts(parts: Block.Transaction)
    case Envelope(bytes: Bytes)

  private def shelley(r: Read): ShelleyTx = r match
    case Read.Parts(p)    => read("Shelley's decoder")(ShelleyTx.decode(p, layout))
    case Read.Envelope(b) => read("Shelley's decoder")(ShelleyTx.fromEnvelope(b, layout))
  private def allegra(r: Read): AllegraTx = r match
    case Read.Parts(p)    => read("Allegra's decoder")(AllegraTx.decode(p, layout))
    case Read.Envelope(b) => read("Allegra's decoder")(AllegraTx.fromEnvelope(b, layout))
  private def mary(r: Read): MaryTx = r match
    case Read.Parts(p)    => read("Mary's decoder")(MaryTx.decode(p, layout))
    case Read.Envelope(b) => read("Mary's decoder")(MaryTx.fromEnvelope(b, layout))
  private def alonzo(r: Read): AlonzoTx = r match
    case Read.Parts(p)    => read("Alonzo's decoder")(AlonzoTx.decode(p, layout))
    case Read.Envelope(b) => read("Alonzo's decoder")(AlonzoTx.fromEnvelope(b, layout))
  private def babbage(r: Read): BabbageTx = r match
    case Read.Parts(p)    => read("Babbage's decoder")(BabbageTx.decode(p, layout))
    case Read.Envelope(b) => read("Babbage's decoder")(BabbageTx.fromEnvelope(b, layout))
  private def conway(r: Read): ConwayTx = r match
    case Read.Parts(p)    => read("Conway's decoder")(ConwayTx.decode(p, layout))
    case Read.Envelope(b) => read("Conway's decoder")(ConwayTx.fromEnvelope(b, layout))

  private def node(v: CborValue): Node = Node(v, Bytes.empty)

  /** The map `bytes` encodes with the entries of the keys `fields` names replaced by theirs, or
    * removed where none.
    */
  private def withFields(bytes: Bytes, fields: Seq[(Int, Option[CborValue])]): Bytes =
    val keys = fields.map(_._1).toSet
    val entries = read("a map")(Cbor.decode(bytes)).value match
      case CborValue.Map(kvs) =>
        kvs.filterNot((k, _) =>
          k.value match
            case CborValue.UInt(n) => keys.contains(n.toInt)
            case _                 => false
        ) ++ fields.flatMap((k, v) => v.map(x => (node(CborValue.UInt(BigInt(k))), node(x))))
      case other => fail(s"not a map: $other")
    read("the map")(Cbor.encode(CborValue.Map(entries)))

  /** `parts` with the body's fields `fields` replaced, added or removed. */
  def withBody(parts: Block.Transaction, fields: (Int, Option[CborValue])*): Block.Transaction =
    parts.copy(body = withFields(parts.body, fields))

  /** `parts` with the witness set's fields `fields` replaced, added or removed. */
  def withWitnesses(
      parts: Block.Transaction,
      fields: (Int, Option[CborValue])*
  ): Block.Transaction =
    parts.copy(witnesses = withFields(parts.witnesses, fields))

  /** The witness set's key of the Plutus scripts of `kind`. */
  def witnessKey(kind: xyz.kd5ujc.scarab.ledger.ScriptKind): Int = kind match
    case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV1 => 3
    case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV2 => 6
    case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV3 => 7
    case other => fail(s"not a Plutus script of Conway: $other")

  /** The array of the scripts' bytes `binaries`. */
  def scriptList(binaries: Bytes*): CborValue =
    CborValue.Arr(binaries.toVector.map(b => node(CborValue.ByteString(b))))

  /** An output in the map form at the address `address`, of two ada, with the reference script of
    * the language `language` (1 to 3 for Plutus V1 to V3) whose binary is `binary`.
    */
  def outputWithScript(address: Bytes, language: Int, binary: Bytes): CborValue =
    val script = read("a script")(
      Cbor.encode(
        CborValue.Arr(
          Vector(node(CborValue.UInt(BigInt(language))), node(CborValue.ByteString(binary)))
        )
      )
    )
    CborValue.Map(
      Vector(
        node(CborValue.UInt(0)) -> node(CborValue.ByteString(address)),
        node(CborValue.UInt(1)) -> node(CborValue.UInt(2000000)),
        node(CborValue.UInt(3)) -> node(CborValue.Tag(24, node(CborValue.ByteString(script))))
      )
    )

  /** Whether `era`'s decoder reads the transaction `r`: its refusal, or none. */
  def decoded(era: Era, r: Read): Either[EraTxError, Unit] =
    def of[A](
        parts: Block.Transaction => Either[EraTxError, A],
        envelope: Bytes => Either[EraTxError, A]
    ) =
      (r match
        case Read.Parts(p)    => parts(p)
        case Read.Envelope(b) => envelope(b)
      ).map(_ => ())
    era match
      case Era.Shelley => of(ShelleyTx.decode(_, layout), ShelleyTx.fromEnvelope(_, layout))
      case Era.Allegra => of(AllegraTx.decode(_, layout), AllegraTx.fromEnvelope(_, layout))
      case Era.Mary    => of(MaryTx.decode(_, layout), MaryTx.fromEnvelope(_, layout))
      case Era.Alonzo  => of(AlonzoTx.decode(_, layout), AlonzoTx.fromEnvelope(_, layout))
      case Era.Babbage => of(BabbageTx.decode(_, layout), BabbageTx.fromEnvelope(_, layout))
      case Era.Conway  => of(ConwayTx.decode(_, layout), ConwayTx.fromEnvelope(_, layout))
      case other       => fail(s"no decoder of $other here")

  /** The annotated transaction of an era from Alonzo, of `tx` over the outputs `spent`. */
  private def annotated[E <: EraTag](
      pp: PParams[E],
      spent: Map[TxIn, FlatTxOut],
      tx: Tx[TxLevel.Top, E]
  )(using
      AlonzoEraPParams[E],
      AlonzoEraTx[E],
      AlonzoEraUTxO[E],
      AlonzoEraScript[E],
      EraPlutusContext[E],
      ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      StoredTxOut[E]
  ): AlonzoStAnnTx[E] =
    AlonzoStAnnTx.mkAlonzoStAnnTx[E](
      _ => Right(BigInt(0)),
      pp,
      read("the spent outputs")(UTxOs.fromStored[E](spent)),
      Map.empty,
      tx
    )

  /** `validateMetadata` of `era` 's UTXOW on the transaction `r` reads, under the parameters `pp`
    * and the decoder `decoder`: the node's defect, or the failures in their order.
    */
  def metadata(
      era: Era,
      r: Read,
      pp: ProtocolParams,
      decoder: ScriptDecoder[Id]
  ): Either[LedgerDefect, Vector[ShelleyUtxowPredFailure[?]]] =
    val shelleyParams = read("parameters")(ShelleyPParams.fromStored(pp))
    era match
      case Era.Shelley =>
        val t = EraTx.shelley
        ShelleyUtxow
          .validateMetadata[Shelley, TxLevel.Top](
            decoder,
            PParams[Shelley](shelleyParams),
            shelley(r)
          )(using
            t,
            t.bodyOf.top
          )
          .map(failures)
      case Era.Allegra =>
        val t = EraTx.allegra
        ShelleyUtxow
          .validateMetadata[Allegra, TxLevel.Top](
            decoder,
            PParams[Allegra](shelleyParams),
            allegra(r)
          )(using
            t,
            t.bodyOf.top
          )
          .map(failures)
      case Era.Mary =>
        val t = EraTx.mary
        ShelleyUtxow
          .validateMetadata[Mary, TxLevel.Top](decoder, PParams[Mary](shelleyParams), mary(r))(using
            t,
            t.bodyOf.top
          )
          .map(failures)
      case Era.Alonzo =>
        val t = EraTx.alonzo
        val params = PParams[Alonzo](read("parameters")(AlonzoPParams.fromStored(pp)))
        ShelleyUtxow
          .validateMetadata[Alonzo, TxLevel.Top](
            decoder,
            params,
            annotated(params, Map.empty, alonzo(r))
          )(using t, t.bodyOf.top)
          .map(failures)
      case Era.Babbage =>
        val t = EraTx.babbage
        val params = PParams[Babbage](read("parameters")(BabbagePParams.fromStored(pp)))
        ShelleyUtxow
          .validateMetadata[Babbage, TxLevel.Top](
            decoder,
            params,
            annotated(params, Map.empty, babbage(r))
          )(using t, t.bodyOf.top)
          .map(failures)
      case Era.Conway =>
        val t = EraTx.conway
        val params = PParams[Conway](read("parameters")(ConwayPParams.fromStored(pp)))
        ShelleyUtxow
          .validateMetadata[Conway, TxLevel.Top](
            decoder,
            params,
            annotated(params, Map.empty, conway(r))
          )(using t, t.bodyOf.top)
          .map(failures)
      case other => fail(s"no UTXOW of $other here")

  /** `validateScriptsWellFormed` of `era` 's UTXOW on the transaction `r` reads, over the outputs
    * `spent`, under the parameters `pp` and the decoder `decoder`: none where the era's UTXOW runs
    * no such check (before Babbage), else the node's defect or the failures in their order.
    */
  def wellFormed(
      era: Era,
      r: Read,
      pp: ProtocolParams,
      decoder: ScriptDecoder[Id],
      spent: Map[TxIn, FlatTxOut] = Map.empty
  ): Option[Either[LedgerDefect, Vector[BabbageUtxowPredFailure[?]]]] =
    era match
      case Era.Babbage =>
        val params = PParams[Babbage](read("parameters")(BabbagePParams.fromStored(pp)))
        Some(
          BabbageUtxow
            .validateScriptsWellFormed[Babbage](
              decoder,
              params,
              annotated(params, spent, babbage(r))
            )
            .map(failures)
        )
      case Era.Conway =>
        val params = PParams[Conway](read("parameters")(ConwayPParams.fromStored(pp)))
        Some(
          BabbageUtxow
            .validateScriptsWellFormed[Conway](decoder, params, annotated(params, spent, conway(r)))
            .map(failures)
        )
      case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo => None
      case other                                             => fail(s"no UTXOW of $other here")

  /** `validateVerifiedWits` of `era` 's UTXOW on the transaction `r` reads, with the signature
    * checks `verdicts`: the node's defect, or one vector of witness keys per
    * `InvalidWitnessesUTXOW` failure the predicate reports, preserving failure boundaries and
    * order.
    */
  def invalidWitnesses(
      era: Era,
      r: Read,
      verdicts: Verdicts
  ): Either[LedgerDefect, Vector[Vector[Bytes]]] =
    def keys[E <: EraTag](test: Test[ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[E]]) =
      failures(test).map(_.keys.toList.toVector)
    era match
      case Era.Shelley =>
        val t = EraTx.shelley
        ShelleyUtxow
          .validateVerifiedWits[Shelley, TxLevel.Top](shelley(r), verdicts)(using t, t.bodyOf.top)
          .map(keys)
      case Era.Allegra =>
        val t = EraTx.allegra
        ShelleyUtxow
          .validateVerifiedWits[Allegra, TxLevel.Top](allegra(r), verdicts)(using t, t.bodyOf.top)
          .map(keys)
      case Era.Mary =>
        val t = EraTx.mary
        ShelleyUtxow
          .validateVerifiedWits[Mary, TxLevel.Top](mary(r), verdicts)(using t, t.bodyOf.top)
          .map(keys)
      case Era.Alonzo =>
        val t = EraTx.alonzo
        ShelleyUtxow
          .validateVerifiedWits[Alonzo, TxLevel.Top](alonzo(r), verdicts)(using t, t.bodyOf.top)
          .map(keys)
      case Era.Babbage =>
        val t = EraTx.babbage
        ShelleyUtxow
          .validateVerifiedWits[Babbage, TxLevel.Top](babbage(r), verdicts)(using t, t.bodyOf.top)
          .map(keys)
      case Era.Conway =>
        val t = EraTx.conway
        ShelleyUtxow
          .validateVerifiedWits[Conway, TxLevel.Top](conway(r), verdicts)(using t, t.bodyOf.top)
          .map(keys)
      case other => fail(s"no UTXOW of $other here")

  /** `missingRequiredDatums` of `era` 's UTXOW (`Alonzo/Rules/Utxow.hs:210-234`, cardano-ledger
    * f649f975; Alonzo's, Babbage's and Conway's call it alike) on the transaction `r` reads, over
    * the outputs `spent` of its inputs and reference inputs, the scripts provided those the era
    * finds in them and in the witnesses (`getScriptsProvided`): the failures in their order.
    */
  def datums(
      era: Era,
      r: Read,
      spent: Map[TxIn, FlatTxOut]
  ): Vector[AlonzoUtxowPredFailure[?]] =
    def run[E <: EraTag](tx: Tx[TxLevel.Top, E])(using
        u: AlonzoEraUTxO[E],
        t: AlonzoEraTx[E],
        s: StoredTxOut[E]
    ): Vector[AlonzoUtxowPredFailure[?]] =
      val utxo = read("the spent outputs")(UTxOs.fromStored[E](spent))
      val top = t.bodyOf.top
      val provided = u.getScriptsProvided[TxLevel.Top](utxo, tx)(using u.txOf.bodyOf.top)
      failures(
        AlonzoUtxow.missingRequiredDatums[E, TxLevel.Top](provided, utxo, tx)(using
          t,
          top,
          u,
          u.txOf.bodyOf.top
        )
      )
    era match
      case Era.Alonzo  => run[Alonzo](alonzo(r))(using EraUTxO.alonzo, EraTx.alonzo)
      case Era.Babbage => run[Babbage](babbage(r))(using EraUTxO.babbage, EraTx.babbage)
      case Era.Conway  => run[Conway](conway(r))(using EraUTxO.conway, EraTx.conway)
      case other       => fail(s"no datums in the UTXOW of $other")

  /** `hasExactSetOfRedeemers` of `era` 's UTXOW (`Alonzo/Rules/Utxow.hs:239-262`, cardano-ledger
    * f649f975; Alonzo's, Babbage's and Conway's call it alike) on the transaction `r` reads, over
    * the outputs `spent`, with the scripts the era finds needed and provided: the failures in their
    * order.
    */
  def redeemers(
      era: Era,
      r: Read,
      spent: Map[TxIn, FlatTxOut]
  ): Vector[AlonzoUtxowPredFailure[?]] =
    def run[E <: EraTag](tx: Tx[TxLevel.Top, E])(using
        u: AlonzoEraUTxO[E],
        t: AlonzoEraTx[E],
        s: StoredTxOut[E],
        a: AlonzoEraScript[E],
        needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E]
    ): Vector[AlonzoUtxowPredFailure[?]] =
      val utxo = read("the spent outputs")(UTxOs.fromStored[E](spent))
      val provided = u.getScriptsProvided[TxLevel.Top](utxo, tx)(using u.txOf.bodyOf.top)
      val scriptsNeeded =
        u.getScriptsNeeded[TxLevel.Top](utxo, t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
          u.txOf.bodyOf.top
        )
      failures(
        AlonzoUtxow.hasExactSetOfRedeemers[E, TxLevel.Top](tx, provided, needed(scriptsNeeded))(
          using
          t,
          t.bodyOf.top,
          a
        )
      )
    era match
      case Era.Alonzo  => run[Alonzo](alonzo(r))(using EraUTxO.alonzo, EraTx.alonzo)
      case Era.Babbage => run[Babbage](babbage(r))(using EraUTxO.babbage, EraTx.babbage)
      case Era.Conway  => run[Conway](conway(r))(using EraUTxO.conway, EraTx.conway)
      case other       => fail(s"no redeemers in the UTXOW of $other")

  /** The value of the body's field `key` in `parts`, if it has one. */
  def bodyField(parts: Block.Transaction, key: Int): Option[CborValue] =
    read("a body")(Cbor.decode(parts.body)).value match
      case CborValue.Map(kvs) =>
        kvs.collectFirst { case (k, v) if k.value == CborValue.UInt(BigInt(key)) => v.value }
      case other => fail(s"not a body: $other")
