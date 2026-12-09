// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

/** What the era rules share with the size and limit constants: the size of a multi-asset value
  * ([[valueWords]], [[representationWords]]) and Conway's reference-script size limits
  * ([[RefScripts]]).
  */
object TxChecks:

  // ---------------------------------------------------------------------------------------------
  // UTXO

  /** `size` of a multi-asset `MaryValue` in 8-byte words (`Mary/Value.hs:225-244`, 264-282 and
    * `representationSize` at 714-728, cardano-ledger f649f975): `repOverhead` (4 + 1 ada word + 1
    * for the asset count) plus the packed representation, which stores 12 bytes per (policy, name)
    * triple, one 28-byte policy id per distinct policy and the bytes of every distinct asset name.
    * An ada-only value counts 2 words (the Alonzo entry size; Mary bypasses it). `Val` 's `size` of
    * a [[xyz.kd5ujc.scarab.ledger.era.MultiAssetValue]] is this.
    */
  private[ledger] def valueWords(value: Value): BigInt =
    if value.assets.isEmpty then BigInt(2)
    else
      val names = value.assets.valuesIterator.flatMap(_.keysIterator).toSet
      representationWords(
        triples = value.assets.valuesIterator.map(_.size.toLong).sum,
        policies = value.assets.size.toLong,
        nameBytes = names.iterator.map(_.size.toLong).sum
      )

  /** The words of a multi-asset value's packed representation and its overhead, from its counts:
    * `roundupBytesToWords (representationSize xs) + repOverhead` (`Mary/Value.hs:239-244,264-282`,
    * `representationSize` at 714-728, cardano-ledger f649f975), 12 bytes per triple, 28 per policy
    * and the bytes of the distinct names, rounded up to words, and 6 more.
    *
    * The reference counts in its 64-bit `Int`; here the count is exact (ARI-1). Each count is a
    * `Long`, a sum of at most `Int.MaxValue` sizes of at most `Int.MaxValue` each, which cannot
    * overflow, and the bytes and words are a `BigInt`. The reference's `Int` wraps from 2^63 - 7
    * bytes (`roundupBytesToWords` adds 7 first); a decoded value's representation is at most 65,535
    * bytes, so the two agree on every value a decoded output can hold.
    */
  private[ledger] def representationWords(triples: Long, policies: Long, nameBytes: Long): BigInt =
    val bytes = BigInt(triples) * 12 + BigInt(policies) * 28 + BigInt(nameBytes)
    BigInt(6) + (bytes + 7) / 8

/** Reference scripts: the limits of Conway's reference-script sizes. */
object RefScripts:
  val MaxRefScriptSizePerTx: Int = 200 * 1024

  /** Maximum total size of the reference scripts of one block. */
  val MaxRefScriptSizePerBlock: Int = 1024 * 1024
