// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import cats.syntax.all.*
import scala.annotation.unused
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  CborRead,
  LedgerDecodeError,
  ScriptKind,
  TxOut as FlatTxOut,
  Value as FlatValue
}
import xyz.kd5ujc.scarab.ledger.era.{
  AdaValue,
  AllegraEraScript,
  AllegraScripts,
  EraPParamsToMary,
  EraTxError,
  EraTxOut,
  NativeScriptRep,
  PParams,
  ShelleyTxOutRep,
  Timelock,
  TimelockScripts,
  Val
}
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyMultiSig, ShelleyTxOut}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Coin}

// Allegra's types: the opaque types are transparent in this file only, so only this file makes a
// value of Allegra.

/** An Allegra output: `ShelleyTxOut AllegraEra` (cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:18-19`), an address and lovelace.
  */
opaque type AllegraTxOut = ShelleyTxOutRep[AdaValue]

object AllegraTxOut:
  /** A stored output read as an Allegra output (the reference's `indexedUnpackM` reads it in the
    * era of the ledger state): refused if it holds what Allegra's outputs cannot, native assets, a
    * datum or a reference script.
    */
  private[ledger] def fromStored(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, AllegraTxOut] =
    ShelleyTxOutRep.adaOnlyFromStored(out)

  /** An output of an Allegra body: `DecCBOR (ShelleyTxOut era)` (`decodeRecordNamed "ShelleyTxOut"`
    * of the compact address and the compact coin,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:156-160`, cardano-ledger f649f975),
    * read by the flat decoder's reader of an output at Allegra, in the address mode `mode` of the
    * decoder version, of the two-item form alone and its value lovelace alone, and then held as the
    * store's output is ([[fromStored]]): its bytes, address and value as they arrived.
    */
  private[era] def read(n: Node, mode: Address.Mode)(using
      ByteStrings
  ): Either[EraTxError, AllegraTxOut] =
    FlatTxOut
      .decode(n, mode, FlatTxOut.Forms.Pair, ScriptKind.Native, FlatValue.Decoding.CoinOnly)
      .leftMap(e => EraTxError.Decode(e))
      .flatMap(fromStored)

  /** The output in the form the store keeps, the inverse of [[fromStored]]. */
  private[ledger] def toStored(out: AllegraTxOut): xyz.kd5ujc.scarab.ledger.TxOut =
    ShelleyTxOutRep.toStored(out)(_.stored)

  /** A Shelley output carried into Allegra (`upgradeTxOut (TxOutCompact addr cfval) = TxOutCompact
    * (coerce addr) cfval`, `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:23`,
    * cardano-ledger f649f975): the same address, lovelace and bytes.
    */
  def translate(out: ShelleyTxOut): AllegraTxOut = out.rep

  extension (out: AllegraTxOut)
    /** The shared representation, read only: the translation into Mary reads it. */
    def rep: ShelleyTxOutRep[AdaValue] = out

  given CanEqual[AllegraTxOut, AllegraTxOut] = CanEqual.derived

  /** `getMinCoinTxOut` of `instance EraTxOut AllegraEra` (`getMinCoinTxOut pp _txOut = pp ^.
    * ppMinUTxOValueL`, `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:31`, cardano-ledger
    * f649f975): the minimum UTxO value, whatever the output; a function, as Shelley's is
    * ([[xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxOut.getMinCoinTxOut]]).
    */
  def getMinCoinTxOut(pp: PParams[Allegra], @unused txOut: AllegraTxOut): Coin =
    EraPParamsToMary.ppMinUTxOValueCompactL[Allegra].get(pp).toCoin

  val instance: EraTxOut[Allegra] = new EraTxOut[Allegra]:
    override def valueOps: Val[AdaValue] = summon[Val[AdaValue]]
    override def address(out: AllegraTxOut): Address = out.address
    override def value(out: AllegraTxOut): AdaValue = out.value
    override def raw(out: AllegraTxOut): Bytes = out.raw

/** Allegra's native script and script: `Timelock AllegraEra`, both its `NativeScript` and its
  * `Script` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:331-332`, cardano-ledger
  * f649f975).
  */
opaque type AllegraTimelock = Timelock

object AllegraTimelock:
  /** Allegra's native-script reader of a node, with the flat decoder's refusal: the time-lock
    * language.
    */
  private[era] def read(n: Node)(using ByteStrings): Either[LedgerDecodeError, AllegraTimelock] =
    NativeScriptRep
      .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.Timelock](n)
      .leftMap(LedgerDecodeError.NativeScript(_))

  /** Allegra's native-script decoder: the time-lock language. */
  def decode(n: Node)(using ByteStrings): Either[EraTxError, AllegraTimelock] =
    NativeScriptRep
      .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.Timelock](n)
      .leftMap(e => EraTxError.Decode(LedgerDecodeError.NativeScript(e)))

  /** A Shelley script carried into Allegra (`upgradeScript = upgradeMultiSig`,
    * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:319-334`, cardano-ledger f649f975):
    * rebuilt through Allegra's constructors, each of which memoizes a fresh encoding
    * (`mkRequireSignatureTimelock` to `mkRequireMOfTimelock`, `mkMemoizedEra`, `:422-444`), rather
    * than carried with its bytes as `translateTimelock` carries a time lock (`:203-218`). A script
    * read in another form than that encoding's therefore has new bytes and a new hash. The encoding
    * ([[AllegraScripts.encodeTimelock]]) is read back here so each level has its bytes; Allegra
    * reads every Shelley script, so a refusal is a defect of the encoder, as in Dijkstra's
    * translation of a native script. None is reachable for a script Shelley's decoder made: its
    * forms are four of Allegra's six, a key hash of 28 bytes and `m` within a signed 64-bit
    * integer, each of which Allegra's decoder reads back from the encoding written of it.
    */
  def translate(m: ShelleyMultiSig): Either[EraTxError, AllegraTimelock] =
    CborRead
      .decode(AllegraScripts.encodeTimelock(m.rep.script).bytes)
      .flatMap(n =>
        NativeScriptRep
          .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.Timelock](n)(using
            summon,
            ByteStrings.Definite
          )
          .leftMap(LedgerDecodeError.NativeScript(_))
      )
      .leftMap(EraTxError.TranslationReadBack(_))

  extension (t: AllegraTimelock)
    /** The shared representation, read only: the translation into Mary reads it. */
    def rep: Timelock = t

  given CanEqual[AllegraTimelock, AllegraTimelock] = CanEqual.derived

  val instance: AllegraEraScript[Allegra] = new TimelockScripts[Allegra]:
    override protected def timelock(native: AllegraTimelock): Timelock = native
    override protected def ofTimelock(t: Timelock): AllegraTimelock = t
    override def scriptPrefixTag(script: AllegraTimelock): Byte = 0
    override def originalBytes(script: AllegraTimelock): Bytes = script.raw
    override def getNativeScript(script: AllegraTimelock): Option[AllegraTimelock] = Some(script)
    override def fromNativeScript(native: AllegraTimelock): AllegraTimelock = native
