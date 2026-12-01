// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import cats.syntax.all.*
import scala.annotation.unused
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  LedgerDecodeError,
  NativeScript as FlatNativeScript,
  ScriptKind,
  TxOut as FlatTxOut,
  Value as FlatValue
}
import xyz.kd5ujc.scarab.ledger.era.{
  AdaValue,
  EraTxError,
  EraPParamsToMary,
  EraTxOut,
  MultiSig,
  NativeScriptRep,
  PParams,
  ShelleyEraScript,
  ShelleyTxOutRep,
  Val
}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Shelley}

// Shelley's types: the opaque types are transparent in this file only, so only this file makes a
// value of Shelley.

/** A Shelley output: `ShelleyTxOut ShelleyEra` (cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:79-80`), an address and lovelace, the
  * representation Allegra's has.
  */
opaque type ShelleyTxOut = ShelleyTxOutRep[AdaValue]

object ShelleyTxOut:
  /** A stored output read as a Shelley output (the reference's `indexedUnpackM` reads it in the era
    * of the ledger state): refused if it holds what Shelley's outputs cannot, native assets, a
    * datum or a reference script.
    */
  private[ledger] def fromStored(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, ShelleyTxOut] =
    ShelleyTxOutRep.adaOnlyFromStored(out)

  /** An output of a Shelley body: `DecCBOR (ShelleyTxOut era)` (`decodeRecordNamed "ShelleyTxOut"`
    * of the compact address and the compact coin,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:156-160`, cardano-ledger f649f975),
    * read by the flat decoder's reader of an output at Shelley, in the address mode `mode` of the
    * decoder version, of the two-item form alone and its value lovelace alone, and then held as the
    * store's output is ([[fromStored]]): its bytes, address and value as they arrived.
    */
  private[shelley] def read(n: Node, mode: Address.Mode)(using
      ByteStrings
  ): Either[EraTxError, ShelleyTxOut] =
    FlatTxOut
      .decode(
        n,
        mode,
        FlatTxOut.Forms.Pair,
        ScriptKind.Native,
        FlatValue.Decoding.CoinOnly
      )
      .leftMap(e => EraTxError.Decode(e))
      .flatMap(ShelleyTxOutRep.adaOnlyFromStored)

  /** The output in the form the store keeps, the inverse of [[fromStored]]. */
  private[ledger] def toStored(out: ShelleyTxOut): xyz.kd5ujc.scarab.ledger.TxOut =
    ShelleyTxOutRep.toStored(out)(_.stored)

  extension (out: ShelleyTxOut)
    /** The shared representation, read only: the translation into Allegra reads it. */
    def rep: ShelleyTxOutRep[AdaValue] = out

  given CanEqual[ShelleyTxOut, ShelleyTxOut] = CanEqual.derived

  /** `getMinCoinTxOut` of `instance EraTxOut ShelleyEra` (`getMinCoinTxOut pp _ = pp ^.
    * ppMinUTxOValueL`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:94`, cardano-ledger
    * f649f975): the minimum UTxO value, whatever the output. The reference reaches it through
    * `EraTxOut` (`Core.hs:391-392`); here it is a function, as Alonzo's and Babbage's are
    * ([[xyz.kd5ujc.scarab.ledger.era.AlonzoTxOuts.getMinCoinTxOut]]).
    */
  def getMinCoinTxOut(pp: PParams[Shelley], @unused txOut: ShelleyTxOut): Coin =
    EraPParamsToMary.ppMinUTxOValueCompactL[Shelley].get(pp).toCoin

  val instance: EraTxOut[Shelley] = new EraTxOut[Shelley]:
    override def valueOps: Val[AdaValue] = summon[Val[AdaValue]]
    override def address(out: ShelleyTxOut): Address = out.address
    override def value(out: ShelleyTxOut): AdaValue = out.value
    override def raw(out: ShelleyTxOut): Bytes = out.raw

/** Shelley's native script and script: `MultiSig ShelleyEra`, both its `NativeScript` and its
  * `Script` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:139-141`, cardano-ledger
  * f649f975), the language without the time locks.
  */
opaque type ShelleyMultiSig = MultiSig

object ShelleyMultiSig:
  /** Shelley's native-script decoder: `DecCBOR (Annotator (MultiSigRaw era))`
    * (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:264-278`, cardano-ledger f649f975),
    * the tags 0 to 3, any other refused as `invalidKey`.
    */
  def decode(n: Node)(using ByteStrings): Either[EraTxError, ShelleyMultiSig] =
    NativeScriptRep
      .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.MultiSig](n)
      .leftMap(e => EraTxError.Decode(LedgerDecodeError.NativeScript(e)))

  /** [[decode]] with its refusal the decoder's, as a witness set's reader takes it. */
  private[shelley] def read(
      n: Node
  )(using ByteStrings): Either[LedgerDecodeError, ShelleyMultiSig] =
    NativeScriptRep
      .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.MultiSig](n)
      .leftMap(LedgerDecodeError.NativeScript(_))

  extension (m: ShelleyMultiSig)
    /** The shared representation, read only: the evaluation and the upgrade into Allegra read it.
      */
    def rep: MultiSig = m

  given CanEqual[ShelleyMultiSig, ShelleyMultiSig] = CanEqual.derived

  /** `instance EraScript ShelleyEra` and `instance ShelleyEraScript ShelleyEra`
    * (`Shelley/Scripts.hs:139-173`, cardano-ledger f649f975): the script is its native script, the
    * hash's prefix `nativeMultiSigTag`, and each reader gives its own constructor's fields, none
    * for another. Each reader names every form of the representation's tree: the two time locks are
    * none of `MultiSigRaw` 's constructors, and its decoder refuses their tags, so no Shelley
    * script holds one, and a reader gives none for them as for any other constructor not its own.
    */
  val instance: ShelleyEraScript[Shelley] = new ShelleyEraScript[Shelley]:
    import FlatNativeScript.{AllOf, AnyOf, InvalidBefore, InvalidHereafter, NOfK, Sig}
    override def scriptPrefixTag(script: ShelleyMultiSig): Byte = 0
    override def originalBytes(script: ShelleyMultiSig): Bytes = script.raw
    override def getNativeScript(script: ShelleyMultiSig): Option[ShelleyMultiSig] = Some(script)
    override def fromNativeScript(native: ShelleyMultiSig): ShelleyMultiSig = native
    override def getRequireSignature(native: ShelleyMultiSig): Option[Bytes] =
      native.script match
        case Sig(h)                                                                    => Some(h)
        case AllOf(_) | AnyOf(_) | NOfK(_, _) | InvalidBefore(_) | InvalidHereafter(_) => None
    override def getRequireAllOf(native: ShelleyMultiSig): Option[Vector[ShelleyMultiSig]] =
      native.script match
        case AllOf(_) => Some(native.children)
        case Sig(_) | AnyOf(_) | NOfK(_, _) | InvalidBefore(_) | InvalidHereafter(_) => None
    override def getRequireAnyOf(native: ShelleyMultiSig): Option[Vector[ShelleyMultiSig]] =
      native.script match
        case AnyOf(_) => Some(native.children)
        case Sig(_) | AllOf(_) | NOfK(_, _) | InvalidBefore(_) | InvalidHereafter(_) => None
    override def getRequireMOf(
        native: ShelleyMultiSig
    ): Option[(BigInt, Vector[ShelleyMultiSig])] =
      native.script match
        case NOfK(n, _) => Some((n, native.children))
        case Sig(_) | AllOf(_) | AnyOf(_) | InvalidBefore(_) | InvalidHereafter(_) => None
