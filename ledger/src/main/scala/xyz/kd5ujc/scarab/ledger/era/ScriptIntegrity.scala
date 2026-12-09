// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.plutus.PlutusLanguage

/** A language's view of the protocol parameters (`data LangDepView`, cardano-ledger f649f975
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:547-548`): the encoded language tag and
  * the encoded cost model, each already serialised. Ordered by the tag, then the parameters, as the
  * derived `Ord`.
  */
final case class LangDepView(tag: Bytes, params: Bytes)

object LangDepView:
  given CanEqual[LangDepView, LangDepView] = CanEqual.derived

  given ordering: Ordering[LangDepView] = (a, b) =>
    val tags = a.tag.compareTo(b.tag)
    if tags != 0 then tags else a.params.compareTo(b.params)

  /** `getLanguageView` (`Alonzo/PParams.hs:566-585`, cardano-ledger f649f975): PlutusV1's tag is
    * the language serialised twice and its parameters the cost model's encoding serialised as bytes
    * (to keep a past bug); the later languages' tag is the language serialised and the parameters
    * the cost model's encoding. The cost model is the language's valid one, `null` without one.
    * `CostModels` keeps the valid and the unknown models in one map, a known language's model only
    * among the valid, so a lookup by a language's tag is `costModelsValid` 's. The encodings are at
    * the protocol version's major, which none of these encodings depend on.
    */
  def getLanguageView[E <: EraTag](pp: PParams[E], lang: PlutusLanguage)(using
      p: AlonzoEraPParams[E]
  ): LangDepView =
    val costModel =
      PParams.lensHKD[E].andThen(p.hkdCostModelsL[Identity]).get(pp).models.get(lang.id)
    val costModelEncoding = costModel.fold(Cbor.Null)(encodeCostModel(lang, _))
    lang match
      case PlutusLanguage.V1 =>
        // the double bagging keeps compatibility with a past bug
        LangDepView(Cbor.bytes(Cbor.uint(lang.id)), Cbor.bytes(costModelEncoding))
      case PlutusLanguage.V2 | PlutusLanguage.V3 | PlutusLanguage.V4 =>
        LangDepView(Cbor.uint(lang.id), costModelEncoding)

  /** `encodeCostModel` (`Alonzo/PParams.hs:550-564`, cardano-ledger f649f975): PlutusV1's
    * parameters as an indefinite list (the Alonzo encoding, kept), the later languages' as a
    * definite one. The parameters' encodings are joined once, not each appended to a copy of the
    * ones before it: a block's every transaction with scripts encodes its languages' models, a few
    * hundred integers each (#85).
    */
  private def encodeCostModel(lang: PlutusLanguage, params: Vector[BigInt]): Bytes =
    val items = params.map(Cbor.intItem)
    val encoded = lang match
      case PlutusLanguage.V1 =>
        Array(0x9f.toByte) +: items :+ Array(0xff.toByte)
      case PlutusLanguage.V2 | PlutusLanguage.V3 | PlutusLanguage.V4 =>
        Cbor.headItem(4, BigInt(params.size)) +: items
    Bytes.wrap(Array.concat(encoded*))

  /** `encodeLangViews` (`Alonzo/PParams.hs:587-597`, cardano-ledger f649f975): a definite map of
    * each view's tag to its parameters, already encoded, in the short-lex order of the tags. The
    * reference sorts `Set.toList views`, the views in their derived order (the tag, then the
    * parameters, each compared as `ByteString` s: lexicographically, unsigned), with the stable
    * `sortBy`, so views of one tag keep that order: the same here.
    */
  def encodeLangViews(views: Set[LangDepView]): Bytes =
    val shortLex: Ordering[Bytes] = (a, b) =>
      if a.size != b.size then Integer.compare(a.size, b.size) else a.compareTo(b)
    // `sortBy` is stable on a `Vector`, as Haskell's is on a list
    val ascending = views.toVector.sorted(using ordering).sortBy(_.tag)(using shortLex)
    ascending.foldLeft(Cbor.head(5, BigInt(views.size)))((acc, v) => acc ++ v.tag ++ v.params)

  /** The CBOR heads a language view needs: an unsigned or negative integer, a byte string's and a
    * container's head, and `null`, each in its shortest form, as cardano-ledger-binary writes them.
    */
  private object Cbor:
    val Null: Bytes = Bytes(Vector(0xf6.toByte))

    def head(major: Int, n: BigInt): Bytes = Bytes.wrap(headItem(major, n))

    /** A head's bytes: its argument, in the fewest of one, two, four or eight bytes after the
      * initial byte, read from a `Long` where it is one (every cost model parameter is), so that an
      * argument in range takes no `BigInt` arithmetic.
      */
    def headItem(major: Int, n: BigInt): Array[Byte] =
      if n.isValidLong then headOf(major, n.longValue)
      else if n < 24 then Array(((major << 5) | n.toInt).toByte)
      // its low 64 bits, as the eight bytes of a wider argument were written
      else Array(((major << 5) | 27).toByte) ++ bigEndian(n.longValue, 8)

    private def headOf(major: Int, n: Long): Array[Byte] =
      val initial = major << 5
      if n < 24 then Array((initial | n.toInt).toByte)
      else if n < 256 then Array((initial | 24).toByte, n.toByte)
      else if n < 65536 then Array((initial | 25).toByte) ++ bigEndian(n, 2)
      else if n < (1L << 32) then Array((initial | 26).toByte) ++ bigEndian(n, 4)
      else Array((initial | 27).toByte) ++ bigEndian(n, 8)

    /** The low `width` bytes of `n`, the most significant first. */
    private def bigEndian(n: Long, width: Int): Array[Byte] =
      Array.tabulate(width)(i => (n >>> (8 * (width - 1 - i))).toByte)

    def uint(n: BigInt): Bytes = head(0, n)
    def intItem(n: BigInt): Array[Byte] = if n >= 0 then headItem(0, n) else headItem(1, -1 - n)
    def bytes(b: Bytes): Bytes = head(2, BigInt(b.size)) ++ b

/** The languages' views of the protocol parameters ([[LangDepView.getLanguageView]]), a function of
  * the parameters' cost models and the language alone: [[LanguageViews.direct]] encodes each where
  * it is asked; [[LanguageViews.of]] encodes each of one set of parameters' once, for the rules of
  * a block that every transaction with scripts asks again (#85).
  */
trait LanguageViews[E <: EraTag]:
  def view(pp: PParams[E], lang: PlutusLanguage)(using AlonzoEraPParams[E]): LangDepView

object LanguageViews:
  /** Each view encoded where it is asked for. */
  def direct[E <: EraTag]: LanguageViews[E] = new LanguageViews[E]:
    def view(pp: PParams[E], lang: PlutusLanguage)(using AlonzoEraPParams[E]): LangDepView =
      LangDepView.getLanguageView(pp, lang)

  /** The views of `pp`, each encoded the first time it is asked for, and given again for parameters
    * with the same cost models; other parameters' encoded where they are asked for.
    */
  def of[E <: EraTag](pp: PParams[E])(using p: AlonzoEraPParams[E]): LanguageViews[E] =
    def models(of: PParams[E]): Map[Int, Vector[BigInt]] =
      PParams.lensHKD[E].andThen(p.hkdCostModelsL[Identity]).get(of).models
    new LanguageViews[E]:
      private val held = models(pp)
      private lazy val v1 = LangDepView.getLanguageView(pp, PlutusLanguage.V1)
      private lazy val v2 = LangDepView.getLanguageView(pp, PlutusLanguage.V2)
      private lazy val v3 = LangDepView.getLanguageView(pp, PlutusLanguage.V3)
      private lazy val v4 = LangDepView.getLanguageView(pp, PlutusLanguage.V4)
      def view(at: PParams[E], lang: PlutusLanguage)(using AlonzoEraPParams[E]): LangDepView =
        if models(at) == held then
          lang match
            case PlutusLanguage.V1 => v1
            case PlutusLanguage.V2 => v2
            case PlutusLanguage.V3 => v3
            case PlutusLanguage.V4 => v4
        else LangDepView.getLanguageView(at, lang)

/** What a transaction's script integrity hash is over (`data ScriptIntegrity era`, cardano-ledger
  * f649f975 `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:375-382`): the witness set's
  * redeemers and datums, and the views of the languages the transaction uses.
  */
final case class ScriptIntegrity[E <: EraTag](
    redeemers: Redeemers[PlutusPurpose[AsIx, E]],
    dats: TxDats,
    views: Set[LangDepView]
)

object ScriptIntegrity:
  /** `originalBytes` of a `ScriptIntegrity` (`SafeToHash`, `Alonzo/Tx.hs:391-395`, cardano-ledger
    * f649f975): the redeemers' bytes, the datums' bytes when there are datums and nothing
    * otherwise, then the language views encoded. A witness set without redeemers has the era's
    * empty redeemers (`mempty`, made by `mkMemoizedEra`, `Alonzo/TxWits.hs:197-198, 207-211`),
    * encoded at the era's `eraProtVerLow` whatever the protocol version
    * (`MemoBytes/Internal.hs:294-295`): a map from version 9, a list below
    * (`Alonzo/TxWits.hs:157-162`, `ifEncodingVersionAtLeast`). The witness set keeps no bytes for
    * redeemers it does not have, so they are written here; the redeemers it has are their bytes as
    * they arrived.
    */
  def originalBytes[E <: EraTag](si: ScriptIntegrity[E])(using era: Era[E]): Bytes =
    val empty = if era.eraProtVerLow.value >= 9 then 0xa0 else 0x80
    val redeemers = si.redeemers.raw.getOrElse(Bytes(Vector(empty.toByte)))
    val dats = if si.dats.datums.isEmpty then Bytes.empty else si.dats.raw.getOrElse(Bytes.empty)
    redeemers ++ dats ++ LangDepView.encodeLangViews(si.views)

  /** `hashScriptIntegrity` (`Alonzo/Tx.hs:401-402`, cardano-ledger f649f975): blake2b-256 of the
    * original bytes.
    */
  def hashScriptIntegrity[E <: EraTag](si: ScriptIntegrity[E])(using Era[E]): Bytes =
    Blake2b.hash256.hash(originalBytes(si))

  /** `mkScriptIntegrity` (`Alonzo/Tx.hs:404-423`, cardano-ledger f649f975): none when the witness
    * set has no redeemers and no datums and `langs` gives no view, otherwise the redeemers, the
    * datums and the view of each language of `langs`.
    */
  def mkScriptIntegrity[E <: EraTag, L <: TxLevel](
      pp: PParams[E],
      tx: Tx[L, E],
      langs: Set[PlutusLanguage]
  )(using
      t: EraTx[E],
      p: AlonzoEraPParams[E],
      w: AlonzoEraTxWits[E],
      l: t.bodyOf.Level[L]
  ): Option[ScriptIntegrity[E]] =
    mkScriptIntegrityWith[E, L](LanguageViews.direct[E])(pp, tx, langs)

  /** [[mkScriptIntegrity]] with each language's view from `views`, which gives
    * [[LangDepView.getLanguageView]]'s.
    */
  def mkScriptIntegrityWith[E <: EraTag, L <: TxLevel](views: LanguageViews[E])(
      pp: PParams[E],
      tx: Tx[L, E],
      langs: Set[PlutusLanguage]
  )(using
      t: EraTx[E],
      p: AlonzoEraPParams[E],
      w: AlonzoEraTxWits[E],
      l: t.bodyOf.Level[L]
  ): Option[ScriptIntegrity[E]] =
    val langViews = langs.map(views.view(pp, _))
    val txWits = t.wits[L](tx)
    val txRedeemers = w.rdmrsTxWits(txWits)
    val txDats = w.datsTxWits(txWits)
    Option.unless(txRedeemers.entries.isEmpty && langViews.isEmpty && txDats.datums.isEmpty)(
      ScriptIntegrity(txRedeemers, txDats, langViews)
    )

  /** The encoded language views for the Plutus languages of `languages`: [[plutusLanguageViews]].
    */
  def languageViews(
      pp: xyz.kd5ujc.scarab.ledger.ProtocolParams,
      languages: Set[xyz.kd5ujc.scarab.ledger.ScriptKind]
  ): Vector[Byte] =
    val plutus = languages.flatMap {
      case xyz.kd5ujc.scarab.ledger.ScriptKind.Native   => None
      case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV1 => Some(PlutusLanguage.V1)
      case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV2 => Some(PlutusLanguage.V2)
      case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV3 => Some(PlutusLanguage.V3)
      case xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV4 => Some(PlutusLanguage.V4)
    }
    plutusLanguageViews(pp, plutus)

  /** The encoded language views for `languages` (`getLanguageView` and `encodeLangViews`,
    * cardano-ledger f649f975, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:566-598`).
    */
  def plutusLanguageViews(
      pp: xyz.kd5ujc.scarab.ledger.ProtocolParams,
      languages: Set[PlutusLanguage]
  ): Vector[Byte] =
    def head(major: Int, v: BigInt): Vector[Byte] =
      if v < 24 then Vector(((major << 5) | v.toInt).toByte)
      else if v < 256 then Vector(((major << 5) | 24).toByte, v.toByte)
      else if v < 65536 then Vector(((major << 5) | 25).toByte, (v >> 8).toByte, v.toByte)
      else if v < (BigInt(1) << 32) then
        ((major << 5) | 26).toByte +: Vector(24, 16, 8, 0).map(s => (v >> s).toByte)
      else
        ((major << 5) | 27).toByte +: Vector(56, 48, 40, 32, 24, 16, 8, 0).map(s => (v >> s).toByte)
    def int(n: BigInt): Vector[Byte] = if n >= 0 then head(0, n) else head(1, -1 - n)
    val nullByte: Byte = 0xf6.toByte
    val views = languages.map { language =>
      val model = pp.costModels.get(language.id)
      if language == PlutusLanguage.V1 then
        val encoded =
          model.fold(Vector(nullByte))(m => (0x9f.toByte +: m.flatMap(int)) :+ 0xff.toByte)
        LangDepView(
          Bytes(Vector(0x41.toByte, 0x00.toByte)),
          Bytes(head(2, encoded.size) ++ encoded)
        )
      else
        LangDepView(
          Bytes(int(language.id)),
          Bytes(model.fold(Vector(nullByte))(m => head(4, m.size) ++ m.flatMap(int)))
        )
    }
    LangDepView.encodeLangViews(views).value
