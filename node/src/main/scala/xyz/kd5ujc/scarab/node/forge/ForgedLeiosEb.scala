// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.data.NonEmptyVector
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.VersionWord16
import xyz.kd5ujc.scarab.ledger.EbAnnouncement
import xyz.kd5ujc.scarab.ledger.era.{Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosEb

/** An endorser block the forger made, with its whole closure: `ForgedLeiosEb` (ouroboros-consensus
  * 2416493b `ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:1262-1271`). The point
  * is the slot it was forged in and the body's hash; the closure is each transaction's hash and
  * bytes in input order. The W49 forge keeps the whole input sequence and the body lists each hash
  * once (ouroboros-consensus d6856cd1, `Leios/Types.hs:350-368`). `txsProtVer` is the major
  * protocol version of the ledger state the pool revalidated the transactions on, under which the
  * transaction cache records them as validated.
  */
final case class ForgedLeiosEb private (
    point: EbPoint,
    body: LeiosEb,
    closure: NonEmptyVector[(LeiosTxHash, Bytes)],
    txsProtVer: VersionWord16
):
  /** The header's announcement of this block, as `mkEb` makes it (`EbAnnouncement`, `mkEb`,
    * `Shelley/Ledger/Forge.hs:176-212` of ouroboros-consensus-cardano at 2416493b): its hash and
    * [[LeiosEb.encodedSize]], the length of its body's encoding.
    */
  def announcement: EbAnnouncement = EbAnnouncement(point.hash, body.encodedSize)

object ForgedLeiosEb:
  /** W49 `forgeLeiosEb` (`Leios/Types.hs:359-368`, ouroboros-consensus d6856cd1) receives
    * block-form bytes from the validated pool tickets. [[LeiosEb.of]] lists their hashes and sizes,
    * keeping the first reference per hash. The point hashes that body; the closure keeps all input
    * bytes and the major protocol version used for revalidation. [[DijkstraTx.forBlockInclusion]]
    * reconstructs the outer envelope. Direct callers with block-decoded inputs can therefore differ
    * from W49, which retains that envelope (#1573).
    */
  def forge(
      slot: BigInt,
      protVer: VersionWord16,
      txs: NonEmptyVector[Tx[TxLevel.Top, Dijkstra]]
  ): ForgedLeiosEb =
    val bytes = txs.map(DijkstraTx.forBlockInclusion)
    val body = LeiosEb.of(bytes)
    // W49 forgeLeiosEb keeps the input byte sequence. With a repeated input the body's
    // ordered map is shorter, so it cannot supply positional hashes for this sequence.
    val closure =
      if body.size == bytes.length then body.transactions.zipWith(bytes)((ref, tx) => ref._1 -> tx)
      else bytes.map(tx => LeiosEb.hashTx(tx) -> tx)
    ForgedLeiosEb(
      EbPoint(Word64.clamped(slot), LeiosEb.hashOf(body.transactions.toVector)),
      body,
      closure,
      protVer
    )
