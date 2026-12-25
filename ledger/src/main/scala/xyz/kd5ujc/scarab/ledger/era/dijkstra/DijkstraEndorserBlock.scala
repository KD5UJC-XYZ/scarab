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
  DecoderVersion,
  LedgerDecodeError,
  Unsigned
}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosTxHash, ReferenceBuild}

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

  // MemoBytes compares both bytes and decoded contents (cardano-ledger 7e72138b,
  // MemoBytes/Internal.hs:183-184). Here the same bytes always decode to the same txRefs.
  // Its separate EqRaw compares the decoded contents (Internal.hs:358-361).
  override def equals(that: Any): Boolean = that match
    case other: EbReferences => original == other.original
    case _                   => false

  override def hashCode: Int = original.hashCode

  override def toString: String = s"EbReferences(${txRefs.length} transactions, $hash)"

object EbReferences:
  private val site: DecodeSite = DecodeField.EndorserBlockReferences

  /** `DecCBOR (Annotator (DijkstraEbReferences era))` (`Endorser.hs:66-72` and `:90-93`,
    * cardano-ledger 8261c3ff) read whole (`decodeFullAnnotator`), at Dijkstra's decoder version 12:
    * a map, definite or indefinite, of each transaction's hash, a definite-length byte string of 32
    * bytes under `Leios` (`cardano-ledger#6326`, [[ByteStrings.forBuild]]), to its size, a `Word32`
    * (`decodeWord32`), in the order of the map (`decodeOMap`,
    * `libs/cardano-data/src/Data/SimpleOMap/Strict.hs:375-386`, cardano-ledger 2db03976); a hash
    * twice is refused (`decodeListLikeEnforceNoDuplicates`), and so is an empty map ("Empty
    * EbReferences are not allowed", `Endorser.hs:66-69`). Between the two, 12.0 refuses more
    * references than a block has transactions ([[TransactionCount]]).
    */
  def decode(
      bytes: Bytes,
      build: ReferenceBuild = ReferenceBuild.Leios
  ): Either[LedgerDecodeError, EbReferences] =
    given ByteStrings = ByteStrings.forBuild(DecoderVersion.Dijkstra, build)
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
      _ <- TransactionCount.of(build).guard(refs.size)
      nonEmpty <- NonEmptyVector.fromVector(refs).toRight(LedgerDecodeError.Empty(site))
    yield new EbReferences(bytes, nonEmpty)

/** `DijkstraEndorserBlock era` (`Endorser.hs:109-113`, cardano-ledger 2db03976): an endorser
  * block's references and its transactions, top-level transactions in their block-body form.
  */
final case class EndorserBlock(
    references: EbReferences,
    transactions: Vector[Tx[TxLevel.Top, Dijkstra]]
)
