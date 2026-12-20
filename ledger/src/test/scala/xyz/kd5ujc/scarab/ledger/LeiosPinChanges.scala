// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

/** The recorded cases whose verdict, recorded from the Leios build at cardano-ledger 9df9f98c
  * (rc-2026w47), the build's new pins (cardano-ledger 2db03976, then cf400247 with cardano-base
  * 3446787a for rc-2026w49) change, by the case's name, with the commit that changed it. A suite
  * that reads the fixtures holding them (`fixtures/reference/leios-testnet- blocks`,
  * `fixtures/reference/dijkstra-crossing`) leaves them out until the fixtures are recorded again at
  * the new pin (#1573); a test names a case it leaves out with its reason.
  */
object LeiosPinChanges:
  private val emptyGuards =
    "cardano-ledger 3c1f6bbd0 refuses an empty set of guards (Dijkstra/TxBody.hs:399-405, 2db03976)"
  private val repeatedRedeemer =
    "cardano-ledger 262016784 refuses a redeemer purpose named twice from version 12 " +
      "(Alonzo/TxWits.hs:566-601, 2db03976)"

  private val uncompressedBlsKey =
    "cardano-base 3446787a (#708, 3d2af16) reads a voting key of 192 bytes and a proof of 96, " +
      "uncompressed, so a registration's compressed key is refused (ledger#6290, cardano-ledger " +
      "cf400247 `bls_key`, dijkstra.cddl:488)"
  private val subgroupAtVerification =
    "cardano-base 3446787a (#708, 301bc5b) checks a signature's subgroup when it verifies it, not " +
      "when it decodes it: the block is read, and refused by LEIOSCERT"
  private val definiteBytesAndText =
    "cardano-ledger 8261c3ff (rc-2026w51, cardano-ledger#6326) makes decodeBytes, decodeByteArray " +
      "and decodeString definite-length at every decoder version (Decoding/Decoder.hs)"

  /** The cases of `fixtures/reference/leios-testnet-blocks` whose recorded verdict no longer holds.
    */
  private val testnetBlocks: Map[String, String] = Map(
    "tx guards empty" -> emptyGuards,
    "tx witnesses redeemers with a purpose twice" -> repeatedRedeemer,
    "tx witnesses redeemers with a purpose twice keep the last value" -> repeatedRedeemer,
    "peras certificate chunked bytes" -> definiteBytesAndText,
    "leios certificate signature chunked" -> definiteBytesAndText,
    "header issuer key chunked" -> definiteBytesAndText,
    "header issuer key after 244 empty chunks, 1100 bytes" -> definiteBytesAndText,
    "header issuer key after 4000 empty chunks" -> definiteBytesAndText,
    "tx input id chunked" -> definiteBytesAndText,
    "tx output inline datum chunked" -> definiteBytesAndText,
    "tx output reference script chunked program" -> definiteBytesAndText,
    "tx output address chunked" -> definiteBytesAndText,
    "tx output value with an asset name chunked" -> definiteBytesAndText,
    "tx script integrity hash chunked" -> definiteBytesAndText,
    "tx certificate anchor url chunked" -> definiteBytesAndText,
    "tx pool relay dns name chunked" -> definiteBytesAndText,
    "tx withdrawals from an account chunked" -> definiteBytesAndText,
    "tx witnesses vkey chunked" -> definiteBytesAndText
  )

  /** The cases of `fixtures/reference/dijkstra-crossing` whose recorded verdict no longer holds. */
  private val dijkstraCrossing: Map[String, String] = Map(
    "decoding/redeemers-repeated-key-in-a-map-is-tolerated" -> repeatedRedeemer
  )

  /** The case names and why their recorded verdict no longer holds. */
  val changed: Map[String, String] = Map(
    "tx pool registration with a voting key" -> uncompressedBlsKey,
    "tx pool registration with a voting key indefinite" -> uncompressedBlsKey,
    "tx pool registration with a voting key chunked" -> uncompressedBlsKey,
    "tx pool registration indefinite with a voting key" -> uncompressedBlsKey,
    "leios certificate signature outside the subgroup" -> subgroupAtVerification
  ) ++ testnetBlocks ++ dijkstraCrossing

  /** Whether the recorded verdict of the case `name` still holds at the new pin. */
  def unchanged(name: String): Boolean = !changed.contains(name)
