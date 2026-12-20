// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  DecoderVersion,
  LedgerDecodeError,
  ScriptKind,
  TxOut as FlatTxOut,
  Value as FlatValue
}
import xyz.kd5ujc.scarab.ledger.era.{
  AllegraEraScript,
  EraPParamsToMary,
  EraTxError,
  EraTxOut,
  MultiAssetValue,
  NativeScriptRep,
  PParams,
  ShelleyTxOutRep,
  Timelock,
  TimelockScripts,
  Val
}
import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTimelock, AllegraTxOut}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Mary}

// Mary's types: the opaque types are transparent in this file only, so only this file makes a
// value of Mary.

/** A Mary output: `ShelleyTxOut MaryEra` (cardano-ledger f649f975
  * `eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:20-21`), an address and a multi-asset value,
  * the representation Allegra's has with another value.
  */
opaque type MaryTxOut = ShelleyTxOutRep[MultiAssetValue]

object MaryTxOut:
  /** A stored output read as a Mary output: refused if it holds a datum, a reference script or a
    * coin outside `Word64` ([[ShelleyTxOutRep.compactCoin]]). Its value is read as Mary's canonical
    * value, which drops a zero quantity and an empty policy.
    */
  private[ledger] def fromStored(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, MaryTxOut] =
    (ShelleyTxOutRep.noDatumNorScript(out) *> ShelleyTxOutRep.compactCoin(out)).map(coin =>
      ShelleyTxOutRep(
        out.raw,
        out.address,
        MultiAssetValue.of(out.value.copy(coin = coin.toBigInt)),
        out.valueSize
      )
    )

  /** An output of a Mary body: `DecCBOR (ShelleyTxOut era)` (`decodeRecordNamed "ShelleyTxOut"` of
    * the compact address and the compact value,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:156-160`, cardano-ledger f649f975),
    * read by the flat decoder's reader of an output at Mary, in the address mode `mode` of the
    * decoder version, of the two-item form alone and its value read as Mary's at that version
    * (`decodeMultiAsset`, `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:319-340`, which below
    * version 9 drops a zero quantity and an empty policy), and then held as the store's output is
    * ([[fromStored]]): its bytes, address and value as they arrived.
    */
  private[era] def read(
      n: Node,
      mode: Address.Mode,
      version: DecoderVersion,
      build: xyz.kd5ujc.scarab.protocol.ReferenceBuild =
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
  )(using
      ByteStrings
  ): Either[EraTxError, MaryTxOut] =
    FlatTxOut
      .decode(
        n,
        mode,
        FlatTxOut.Forms.Pair,
        ScriptKind.Native,
        FlatValue.Decoding.of(xyz.kd5ujc.scarab.protocol.Era.Mary, version),
        build
      )
      .leftMap(e => EraTxError.Decode(e))
      .flatMap(fromStored)

  /** The output in the form the store keeps: the stored output [[fromStored]] read, but for a value
    * with a zero quantity or an empty policy, which the read dropped.
    */
  private[ledger] def toStored(out: MaryTxOut): xyz.kd5ujc.scarab.ledger.TxOut =
    ShelleyTxOutRep.toStored(out)(_.stored)

  /** An Allegra output carried into Mary (`upgradeTxOut`): the same address and bytes, its lovelace
    * as a multi-asset value.
    */
  def translate(out: AllegraTxOut): MaryTxOut =
    val r = out.rep
    ShelleyTxOutRep(r.raw, r.address, r.value.toMultiAsset, r.valueSize)

  extension (out: MaryTxOut)
    /** The shared representation, read only: the translation into Alonzo reads it. */
    def rep: ShelleyTxOutRep[MultiAssetValue] = out

  given CanEqual[MaryTxOut, MaryTxOut] = CanEqual.derived

  /** `getMinCoinTxOut` of `instance EraTxOut MaryEra` (`getMinCoinTxOut pp txOut = scaledMinDeposit
    * (txOut ^. valueTxOutL) (pp ^. ppMinUTxOValueL)`,
    * `eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:33`, cardano-ledger f649f975): the minimum
    * UTxO value scaled to the output's value; a function, as Shelley's is
    * ([[xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxOut.getMinCoinTxOut]]).
    */
  def getMinCoinTxOut(pp: PParams[Mary], txOut: MaryTxOut): Coin =
    scaledMinDeposit(txOut.value, EraPParamsToMary.ppMinUTxOValueCompactL[Mary].get(pp).toCoin)

  /** `scaledMinDeposit` (`Mary/TxOut.hs:52-76`, cardano-ledger f649f975): the minimum UTxO value
    * `mv` of an ada-only value; otherwise the greater of `mv` and its cost per word (`quot mv 27`,
    * a Shelley entry of 27 words with a coin of none) times the words of the entry, 27 and the
    * value's `size`.
    */
  def scaledMinDeposit[V](v: V, mv: Coin)(using ops: Val[V]): Coin =
    if ops.isAdaOnly(v) then mv
    else
      // `quot`: BigInt's division truncates toward zero, as `quot` does
      val coinsPerUTxOWord = mv.value / (UtxoEntrySizeWithoutVal + CoinSize)
      Coin(mv.value.max(coinsPerUTxOWord * (UtxoEntrySizeWithoutVal + ops.size(v))))

  /** `utxoEntrySizeWithoutVal = 6 + txoutLenNoVal + txinLen`, `14` and `7` (`Mary/TxOut.hs:63-71`,
    * cardano-ledger f649f975).
    */
  private val UtxoEntrySizeWithoutVal = BigInt(6 + 14 + 7)

  /** `coinSize = 0` (`Mary/TxOut.hs:67-68`, cardano-ledger f649f975). */
  private val CoinSize = BigInt(0)

  val instance: EraTxOut[Mary] = new EraTxOut[Mary]:
    override def valueOps: Val[MultiAssetValue] = summon[Val[MultiAssetValue]]
    override def address(out: MaryTxOut): Address = out.address
    override def value(out: MaryTxOut): MultiAssetValue = out.value
    override def raw(out: MaryTxOut): Bytes = out.raw

/** Mary's native script and script: `Timelock MaryEra`
  * (`eras/mary/impl/src/Cardano/Ledger/Mary/Scripts.hs:21-22`, cardano-ledger f649f975).
  */
opaque type MaryTimelock = Timelock

object MaryTimelock:
  /** Mary's native-script reader of a node, with the flat decoder's refusal: the time-lock
    * language.
    */
  private[era] def read(n: Node)(using ByteStrings): Either[LedgerDecodeError, MaryTimelock] =
    NativeScriptRep
      .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.Timelock](n)
      .leftMap(LedgerDecodeError.NativeScript(_))

  /** Mary's native-script decoder: the time-lock language. */
  def decode(n: Node)(using ByteStrings): Either[EraTxError, MaryTimelock] =
    NativeScriptRep
      .decode[xyz.kd5ujc.scarab.ledger.era.NativeForm.Timelock](n)
      .leftMap(e => EraTxError.Decode(LedgerDecodeError.NativeScript(e)))

  /** An Allegra script carried into Mary with its bytes (`translateTimelock`,
    * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:202-217`, cardano-ledger f649f975).
    */
  def translate(t: AllegraTimelock): MaryTimelock = t.rep

  extension (t: MaryTimelock)
    /** The shared representation, read only: the translation into Alonzo reads it. */
    def rep: Timelock = t

  given CanEqual[MaryTimelock, MaryTimelock] = CanEqual.derived

  val instance: AllegraEraScript[Mary] = new TimelockScripts[Mary]:
    override protected def timelock(native: MaryTimelock): Timelock = native
    override protected def ofTimelock(t: Timelock): MaryTimelock = t
    override def scriptPrefixTag(script: MaryTimelock): Byte = 0
    override def originalBytes(script: MaryTimelock): Bytes = script.raw
    override def getNativeScript(script: MaryTimelock): Option[MaryTimelock] = Some(script)
    override def fromNativeScript(native: MaryTimelock): MaryTimelock = native
