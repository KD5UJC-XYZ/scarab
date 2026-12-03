// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

/** The recorded cases whose verdict, recorded from the Leios build at cardano-ledger 9df9f98c
  * (rc-2026w47), the build's new pin 2db03976 changes, by the case's name, with the commit that
  * changed it. A suite that reads the fixtures holding them (`fixtures/reference/leios-testnet-
  * blocks`, `fixtures/reference/dijkstra-crossing`) leaves them out until the fixtures are recorded
  * again at the new pin (#1573); a test names a case it leaves out with its reason.
  */
object LeiosPinChanges:
  private val emptyGuards =
    "cardano-ledger 3c1f6bbd0 refuses an empty set of guards (Dijkstra/TxBody.hs:399-405, 2db03976)"
  private val repeatedRedeemer =
    "cardano-ledger 262016784 refuses a redeemer purpose named twice from version 12 " +
      "(Alonzo/TxWits.hs:566-601, 2db03976)"

  /** The case names and why their recorded verdict no longer holds. */
  val changed: Map[String, String] = Map(
    // fixtures/reference/leios-testnet-blocks
    "tx guards empty" -> emptyGuards,
    "tx witnesses redeemers with a purpose twice" -> repeatedRedeemer,
    "tx witnesses redeemers with a purpose twice keep the last value" -> repeatedRedeemer,
    // fixtures/reference/dijkstra-crossing
    "decoding/redeemers-repeated-key-in-a-map-is-tolerated" -> repeatedRedeemer
  )

  /** Whether the recorded verdict of the case `name` still holds at the new pin. */
  def unchanged(name: String): Boolean = !changed.contains(name)
