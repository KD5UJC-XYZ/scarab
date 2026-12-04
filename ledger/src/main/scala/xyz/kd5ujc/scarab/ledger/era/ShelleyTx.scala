// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.Eval
import cats.syntax.foldable.*
import cats.syntax.semigroup.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.NativeScript as FlatNativeScript
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyMultiSig
import xyz.kd5ujc.scarab.ledger.state.{Coin, EraTag}

/** Shelley's evaluation of a native script (`evalMultiSig`, `validateMultiSig`,
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:294-323`, cardano-ledger f649f975), of
  * Shelley's script ([[ShelleyMultiSig]]), which only Shelley's decoder makes, as the reference
  * writes it over `MultiSig era`.
  */
object ShelleyScripts:
  /** `evalMultiSig` (`Shelley/Scripts.hs:296-313`, cardano-ledger f649f975): whether `multiSig`
    * holds for the key hashes `vhks` of a transaction's key witnesses.
    *
    * It evaluates what the reference evaluates, in its order, and stops where it stops: all of a
    * list at the first script that fails and any of a list at the first that holds (`all go msigs`,
    * `any go msigs`, `Shelley/Scripts.hs:310-311`), and `m` of a list (`isValidMOf`, `:305-307`)
    * once `m` of its scripts hold, a non-positive `m` evaluating none; `m` of a list whose scripts
    * run out first does not hold. A script nests as deep as a transaction is long, so the
    * evaluation is deferred and run as a trampoline ([[Eval]]): its stack is on the heap.
    *
    * The representation's tree is the time-lock language's, whose two time locks are none of
    * `MultiSigRaw` 's constructors (`Shelley/Scripts.hs:94-103`). A [[ShelleyMultiSig]] is made
    * only by Shelley's decoder, which refuses their tags 4 and 5 (`:264-278`, through the one form
    * the sealed [[NativeForm.Of]] gives Shelley's language), so none holds one. The reference has
    * no case for them (its last case is `error "Impossible"`, `:313`); they are named here, so the
    * match stays exhaustive, and do not hold.
    */
  def evalMultiSig(vhks: Set[Bytes], multiSig: ShelleyMultiSig): Boolean =
    import FlatNativeScript.{AllOf, AnyOf, InvalidBefore, InvalidHereafter, NOfK, Sig}
    // the scripts of `ms` from index `i` on: the quota is checked before the next is evaluated
    def isValidMOf(n: BigInt, ms: Vector[MultiSig], i: Int): Eval[Boolean] =
      if n <= 0 then Eval.True
      else if i >= ms.size then Eval.False
      else go(ms(i)).flatMap(holds => isValidMOf(if holds then n - 1 else n, ms, i + 1))
    def go(m: MultiSig): Eval[Boolean] = Eval.defer(
      m.script match
        case Sig(hk)                                => Eval.now(vhks.contains(hk))
        case AllOf(_)                               => m.children.forallM(go)
        case AnyOf(_)                               => m.children.existsM(go)
        case NOfK(n, _)                             => isValidMOf(n, m.children, 0)
        case InvalidBefore(_) | InvalidHereafter(_) => Eval.False
    )
    go(multiSig.rep).value

/** Shelley's transaction functions over its native scripts (`Shelley/Scripts.hs`, cardano-ledger
  * f649f975).
  */
object ShelleyTx:
  /** `validateMultiSig` (`Shelley/Scripts.hs:315-323`, cardano-ledger f649f975): the native script
    * evaluated (`evalMultiSig`) for the key hashes of the transaction's key witnesses
    * (`witVKeyHash` of `addrTxWitsL`, the bootstrap witnesses not among them), in an era whose
    * native script is Shelley's (`NativeScript era ~ MultiSig era`, the evidence `isMultiSig`).
    */
  def validateMultiSig[E <: EraTag, L <: TxLevel](tx: Tx[L, E], multiSig: NativeScript[E])(using
      isMultiSig: NativeScript[E] =:= ShelleyMultiSig
  )(using t: EraTx[E], l: t.bodyOf.Level[L]): Boolean =
    val vhks = t.witsOf.addrTxWits(t.wits[L](tx)).map(_.keyHash)
    ShelleyScripts.evalMultiSig(vhks, isMultiSig(multiSig))

  /** `EncCBOR (ShelleyTx l era)` (`Shelley/Tx.hs:247-256`, cardano-ledger f649f975), which
    * Shelley's, Allegra's and Mary's transactions share: the record of three items, a definite list
    * of three (`Rec ShelleyTx`), then the body and the witness set, each written as the bytes it
    * was read from (`To`, a memoized part's `encodePreEncoded`), and the auxiliary data so written
    * or null (`encodeNullStrictMaybe`). The transaction keeps no bytes of its own, so a list
    * received in another form (indefinite, or its head long) is written as this one. Reached only
    * through each era's transaction ([[xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx.encCBOR]],
    * [[xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx.encCBOR]],
    * [[xyz.kd5ujc.scarab.ledger.era.mary.MaryTx.encCBOR]]), whose typed parts give the bytes.
    */
  private[era] def encCBOR(body: Bytes, wits: Bytes, auxData: Option[Bytes]): Encoding =
    Encoding.encodeListLen(3) |+| Encoding.encodePreEncoded(body) |+|
      Encoding.encodePreEncoded(wits) |+|
      Encoding.encodeNullStrictMaybe(Encoding.encodePreEncoded)(auxData)

  /** `shelleyMinFeeTx` (`Shelley/Tx.hs:264-267`, cardano-ledger f649f975): the fee per byte of the
    * transaction's size (`sizeTxF`) and the fixed fee.
    */
  def shelleyMinFeeTx[E <: EraTag, L <: TxLevel](pp: PParams[E], tx: Tx[L, E])(using
      t: EraTx[E],
      l: t.bodyOf.Level[L],
      p: EraPParams[E]
  ): Coin =
    Coin(
      BigInt(t.sizeTxF(tx)) * EraPParams.ppTxFeePerByteL[E].get(pp).unCoinPerByte.toBigInt +
        EraPParams.ppTxFeeFixedCompactL[E].get(pp).toBigInt
    )
