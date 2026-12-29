// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.conformance

import cats.Order
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Anchor,
  Block,
  ByteStrings,
  CborRead,
  Constitution,
  ConwayParamUpdate,
  CostModelDecode,
  Credential,
  DRep,
  DecodeField,
  DecoderVersion,
  DetachedRecords,
  GovAction,
  GovActionId,
  Header,
  Metadatum,
  NativeScript,
  PoolRelay,
  PoolRelays,
  Proposal,
  Redeemer,
  RewardAccount,
  Script,
  ScriptKind,
  TxEnvelope,
  TxIn,
  TxOut,
  Value,
  Voter,
  VotingProcedures
}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, IsPhase2Valid, PoolCert}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTx, ConwayTxBody, ConwayTxCert, ConwayTxWits}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{Network, ProtVer, Word64}
import xyz.kd5ujc.scarab.models.runtime.{Codec, ConstraintViolation}
import xyz.kd5ujc.scarab.node.ntc.{ConwayFailureCbor, RefusalPresentationError}
import xyz.kd5ujc.scarab.plutus.PlutusData
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{ConwayCodecs, HaskellStateCodecs, UtxoCodecs, Wire}
import scala.collection.immutable.SortedSet

/** The rules of the Conway corpus, each mapped to the decoder Scarab reads that structure with in a
  * Conway block, at the dataset's decoder version ([[DecoderVersion.high]], 11), and to the
  * production encoder of the decoded value where Scarab has one: the Haskell-format codecs of the
  * ledger state (`storage.haskell.state`), the reference's encoders of the transaction and block
  * values ([[ConwayCodecs]]), the header body's [[xyz.kd5ujc.scarab.ledger.HeaderBodyEncoding]],
  * [[TxEnvelope.envelope]] and [[PoolRelays.encode]].
  */
object ConwayRules:
  private val era = Era.Conway

  /** The decoder version every rule of this era is read and written at: the era's `eraProtVerHigh`,
    * 11, as the dataset's verify decodes a sample with `decodeFull'` and writes it with
    * `serialize'` at that version (`app/Generation/EraSpec.hs:81-88`,
    * `app/Generation/Rule.hs:46-62`, dataset ed6c49a4). The node reads a Conway block at
    * `eraProtVerLow`, 9; no decoder or encoder branches between the two.
    */
  val version: DecoderVersion = DecoderVersion.high(era)
  private val build = ReferenceBuild.Release11_1
  private given ByteStrings = ByteStrings.of(version)
  private given ProtVer = ProtVer(Word64.fromUnsigned(version.value.toLong), Word64.zero)
  private val mode = Address.Mode.of(era)
  private val forms = TxOut.Forms.of(era)
  private val newest = ScriptKind.newest(era)

  import Embedding.*
  import Step.*

  /** The production shapes ([[DetachedRecords.Shapes]]) of the parts of a Conway body read at
    * [[version]], where each part sits in the body that production reads it in.
    */
  private object At:
    import DetachedRecords.{Shape as Recd, Token}
    private val body = DetachedRecords.Shapes.body(era, version)
    private def keyed(s: Recd, key: Long) = s match
      case Recd.Keyed(f) => f(key)
      case _             => Recd.Item
    private def element(s: Recd) = s match
      case Recd.ListOf(e) => e
      case _              => Recd.Item
    private def field(s: Recd, i: Int) = s match
      case Recd.Record(fields)       => fields.lift(i).getOrElse(Recd.Item)
      case Recd.Fields(fields, rest) => fields.lift(i).getOrElse(rest)
      case _                         => Recd.Item
    private def summand(s: Recd, tag: Long, i: Int) = s match
      case Recd.Sum(f) => f(tag).lift(i).getOrElse(Recd.Item)
      case _           => Recd.Item
    private def key(s: Recd) = s match
      case Recd.MapOf(k, _) => k
      case _                => Recd.Item
    private def value(s: Recd) = s match
      case Recd.MapOf(_, v) => v
      case _                => Recd.Item
    private def picked(s: Recd, t: Token) = s match
      case Recd.ByToken(pick) => pick(t)
      case other              => other

    val item: Recd = Recd.Item
    val output: Recd = element(keyed(body, 1))
    val outputValue: Recd = keyed(picked(output, Token.Map), 1)
    val certificates: Recd = keyed(body, 4)
    val certificate: Recd = element(certificates)
    val votingProcedures: Recd = keyed(body, 19)
    val actionId: Recd = key(value(votingProcedures))
    val proposals: Recd = keyed(body, 20)
    val proposal: Recd = element(proposals)
    val anchor: Recd = field(proposal, 3)
    val parameterUpdate: Recd = summand(field(proposal, 2), 0, 1)

  /** A part as production reads it at its place ([[At]]): `DetachedRecords.read` with the shape the
    * parent gives it, so that a `RecD` record written detached is read as the reference reads it
    * there.
    */
  private def tree(shape: DetachedRecords.Shape)(bytes: Bytes): Either[Refusal, Node] =
    DetachedRecords.read(bytes, Cbor.Limits.Unbounded, shape)(e =>
      Refusal.Ledger(xyz.kd5ujc.scarab.ledger.LedgerDecodeError.Syntax(e))
    )(Right(_))

  private def ledger[A](r: Either[xyz.kd5ujc.scarab.ledger.LedgerDecodeError, A]) =
    r.leftMap(Refusal.Ledger(_))

  private def eraLedger[A](r: Either[EraTxError, A]): Either[Refusal, A] =
    r.leftMap {
      case EraTxError.Decode(e) => Refusal.Ledger(e)
      case other                => Refusal.Era(other)
    }

  /** The bytes `codec` writes `a` as, through its check ([[Codec.write]]): a value the codec
    * refuses is not written.
    */
  def written[A](codec: Codec[A])(a: A): Either[Unwritten, Bytes] =
    Either
      .catchNonFatal(codec.write(a))
      .leftMap(Unwritten.Defect(_))
      .flatMap(_.leftMap(Unwritten.Refused(_)))

  private def present[A](o: Option[A]): Either[Refusal, A] = o.toRight(Refusal.Form(Shape.Present))

  // ---- parents built around a sample

  /** A Conway body of no inputs, no outputs and no fee, with `key` holding the sample. */
  private def body(key: String)(sample: Bytes): Either[Refusal, ConwayTxBody] =
    eraLedger(
      ConwayTxBody.decodeAt(hex("a4008001800200" + key) ++ sample, StateLayout.Node11_1, version)
    )

  /** A witness set holding the sample under `prefix`. */
  private def witnesses(prefix: String, suffix: String = "")(
      sample: Bytes
  ): Either[Refusal, ConwayTxWits] =
    eraLedger(ConwayTxWits.decodeAt(hex(prefix) ++ sample ++ hex(suffix), version))

  /** A proposal procedure of a zero deposit, a testnet key reward account and an empty anchor. */
  private def proposalAround(action: Bytes): Either[Refusal, Proposal] =
    tree(At.proposal)(hex("8400581de0" + zeros(28)) ++ action ++ hex("8260" + "5820" + zeros(32)))
      .flatMap(n => ledger(Proposal.decode(n, version)))

  private def action(prefix: String, suffix: String = "")(sample: Bytes) =
    proposalAround(hex(prefix) ++ sample ++ hex(suffix)).map(_.action)

  /** A pool's vote on a governance action, with the sample as the voting procedure. */
  private def procedure(sample: Bytes) =
    tree(At.votingProcedures)(
      hex("a18204581c" + zeros(28) + "a1825820" + zeros(32) + "00") ++ sample
    )
      .flatMap(n =>
        VotingProcedures.decode(n, version).leftMap(Refusal.Voting(_)).flatMap { all =>
          present(all.headOption.flatMap(_._2.headOption.map(_._2)))
        }
      )

  /** A Praos header whose body holds the sample at `field` ([[Embedding.headerBody]]). */
  private def header(field: Int, inner: Bytes => Bytes)(sample: Bytes) =
    Header
      .fromRaw(era, headerAround(headerBody(field, inner(sample))), version, build)
      .leftMap(Refusal.Chain(_))

  private def output(prefix: String, head: String = "a3")(sample: Bytes) =
    tree(At.output)(hex(head + "00581d61" + zeros(28) + "0100" + prefix) ++ sample)
      .flatMap(n => ledger(TxOut.decode(n, mode, forms, newest)))

  private def value(n: Node) =
    ledger(Value.decode(n, DecodeField.OutputValue, mode.values, forms.records))

  private def relays(prefix: String, suffix: String = "")(sample: Bytes) =
    tree(At.item)(hex(prefix) ++ sample ++ hex(suffix))
      .flatMap(n => PoolRelays.fromBody(n, version).leftMap(Refusal.Relay(_)))

  private def param(key: String)(sample: Bytes) =
    tree(At.parameterUpdate)(hex("a1" + key) ++ sample).flatMap(n =>
      ledger(ConwayParamUpdate.decode(n))
    )

  /** A whole transaction of an empty body and witness set whose auxiliary data is the sample, of
    * `shape` when the rule's type takes one form only, and the auxiliary data it keeps.
    */
  private def auxiliary(shape: Option[Shape])(bytes: Bytes): Either[Refusal, Bytes] =
    // the form is told by the first head alone, as `decodeTxAuxDataByTokenType` peeks at it (a
    // tag of any head width): the auxiliary data itself is read by the transaction's production
    // decoder, detached records included, never by a generic parse first
    def head(i: Int) = bytes.byteOr(i)(-1)(_ & 0xff)
    def argument(width: Int) = (1 to width).foldLeft(BigInt(0))((a, i) => a * 256 + head(i))
    val tag: Option[BigInt] = head(0) match
      case h if h >= 0xc0 && h <= 0xd7 => Some(BigInt(h - 0xc0))
      case 0xd8                        => Some(argument(1))
      case 0xd9                        => Some(argument(2))
      case 0xda                        => Some(argument(4))
      case 0xdb                        => Some(argument(8))
      case _                           => None
    val fits = shape match
      case None               => true
      case Some(Shape.Map)    => head(0) >= 0xa0 && head(0) <= 0xbf
      case Some(Shape.Array)  => head(0) >= 0x80 && head(0) <= 0x9f
      case Some(Shape.Tag259) => tag.contains(BigInt(259))
      case Some(_)            => false
    shape.filterNot(_ => fits).map(Refusal.Form(_)).toLeft(()).flatMap { _ =>
      eraLedger(
        ConwayTx.fromEnvelopeAt(hex("84a3008001800200a0f5") ++ bytes, StateLayout.Node11_1, version)
      )
        .flatMap(t => present(t.auxData.map(_.raw)))
    }

  // ---- writers

  private val unsigned: Codec[BigInt] = Codec.uintBig((BigInt(1) << 64) - 1)
  private def hash(size: Int)(b: Bytes) = written(Wire.hash(size))(b)
  private def leafBytes(b: Bytes) = written(Codec.bytes)(b)

  /** `EncCBOR Addr` writes a decoded Byron address anew, including the CRC of its rewritten
    * payload. Its CBOR byte string is opaque to the normaliser, so keeping `Address.raw` would
    * retain wide heads inside it (`ByronAddress.reencoded`). Shelley addresses already hold their
    * decoded encoding.
    */
  private[conformance] def writeAddress(a: Address): Either[Unwritten, Bytes] =
    val raw = a.kind match
      case Address.Kind.Byron(_) =>
        xyz.kd5ujc.scarab.ledger.byron.ByronAddress.reencoded(a.raw).leftMap(Unwritten.Unread(_))
      case Address.Kind.Shelley(_, _, _, _) => Right(a.raw)
    raw.flatMap(leafBytes)

  /** `Language` is an enum, not the open `Word8` key of a Conway cost-model map. The production
    * reader is shared with legacy cost models; the writer emits the decoded language's index
    * (`Plutus/Language.hs:328-333`, cardano-ledger f649f975).
    */
  private[conformance] val language: DatasetRule = DatasetRule(
    "CborRead.language",
    Reach.Direct,
    Writing.Leaf("Codec.uintBig(3)")
  )(b =>
    CborRead
      .decode(b)
      .leftMap(Refusal.Ledger(_))
      .flatMap(n => CborRead.language(n).leftMap(Refusal.Ledger(_)))
  )(l => written(Codec.uintBig(3))(BigInt(l.id)))
  private def govAction(a: GovAction) = written(HaskellStateCodecs.govAction)(a)
  private def writeMultiasset(assets: Map[Bytes, Map[Bytes, BigInt]]) =
    written(UtxoCodecs.multiasset)(assets)

  private val signable = Writing.Encoder("HeaderBodyEncoding (Header.Shelley.signable)")
  private val txOutCodec = Writing.Encoder("UtxoCodecs.txOut")
  private val valueCodec = Writing.Encoder("UtxoCodecs.value")
  private val multiassetCodec = Writing.Encoder("UtxoCodecs.multiasset")
  private val govActionCodec = Writing.Encoder("HaskellStateCodecs.govAction")
  private val paramValue =
    Writing.Kept("ConwayParamUpdate entry, via HaskellStateCodecs.conwayParamUpdate")
  private val relaysCodec = Writing.Encoder("PoolRelays.encode")

  private def fromHeader(path: List[Step])(h: Header.Shelley) = Step.at(h.signable, path)

  /** `payload` when it is the bytes the hash of `script` is taken over,
    * `blake2b-224(tag ‖ payload)` ([[Script]]).
    */
  private def hashedOver(script: Script)(payload: Bytes): Either[Unwritten, Bytes] =
    Either.cond(
      script.hash == Blake2b.hash224.hash(Bytes(script.kind.tag.toByte +: payload.value)),
      payload,
      Unwritten.HashMismatch
    )

  private def leafHash(name: String, size: Int, site: DecodeField) =
    DatasetRule(s"CborRead.bytesN($size, $name)", Reach.Direct, Writing.Leaf(s"Wire.hash($size)"))(
      b => tree(At.item)(b).flatMap(n => ledger(CborRead.bytesN(n, size, site)))
    )(hash(size))

  private def credential(site: DecodeField) =
    DatasetRule(
      "Credential.decode",
      Reach.Direct,
      Writing.Encoder("HaskellStateCodecs.nodeCredential")
    )(b => tree(At.item)(b).flatMap(n => ledger(Credential.decode(n, site))))(
      written(HaskellStateCodecs.nodeCredential)
    )

  private def output(forms: TxOut.Forms, name: String) =
    DatasetRule(name, Reach.Direct, txOutCodec)(b =>
      tree(At.output)(b).flatMap(n => ledger(TxOut.decode(n, mode, forms, newest)))
    )(written(UtxoCodecs.txOut))

  private def auxiliaryRule(shape: Option[Shape]) =
    DatasetRule(
      s"ConwayTx.fromEnvelope${shape.fold("")(s => s" (${s.render} only)")}",
      Reach.Embedded("a transaction's auxiliary data"),
      Writing.Kept("ConwayTx.auxData")
    )(auxiliary(shape))(Right(_))

  /** Plutus data of `shape`, read as a datum of a witness set and written again as the bytes the
    * witness set keeps of it ([[ConwayTxWits.datums]]), as the reference keeps those of `Data era`
    * (`MemoBytes`) and hashes them. The shape is read from those bytes by [[PlutusData.decode]].
    */
  private def dataRule(shape: Option[Shape]) =
    DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("a witness set's datums"),
      Writing.Kept("ConwayTxWits.datums")
    )(b =>
      witnesses("a10481")(b)
        .flatMap(w => present(w.datums.datums.values.headOption.map(_.originalBytes)))
        .flatMap { kept =>
          PlutusData.decode(kept).leftMap(Refusal.Data(_)).flatMap { d =>
            (shape, d) match
              case (None, _)                                 => Right(kept)
              case (Some(Shape.Integer), _: PlutusData.I)    => Right(kept)
              case (Some(Shape.ByteString), _: PlutusData.B) => Right(kept)
              case (Some(s), _)                              => Left(Refusal.Form(s))
          }
        }
    )(Right(_))

  private def headerLeaf(field: Int, path: List[Step], inner: Bytes => Bytes = identity) =
    DatasetRule("Header.fromRaw", Reach.Embedded("a Praos header body"), signable)(
      header(field, inner)
    )(fromHeader(Index(field) :: path))

  private def opCertLeaf(slot: Int) =
    headerLeaf(8, List(Index(slot)), sample => opCert(slot, sample))

  /** `block`, read as `BlockTransport.check` reads a fetched block: each transaction's body,
    * witness set and auxiliary data are decoded too (`ConwayTx.decode`). It is written by
    * [[ConwayCodecs.block]] from the header and body segments the block keeps; a block of another
    * kind than a Shelley-based one has no Conway encoder.
    */
  private def blockRule: DatasetRule =
    DatasetRule(
      "Block.decodeShelley, then ConwayTx.decode",
      Reach.Embedded("[7, block]"),
      Writing.Encoder("ConwayCodecs.block")
    )(b =>
      Block.decodeShelley(hex("8207") ++ b, _ => version, build).leftMap(Refusal.Chain(_)).flatMap {
        case block: Block.Shelley =>
          block.transactions
            .traverse_(t => eraLedger(ConwayTx.decodeAt(t, StateLayout.Node11_1, version)))
            .as(block)
        case other => Right(other)
      }
    ) {
      case block: Block.Shelley               => written(ConwayCodecs.block)(block)
      case _: Block.Dijkstra | _: Block.Byron => Left(Unwritten.NoEncoder)
    }

  /** `script`, written by [[ConwayCodecs.script]] from the script as decoded, which keeps the bytes
    * its hash is over: a Plutus script's bytes, or a native script's own encoding
    * ([[Script.encoding]], [[Script.plutus]]).
    */
  private def scriptRule: DatasetRule =
    DatasetRule("Script.decode", Reach.Direct, Writing.Encoder("ConwayCodecs.script"))(b =>
      tree(At.item)(b).flatMap(n => ledger(Script.decode(n, newest)))
    )(written(ConwayCodecs.script))

  /** `metadatum`, read as the value of label 0 of a transaction's auxiliary data. It is written by
    * [[ConwayCodecs.metadatum]] from the value that [[Metadatum.decode]] reads at [[version]] from
    * the auxiliary data the transaction keeps
    * ([[xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxAuxData]]).
    */
  private def metadatumRule: DatasetRule =
    DatasetRule(
      "ConwayTx.fromEnvelope",
      Reach.Embedded("{0: metadatum}, a transaction's auxiliary data"),
      Writing.Encoder("ConwayCodecs.metadatum")
    )(b => auxiliary(None)(hex("a100") ++ b))(aux =>
      Step
        .node(aux, List(FirstValue))
        .flatMap(n => Metadatum.decode(n, version).leftMap(Unwritten.Unread(_)))
        .flatMap(written(ConwayCodecs.metadatum))
    )

  /** `datum_option`, in an output with a reference script, so that the output is written as a map
    * whatever its datum.
    */
  private def datumOption: DatasetRule =
    DatasetRule("TxOut.decode", Reach.Embedded("an output's key 2"), txOutCodec)(b =>
      output("02", "a4")(b ++ hex("03d818458200820180"))
    )(o => written(UtxoCodecs.txOut)(o).flatMap(Step.at(_, List(Key(2)))))

  /** `protocol_version` and `major_protocol_version` are `ProtVer` and `Version` themselves, the
    * dataset's types (`app/Generation/EraSpec.hs:131, 169`, cardano-cbor-dataset ed6c49a4): they
    * are read by the header's reader of them (a major up to `MaxVersion`, 13), not by a hard fork
    * action's, which bounds the major by the era's `ProtVerHigh` + 1.
    */
  private def protocolVersion: DatasetRule = headerLeaf(9, Nil)

  /** [[protocolVersion]]'s major alone, in a version of minor 0. */
  private def majorProtocolVersion: DatasetRule =
    headerLeaf(9, List(Index(0)), b => hex("82") ++ b ++ hex("00"))

  /** The rules, by the name of their directory in the corpus. */
  val rules: Map[String, DatasetRule] = Map(
    "block" -> blockRule,
    "header" -> DatasetRule("Header.fromRaw", Reach.Direct, Writing.Kept("Header.Shelley.raw"))(b =>
      Header.fromRaw(era, b, version, build).leftMap(Refusal.Chain(_))
    )(h => Right(h.raw)),
    "header-body" -> DatasetRule(
      "Header.fromRaw",
      Reach.Embedded("[body, kes signature]"),
      signable
    )(b => Header.fromRaw(era, headerAround(b), version, build).leftMap(Refusal.Chain(_)))(h =>
      Right(h.signable)
    ),
    "transaction" -> DatasetRule(
      "ConwayTx.fromEnvelope",
      Reach.Direct,
      Writing.Encoder("TxEnvelope.envelope")
    )(b => eraLedger(ConwayTx.fromEnvelopeAt(b, StateLayout.Node11_1, version)))(t =>
      Right(
        TxEnvelope.envelope(
          Block.Transaction(
            t.body.raw,
            t.wits.raw,
            t.auxData.map(_.raw),
            t.isValid == IsPhase2Valid.Phase2Valid
          )
        )
      )
    ),
    "transaction-body" -> DatasetRule(
      "ConwayTxBody.decode",
      Reach.Direct,
      Writing.Kept("ConwayTxBody.raw")
    )(b => eraLedger(ConwayTxBody.decodeAt(b, StateLayout.Node11_1, version)))(t => Right(t.raw)),
    "transaction-witness-set" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Direct,
      Writing.Kept("ConwayTxWits.raw")
    )(b => eraLedger(ConwayTxWits.decodeAt(b, version)))(t => Right(t.raw)),
    "transaction-input" -> DatasetRule(
      "TxIn.decode",
      Reach.Direct,
      Writing.Encoder("UtxoCodecs.txIn")
    )(b => tree(At.item)(b).flatMap(n => ledger(TxIn.decode(n))))(written(UtxoCodecs.txIn)),
    "transaction-output" -> output(forms, "TxOut.decode"),
    "babbage-transaction-output" -> output(forms, "TxOut.decode"),
    "alonzo-transaction-output" -> output(
      TxOut.Forms.PairOrDatumHash,
      "TxOut.decode (PairOrDatumHash)"
    ),
    "value" -> DatasetRule("Value.decode", Reach.Direct, valueCodec)(b =>
      tree(At.outputValue)(b).flatMap(value)
    )(
      written(UtxoCodecs.value)
    ),
    "multiasset-positive-coin" -> DatasetRule(
      "Value.decode",
      Reach.Embedded("[0, multiasset]"),
      multiassetCodec
    )(b => tree(At.outputValue)(hex("8200") ++ b).flatMap(value))(v =>
      // An empty asset map makes the value's writer emit a bare coin, without an array's item 1.
      // The production MultiAsset writer writes the decoded map directly, including it empty.
      writeMultiasset(v.assets)
    ),
    "mint" -> DatasetRule("ConwayTxBody.decode", Reach.Embedded("a body's key 9"), multiassetCodec)(
      body("09")
    )(t => writeMultiasset(t.mint)),
    "nonzero-int64" -> DatasetRule(
      "ConwayTxBody.decode",
      Reach.Embedded("a mint quantity of a body"),
      multiassetCodec
    )(b => body("09")(hex("a1581c" + zeros(28) + "a140") ++ b))(t =>
      writeMultiasset(t.mint).flatMap(Step.at(_, List(FirstValue, FirstValue)))
    ),
    "asset-name" -> DatasetRule("Value.decode", Reach.Embedded("an output value"), valueCodec)(b =>
      tree(At.outputValue)(hex("8200a1581c" + zeros(28) + "a1") ++ b ++ hex("01")).flatMap(value)
    )(v => written(UtxoCodecs.value)(v).flatMap(Step.at(_, List(Index(1), FirstValue, FirstKey)))),
    "withdrawals" -> DatasetRule(
      "ConwayTxBody.decode",
      Reach.Embedded("a body's key 5"),
      govActionCodec
    )(
      body("05")
    )(t =>
      govAction(
        GovAction.TreasuryWithdrawals(
          t.withdrawals.unWithdrawals.toVector.map((a, c) =>
            Convert.rewardAccountBack(a) -> c.value
          ),
          None
        )
      ).flatMap(Step.at(_, List(Index(1))))
    ),
    "network-id" -> DatasetRule(
      "ConwayTxBody.decode",
      Reach.Embedded("a body's key 15"),
      Writing.Leaf("Codec.uintBig")
    )(b =>
      body("0f")(b).flatMap(t =>
        present(t.networkId.map {
          case Network.Testnet => BigInt(0)
          case Network.Mainnet => BigInt(1)
        })
      )
    )(written(unsigned)),
    "positive-coin" -> DatasetRule(
      "ConwayTxBody.decode",
      Reach.Embedded("a body's donation"),
      Writing.Leaf("Codec.uintBig")
    )(
      body("16")
    )(t => written(unsigned)(t.treasuryDonation.value)),
    "script" -> scriptRule,
    "native-script" -> DatasetRule(
      "Script.native (Timelock)",
      Reach.Direct,
      Writing.Kept("the bytes Script.hash is taken over")
    )(b =>
      tree(At.item)(b).flatMap(n =>
        ledger(Script.native(n, NativeScript.Form.Timelock)).tupleLeft(n.original)
      )
    )((original, script) => hashedOver(script)(original)),
    "plutus-v1-script" -> plutusScript(DecodeField.PlutusV1),
    "plutus-v2-script" -> plutusScript(DecodeField.PlutusV2),
    "plutus-v3-script" -> plutusScript(DecodeField.PlutusV3),
    "datum-option" -> datumOption,
    "data" -> DatasetRule("TxOut.decode", Reach.Embedded("an output's inline datum"), txOutCodec)(
      output("028201")
    )(o => written(UtxoCodecs.txOut)(o).flatMap(Step.at(_, List(Key(2), Index(1))))),
    "plutus-data" -> dataRule(None),
    "constr-plutus-data" -> dataRule(None),
    "big-int" -> dataRule(Some(Shape.Integer)),
    "bounded-bytes" -> dataRule(Some(Shape.ByteString)),
    "certificate" -> DatasetRule(
      "ConwayTxCert.decode",
      Reach.Direct,
      Writing.Encoder("ConwayFailureCbor.certificate")
    )(b =>
      tree(At.certificate)(b).flatMap(n =>
        eraLedger(ConwayTxCert.decodeAt(n, StateLayout.Node11_1, version))
      )
    )(writeCertificate),
    "certificates" -> DatasetRule(
      "CborRead.oset of ConwayTxCert, non-empty",
      Reach.Direct,
      Writing.Encoder("ConwayFailureCbor.certificate in Wire.setOf, in the body's order")
    )(b =>
      tree(At.certificates)(b).flatMap(n =>
        ledger(
          CborRead
            .oset(n, DecodeField.Certificates, version)(ConwayTxCert.read(_, version))(
              ConwayTxCert.Parsed.identity
            )
            .flatMap(CborRead.nonEmpty(_, DecodeField.Certificates, true))
        ).flatMap(ps =>
          eraLedger(ps.traverse(ConwayTxCert.build(_, version, StateLayout.Node11_1)))
        )
      )
    )(writeCertificates),
    "redeemer" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("{5: [redeemer]}"),
      Writing.Encoder("ConwayCodecs.redeemer")
    )(b =>
      witnesses("a10581")(b).flatMap(w =>
        present(w.redeemers.entries.headOption.map { case (p, (d, u)) =>
          Redeemer(p.tag, p.ix.value, d.originalBytes, u)
        })
      )
    )(
      written(ConwayCodecs.redeemer)
    ),
    "redeemers" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("a witness set's key 5"),
      Writing.Kept("ConwayTxWits.redeemers.raw")
    )(witnesses("a105"))(_.redeemers.raw.toRight(Unwritten.NotKept)),
    "vkeywitness" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("{0: [vkeywitness]}"),
      Writing.Encoder("ConwayCodecs.vkeyWitness")
    )(b =>
      witnesses("a10081")(b).flatMap(w =>
        present(w.vkeys.headOption.map(v => v.vkey -> v.signature))
      )
    )(
      written(ConwayCodecs.vkeyWitness)
    ),
    "vkey" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("a vkey witness"),
      Writing.Leaf("Codec.bytes")
    )(
      witnesses("a1008182", "5840" + zeros(64))
    )(w => w.vkeys.headOption.toRight(Unwritten.NotKept).flatMap(v => leafBytes(v.vkey))),
    "signature" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("a vkey witness"),
      Writing.Leaf("Codec.bytes")
    )(
      witnesses("a10081825820" + zeros(32))
    )(w => w.vkeys.headOption.toRight(Unwritten.NotKept).flatMap(v => leafBytes(v.signature))),
    "bootstrap-witness" -> DatasetRule(
      "ConwayTxWits.decode",
      Reach.Embedded("{2: [bootstrap_witness]}"),
      Writing.Encoder("ConwayCodecs.bootstrapWitness")
    )(b => witnesses("a10281")(b).flatMap(w => present(w.bootstrap.headOption)))(
      written(ConwayCodecs.bootstrapWitness)
    ),
    "auxiliary-data" -> auxiliaryRule(None),
    "metadata" -> auxiliaryRule(Some(Shape.Map)),
    "auxiliary-data-map" -> auxiliaryRule(Some(Shape.Tag259)),
    "auxiliary-data-array" -> auxiliaryRule(Some(Shape.Array)),
    "auxiliary-scripts" -> DatasetRule(
      "ConwayTx.fromEnvelope",
      Reach.Embedded("[{}, scripts], a transaction's auxiliary data"),
      Writing.Kept("ConwayTx.auxData")
    )(b => auxiliary(None)(hex("82a0") ++ b))(Step.at(_, List(Index(1)))),
    "metadatum" -> metadatumRule,
    "credential" -> credential(DecodeField.CertificateCredential),
    "stake-credential" -> credential(DecodeField.CertificateCredential),
    "drep-credential" -> credential(DecodeField.CertificateCredential),
    "committee-cold-credential" -> credential(DecodeField.CommitteeMember),
    "committee-hot-credential" -> credential(DecodeField.CommitteeMember),
    "drep" -> DatasetRule(
      "DRep.decode",
      Reach.Direct,
      Writing.Encoder("HaskellStateCodecs.nodeDRep")
    )(b => tree(At.item)(b).flatMap(n => ledger(DRep.decode(n))))(
      written(HaskellStateCodecs.nodeDRep)
    ),
    "voter" -> DatasetRule("Voter.decode", Reach.Direct, Writing.Encoder("ConwayCodecs.voter"))(b =>
      tree(At.item)(b).flatMap(n => ledger(Voter.decode(n)))
    )(written(ConwayCodecs.voter)),
    "vote" -> DatasetRule(
      "VotingProcedures.decode",
      Reach.Embedded("a voting procedure"),
      Writing.Encoder("HaskellStateCodecs.vote")
    )(b => procedure(hex("82") ++ b ++ hex("f6")).map(_.vote))(written(HaskellStateCodecs.vote)),
    "voting-procedure" -> DatasetRule(
      "VotingProcedures.decode",
      Reach.Embedded("{voter: {id: procedure}}"),
      Writing.Encoder("ConwayCodecs.votingProcedure")
    )(procedure)(written(ConwayCodecs.votingProcedure)),
    "voting-procedures" -> DatasetRule(
      "VotingProcedures.decode, requireBodyDecodable, non-empty",
      Reach.Direct,
      Writing.Encoder("ConwayCodecs.votingProcedures")
    )(b =>
      tree(At.votingProcedures)(b).flatMap(n =>
        VotingProcedures
          .decode(n, version)
          .flatMap(VotingProcedures.requireBodyDecodable)
          .leftMap(Refusal.Voting(_))
          .flatMap(all => ledger(CborRead.nonEmpty(all, DecodeField.VotingProcedures, true)))
      )
    )(written(ConwayCodecs.votingProcedures)),
    "gov-action" -> DatasetRule(
      "Proposal.decode",
      Reach.Embedded("a proposal procedure"),
      govActionCodec
    )(
      proposalAround
    )(p => govAction(p.action)),
    "gov-action-id" -> DatasetRule(
      "GovActionId.decode",
      Reach.Direct,
      Writing.Encoder("HaskellStateCodecs.govActionId")
    )(b => tree(At.actionId)(b).flatMap(n => ledger(GovActionId.decode(n))))(
      written(HaskellStateCodecs.govActionId)
    ),
    "proposal-procedure" -> DatasetRule(
      "Proposal.decode",
      Reach.Direct,
      Writing.Encoder("HaskellStateCodecs.proposal")
    )(b => tree(At.proposal)(b).flatMap(n => ledger(Proposal.decode(n, version))))(
      written(HaskellStateCodecs.proposal)
    ),
    "proposal-procedures" -> DatasetRule(
      "CborRead.oset of Proposal.decode, non-empty",
      Reach.Direct,
      Writing.Encoder("ConwayCodecs.proposalProcedures")
    )(b =>
      tree(At.proposals)(b).flatMap(n =>
        ledger(
          CborRead
            .oset(n, DecodeField.ProposalProcedures, version)(Proposal.decode(_, version))(
              Proposal.identity
            )
            .flatMap(CborRead.nonEmpty(_, DecodeField.ProposalProcedures, true))
        )
      )
    )(written(ConwayCodecs.proposalProcedures)),
    "constitution" -> DatasetRule(
      "Proposal.decode",
      Reach.Embedded("a NewConstitution action"),
      Writing.Encoder("HaskellStateCodecs.constitution")
    )(action("8305f6")) {
      case GovAction.NewConstitution(_, script, anchor) =>
        written(HaskellStateCodecs.constitution)(Constitution(anchor, script))
      case _ => Left(Unwritten.NotKept)
    },
    "protocol-version" -> protocolVersion,
    "major-protocol-version" -> majorProtocolVersion,
    "epoch" -> DatasetRule(
      "Proposal.decode",
      Reach.Embedded("an UpdateCommittee action's member term"),
      govActionCodec
    )(action("8504f680a18200581c" + zeros(28), "d81e820102"))(a =>
      govAction(a).flatMap(Step.at(_, List(Index(3), FirstValue)))
    ),
    "coin" -> DatasetRule(
      "Proposal.decode",
      Reach.Embedded("a proposal's deposit"),
      Writing.Encoder("HaskellStateCodecs.proposal")
    )(b =>
      tree(At.proposal)(
        hex("84") ++ b ++ hex("581de0" + zeros(28) + "8106" + "8260" + "5820" + zeros(32))
      ).flatMap(n => ledger(Proposal.decode(n, version)))
    )(p => written(HaskellStateCodecs.proposal)(p).flatMap(Step.at(_, List(Index(0))))),
    "anchor" -> DatasetRule(
      "Anchor.decode",
      Reach.Direct,
      Writing.Encoder("HaskellStateCodecs.anchor")
    )(b => tree(At.anchor)(b).flatMap(n => ledger(Anchor.decode(n, version))))(
      written(HaskellStateCodecs.anchor)
    ),
    "url" -> DatasetRule(
      "Anchor.decode",
      Reach.Embedded("an anchor"),
      Writing.Encoder("HaskellStateCodecs.anchor")
    )(b =>
      tree(At.anchor)(hex("82") ++ b ++ hex("5820" + zeros(32))).flatMap(n =>
        ledger(Anchor.decode(n, version))
      )
    )(a => written(HaskellStateCodecs.anchor)(a).flatMap(Step.at(_, List(Index(0))))),
    "reward-account" -> DatasetRule(
      "RewardAccount.decode",
      Reach.Direct,
      Writing.Encoder("HaskellStateCodecs.rewardAccount")
    )(b =>
      tree(At.item)(b).flatMap(n =>
        ledger(CborRead.bytes(n, DecodeField.RewardAccount).flatMap(RewardAccount.decode))
      )
    )(written(HaskellStateCodecs.rewardAccount)),
    "address" -> DatasetRule(
      "Address.decode",
      Reach.Direct,
      Writing.Encoder("ByronAddress.reencoded / Address.raw")
    )(b =>
      tree(At.item)(b).flatMap(n =>
        ledger(CborRead.bytes(n, DecodeField.OutputAddress).flatMap(Address.decode(_, mode)))
      )
    )(writeAddress),
    "relay" -> DatasetRule("PoolRelays.fromBody", Reach.Embedded("[relay]"), relaysCodec)(b =>
      relays("81")(b).flatMap(rs => present(rs.headOption.as(rs)))
    )(rs => Step.at(PoolRelays.encode(rs), List(Index(0)))),
    "dns-name" -> DatasetRule(
      "PoolRelays.fromBody",
      Reach.Embedded("a multi-host relay"),
      relaysCodec
    )(
      relays("818202")
    )(rs => Step.at(PoolRelays.encode(rs), List(Index(0), Index(1)))),
    "ipv4" -> DatasetRule(
      "PoolRelays.fromBody",
      Reach.Embedded("a single-host address relay"),
      relaysCodec
    )(b =>
      relays("818400f6", "f6")(b).flatMap(rs =>
        present(rs.headOption.collect { case PoolRelay.SingleHostAddr(_, Some(_), _) => rs })
      )
    )(rs => Step.at(PoolRelays.encode(rs), List(Index(0), Index(2)))),
    "ipv6" -> DatasetRule(
      "PoolRelays.fromBody",
      Reach.Embedded("a single-host address relay"),
      relaysCodec
    )(b =>
      relays("818400f6f6")(b).flatMap(rs =>
        present(rs.headOption.collect { case PoolRelay.SingleHostAddr(_, _, Some(_)) => rs })
      )
    )(rs => Step.at(PoolRelays.encode(rs), List(Index(0), Index(3)))),
    "pool-metadata" -> DatasetRule(
      "ConwayTxCert.decode",
      Reach.Embedded("a pool registration"),
      Writing.Kept("PoolMetadata.bytes")
    )(b =>
      tree(At.certificate)(
        hex(
          "8a03581c" + zeros(28) + "5820" + zeros(32) + "0000d81e820001581de0" + zeros(28) + "8080"
        ) ++ b
      ).flatMap(n => eraLedger(ConwayTxCert.decodeAt(n, StateLayout.Node11_1, version))).flatMap {
        case ConwayTxCert.ConwayTxCertPool(PoolCert.RegPool(params)) =>
          present(params.metadata.map(_.bytes))
        case _ => present(None)
      }
    )(Right(_)),
    "protocol-param-update" -> DatasetRule("ConwayParamUpdate.decode", Reach.Direct, paramValue)(
      b => tree(At.parameterUpdate)(b).flatMap(n => ledger(ConwayParamUpdate.decode(n)))
    )(written(HaskellStateCodecs.conwayParamUpdate)),
    "drep-voting-thresholds" -> paramRule("181a", 26),
    "pool-voting-thresholds" -> paramRule("1819", 25),
    "ex-units" -> paramRule("14", 20),
    "ex-unit-prices" -> paramRule("13", 19),
    "cost-models" -> DatasetRule(
      "CostModelDecode.decode (Open)",
      Reach.Direct,
      Writing.Encoder("ConwayCodecs.costModels")
    )(b =>
      tree(At.item)(b).flatMap(n => ledger(CostModelDecode.decode(n, CostModelDecode.Format.Open)))
    )(written(ConwayCodecs.costModels)),
    "unit-interval" -> DatasetRule(
      "CborRead.rational (Unit)",
      Reach.Direct,
      Writing.Encoder("Wire.unitInterval")
    )(b =>
      tree(At.item)(b).flatMap(n =>
        ledger(CborRead.rational(n, DecodeField.Quorum, CborRead.Bound.Unit))
      )
    )(
      written(Wire.unitInterval)
    ),
    "nonnegative-interval" -> DatasetRule(
      "CborRead.rational (NonNegative)",
      Reach.Direct,
      Writing.Encoder("Wire.nonNegativeInterval")
    )(b =>
      tree(At.item)(b).flatMap(n =>
        ledger(CborRead.rational(n, DecodeField.PriceMem, CborRead.Bound.NonNegative))
      )
    )(written(Wire.nonNegativeInterval)),
    "operational-cert" -> headerLeaf(8, Nil),
    "kes-vkey" -> opCertLeaf(0),
    "kes-period" -> opCertLeaf(2),
    "vrf-vkey" -> headerLeaf(4, Nil),
    "block-number" -> headerLeaf(0, Nil),
    "slot" -> headerLeaf(1, Nil),
    "transaction-id" -> leafHash("transaction id", 32, DecodeField.InputId),
    "hash32" -> leafHash("hash32", 32, DecodeField.AnchorHash),
    "auxiliary-data-hash" -> leafHash("auxiliary data hash", 32, DecodeField.AuxiliaryDataHash),
    "script-data-hash" -> leafHash("script data hash", 32, DecodeField.ScriptDataHash),
    "vrf-keyhash" -> leafHash("pool vrf", 32, DecodeField.PoolVrf),
    "script-hash" -> leafHash("script hash", 28, DecodeField.PolicyHash),
    "guardrails-script-hash" -> leafHash("policy hash", 28, DecodeField.PolicyHash),
    "hash28" -> leafHash("hash28", 28, DecodeField.PolicyHash),
    "addr-keyhash" -> leafHash("signer", 28, DecodeField.Signer),
    "pool-keyhash" -> leafHash("pool operator", 28, DecodeField.PoolOperator),
    "policy-id" -> leafHash("policy", 28, DecodeField.Mint),
    "language" -> language
  )

  private def writeCertificate(c: ConwayTxCert): Either[Unwritten, Bytes] =
    ConwayFailureCbor
      .certificate(c)
      .leftMap {
        case e: RefusalPresentationError              => e.message
        case e: ConwayFailureCbor.NoReferenceEncoding => e.message
      }
      .leftMap(msg => Unwritten.Refused(ConstraintViolation("ConwayTxCert", msg, c.toString)))

  /** The certificates of a body as the reference writes them, `EncCBOR (OSet a)`
    * (`libs/cardano-data/src/Data/OSet/Strict.hs:112-113`, cardano-ledger f649f975): tag 258, then
    * the certificates in their order with the framing of `encodeStrictSeq`, which from version 9
    * are a set's own (`encodeSet`, `Encoder.hs:479-491`). The node keeps a body's bytes and has no
    * encoder of this set as one: it is put together here from two production encoders, a set's
    * ([[Wire.setOf]]), over each certificate's place, and a certificate's ([[writeCertificate]]).
    */
  private def writeCertificates(cs: Vector[ConwayTxCert]): Either[Unwritten, Bytes] =
    cs.traverse(writeCertificate)
      .map(items =>
        SortedSet.from(items.zipWithIndex)(using Order.by[(Bytes, Int), Int](_._2).toOrdering)
      )
      .flatMap(
        written(
          Wire.setOf(Wire.writeOnly[(Bytes, Int)]("TxCert")((item, out) => out.raw(item._1)))(using
            Order.by(_._2)
          )
        )
      )

  private def plutusScript(site: DecodeField) =
    DatasetRule(
      "CborRead.bytes (Script.decode's Plutus bytes)",
      Reach.Direct,
      Writing.Leaf("Codec.bytes")
    )(b => tree(At.item)(b).flatMap(n => ledger(CborRead.bytes(n, site))))(leafBytes)

  private def paramRule(key: String, field: Int) =
    DatasetRule(
      "ConwayParamUpdate.decode",
      Reach.Embedded(s"a parameter update's key $field"),
      paramValue
    )(
      param(key)
    )(u => written(HaskellStateCodecs.conwayParamUpdate)(u).flatMap(Step.at(_, List(Key(field)))))

/** The bytes of the parents that rules are read inside. */
object Embedding:
  def hex(s: String): Bytes = Bytes.wrap(s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray)

  def zeros(n: Int): String = "00" * n

  /** A Praos header body of zeros whose field `field` is `sample`: block number, slot, no previous
    * hash, issuer and VRF keys, a VRF certificate, body size and hash, an operational certificate
    * and protocol version 10.0.
    */
  def headerBody(field: Int, sample: Bytes, leios: Boolean = false): Bytes =
    val praos = Vector(
      "00",
      "00",
      "f6",
      "5820" + zeros(32),
      "5820" + zeros(32),
      "825840" + zeros(64) + "5850" + zeros(80),
      "00",
      "5820" + zeros(32),
      "845820" + zeros(32) + "00005840" + zeros(64),
      if leios then "820c00" else "820a00"
    )
    // the Leios header body adds the certificate flag and the endorser block announcement
    val fields = (if leios then praos ++ Vector("f4", "f6") else praos).map(hex)
    hex(if leios then "8c" else "8a") ++ fields.updated(field, sample).reduce(_ ++ _)

  /** An operational certificate of zeros whose item `slot` is `sample`. */
  def opCert(slot: Int, sample: Bytes): Bytes =
    val items = Vector("5820" + zeros(32), "00", "00", "5840" + zeros(64)).map(hex)
    hex("84") ++ items.updated(slot, sample).reduce(_ ++ _)

  /** A header of `body` and a KES signature of zeros. */
  def headerAround(body: Bytes): Bytes = hex("82") ++ body ++ hex("5901c0" + zeros(448))
