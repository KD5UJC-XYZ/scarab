// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.{Address, TxOut}
import xyz.kd5ujc.scarab.ledger.state.*

// The instant stake of a UTxO set the node keeps as outputs are created and spent: what the genesis
// registers its UTxO set with (`GenesisStart`), Conway's and Shelley's.

/** What the instant stake of the UTxO becomes as outputs are created and spent
  * (`addConwayInstantStake`, `deleteConwayInstantStake`, `Conway/State/Stake.hs:87-120` at
  * f649f975): the lovelace uses native Word64 arithmetic, and an entry that reaches zero is
  * removed. An absent credential receives the output amount for either operation, as native
  * Map.alter specifies. An output of an address with no stake credential (an enterprise address, a
  * pointer address, a Byron address) is not in it.
  */
object InstantStakeOps:
  private def adjust(
      stake: SortedMap[Credential[Staking], CompactCoin],
      out: TxOut,
      sign: Int
  ): Either[VocabError, SortedMap[Credential[Staking], CompactCoin]] =
    out.address.kind match
      case Address.Kind.Shelley(_, _, Some(credential), _) =>
        for
          c <- Convert.credential[Staking](credential)
          amount <- CompactCoin.fromBigInt(out.value.coin)
          next = stake.get(c).fold(amount) { old =>
            val word =
              if sign > 0 then Word64.wrappingAdd(old.word, amount.word)
              else Word64.wrappingSubtract(old.word, amount.word)
            CompactCoin.fromUnsigned(word.bits)
          }
        yield if next.word.isZero then stake.removed(c) else stake.updated(c, next)
      case _ => Right(stake)

  /** The instant stake with the outputs `added` in it and the outputs `deleted` out of it. */
  def update(
      is: ConwayInstantStake,
      added: Iterable[TxOut],
      deleted: Iterable[TxOut]
  ): Either[VocabError, ConwayInstantStake] =
    val withAdded = added.foldLeft[Either[VocabError, SortedMap[Credential[Staking], CompactCoin]]](
      Right(is.credentialStake)
    )((m, out) => m.flatMap(adjust(_, out, 1)))
    deleted
      .foldLeft(withAdded)((m, out) => m.flatMap(adjust(_, out, -1)))
      .map(ConwayInstantStake(_))

/** What the instant stake becomes as outputs are created and spent (`addShelleyInstantStake`,
  * `deleteShelleyInstantStake`, `applyUTxOShelleyInstantStake`, `Shelley/State/Stake.hs:108-145` at
  * f649f975): the lovelace of an output goes to the entry of the credential of a base address or of
  * the pointer of a pointer address. The arithmetic is native Word64 (`CompactForm Coin`), so a
  * deletion can wrap below zero and an addition past 2^64, and an entry that reaches zero is
  * removed. An absent entry receives the output amount for either operation, as native `Map.alter`
  * specifies. An enterprise address and a Byron address have none.
  */
object ShelleyInstantStakeOps:
  private def adjust[K](
      m: SortedMap[K, CompactCoin],
      key: K,
      amount: CompactCoin,
      sign: Int
  ): SortedMap[K, CompactCoin] =
    val next = m.get(key).fold(amount) { old =>
      val word =
        if sign > 0 then Word64.wrappingAdd(old.word, amount.word)
        else Word64.wrappingSubtract(old.word, amount.word)
      CompactCoin.fromUnsigned(word.bits)
    }
    if next.word.isZero then m.removed(key) else m.updated(key, next)

  private def step(
      is: ShelleyInstantStake,
      out: TxOut,
      sign: Int
  ): Either[VocabError, ShelleyInstantStake] =
    out.address.kind match
      case Address.Kind.Shelley(_, _, Some(credential), _) =>
        for
          c <- Convert.credential[Staking](credential)
          amount <- CompactCoin.fromBigInt(out.value.coin)
        yield is.copy(credentialStake = adjust(is.credentialStake, c, amount, sign))
      case Address.Kind.Shelley(_, _, None, Some(ptr)) =>
        CompactCoin
          .fromBigInt(out.value.coin)
          .map(amount => is.copy(ptrStake = adjust(is.ptrStake, ptr, amount, sign)))
      case _ => Right(is)

  /** The instant stake with the outputs `added` in it and the outputs `deleted` out of it. */
  def update(
      is: ShelleyInstantStake,
      added: Iterable[TxOut],
      deleted: Iterable[TxOut]
  ): Either[VocabError, ShelleyInstantStake] =
    val withAdded = added.foldLeft[Either[VocabError, ShelleyInstantStake]](Right(is))((m, out) =>
      m.flatMap(step(_, out, 1))
    )
    deleted.foldLeft(withAdded)((m, out) => m.flatMap(step(_, out, -1)))
