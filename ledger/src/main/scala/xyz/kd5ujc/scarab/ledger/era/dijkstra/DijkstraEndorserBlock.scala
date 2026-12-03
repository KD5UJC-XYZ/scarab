// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import cats.data.NonEmptyVector
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Unique}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  ByteStrings,
  CborRead,
  DecodeField,
  DecodeSite,
  LedgerDecodeError,
  Unsigned
}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosTxHash}

/** `DijkstraEbReferences era` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block/Endorser.hs:
  * 60-94`, cardano-ledger 2db03976): the references of an endorser block, each transaction's hash
  * (`SafeHash EraIndependentTx`, e4abcf063) and size in bytes (a `Word32`), in their order, at
  * least one and no hash twice (`OMap`, 9d20aed5e), with the bytes they were read from, which they
  * are memoized as (`MemoBytes`): its hash is their Blake2b-256 digest (`hashAnnotated =
  * getMemoSafeHash`) and its size their length (`originalBytesSize`). Made only by
  * [[EbReferences.decode]], so no references have a hash or a size their contents do not have.
  */
final class EbReferences private (
    val original: Bytes,
    val txRefs: NonEmptyVector[(LeiosTxHash, Unsigned[W32])]
):
  /** `hashAnnotated`: the digest of the bytes the references were read from. */
  val hash: EbHash = EbHash.fromBytes(Blake2b.hash256.hash(original))

  /** `originalBytesSize`: the length of the bytes the references were read from. */
  def originalBytesSize: Long = original.size.toLong

  // `Eq` of `MemoBytes` compares the bytes (`EqRaw`, `Endorser.hs:94`, cardano-ledger 2db03976)
  override def equals(that: Any): Boolean = that match
    case other: EbReferences => original == other.original
    case _                   => false

  override def hashCode: Int = original.hashCode

  override def toString: String = s"EbReferences(${txRefs.length} transactions, $hash)"

object EbReferences:
  private val site: DecodeSite = DecodeField.EndorserBlockReferences

  /** `DecCBOR (Annotator (DijkstraEbReferences era))` (`Endorser.hs:66-72` and `:90-93`,
    * cardano-ledger 2db03976, a158a6e5f) read whole (`decodeFullAnnotator`), at Dijkstra's decoder
    * version 12: a map, definite or indefinite, of each transaction's hash, a byte string of 32
    * bytes (`DecCBOR (PackedBytes 32)`, chunked from version 12, [[ByteStrings.Chunked]]), to its
    * size, a `Word32` (`decodeWord32`), in the order of the map (`decodeOMap`,
    * `libs/cardano-data/src/Data/SimpleOMap/Strict.hs:375-386`, cardano-ledger 2db03976); a hash
    * twice is refused (`decodeListLikeEnforceNoDuplicates`), and so is an empty map ("Empty
    * EbReferences are not allowed", `Endorser.hs:66-69`).
    */
  def decode(bytes: Bytes): Either[LedgerDecodeError, EbReferences] =
    given ByteStrings = ByteStrings.Chunked
    for
      root <- CborRead.decode(bytes)
      entries <- CborRead.map(root, site)
      refs <- entries.traverse { (key, value) =>
        (
          CborRead.bytesN(key, 32, site / DecodeSite.Qualifier.Key).map(LeiosTxHash.fromBytes),
          Unsigned.read[W32](value, site)
        ).tupled
      }
      _ <- Either.cond(
        !Unique.repeats(refs.map(_._1.bytes)),
        (),
        LedgerDecodeError.DuplicateKey(site)
      )
      nonEmpty <- NonEmptyVector.fromVector(refs).toRight(LedgerDecodeError.Empty(site))
    yield new EbReferences(bytes, nonEmpty)

/** `DijkstraEndorserBlock era` (`Endorser.hs:109-113`, cardano-ledger 2db03976): an endorser
  * block's references and its transactions, top-level transactions in their block-body form.
  */
final case class EndorserBlock(
    references: EbReferences,
    transactions: Vector[Tx[TxLevel.Top, Dijkstra]]
)

/** Why the bytes of an endorser block are not one ([[EndorserBlock.decode]]): its references
  * (`UndecodableEndorserBlock` of `decodeFullAnnotator ... "EndorserBlock"`), or the transaction at
  * an index.
  */
enum EndorserBlockError:
  case References(cause: LedgerDecodeError)
  case Transaction(index: Int, cause: EraTxError)

object EndorserBlock:
  /** `decodeEndorserBlock` (ouroboros-consensus e22007791 `ouroboros-consensus-cardano/src/shelley/
    * Ouroboros/Consensus/Shelley/Leios.hs:86-98`): the references ([[EbReferences.decode]]) and
    * each transaction, as an endorser block holds it, read whole at Dijkstra's decoder version
    * (`DecCBOR (Annotator (Tx TopTx DijkstraEra))`, its block-body form, `Dijkstra/Tx.hs:272-275`
    * and `:512-513`, cardano-ledger 2db03976), the first that fails the failure.
    */
  def decode(references: Bytes, txs: Vector[Bytes]): Either[EndorserBlockError, EndorserBlock] =
    for
      refs <- EbReferences.decode(references).leftMap(EndorserBlockError.References(_))
      read <- txs.zipWithIndex.traverse((raw, index) =>
        xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
          .deserializeTxForLeios(raw)
          .leftMap(EndorserBlockError.Transaction(index, _))
      )
    yield EndorserBlock(refs, read)
