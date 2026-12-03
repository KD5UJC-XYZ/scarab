// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import xyz.kd5ujc.scarab.codec.Bytes

/** The 32-byte hash of the ranking block that announced an endorser block, which votes and
  * certificates sign.
  */
opaque type RbHash = Bytes

object RbHash:
  val size: Int = 32
  def fromBytes(bytes: Bytes): Option[RbHash] = if bytes.size == size then Some(bytes) else None

  extension (h: RbHash)
    def bytes: Bytes = h

    /** The message a vote's or a certificate's signature is over: `getSignableRepresentation =
      * hashToBytes . unRankingBlockHash`, the hash's 32 bytes alone (ouroboros-consensus 3d046fb64e
      * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:161-162`),
      * as LEIOSCERT verifies a certificate (`hashToBytes (extractHash lseAnnouncedInBlockHeader)`,
      * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/LeiosCert.hs:134-138`, cardano-ledger
      * 16f321e871).
      *
      * The one place of this format. The build of rc-2026w48 signed and verified the hash's CBOR
      * encoding instead, a byte string of 32 bytes behind its head `58 20`, only to stay compatible
      * with the Leios prototype (ouroboros-consensus 55fd85049, "sign the CBOR of the ranking block
      * hash, as the prototype does", `Leios/Types.hs:163-164` at e22007791; cardano-ledger
      * 17c3bda47, `LeiosCert.hs:138-139` at 2db03976), as rc-2026w47 did.
      */
    def signable: Bytes = h
