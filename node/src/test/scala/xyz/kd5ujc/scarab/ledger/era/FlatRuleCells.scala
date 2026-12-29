// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{FlatRecording, TxEnv}
import xyz.kd5ujc.scarab.ledger.state.{EraTag, LedgerState, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The cells of `fixtures/pre-conway-flat-rules` (#85): what the era rules gave on a case once the
  * flat rules gave the same, in the era's own types, so that the era rules stay held to the flat
  * rules' judgments once those are deleted.
  */
object FlatRuleCells:
  /** Row identity of the pre-Conway rules recorded at #85. The case still runs under the selected
    * build; the Leios column of these historical recordings was named at rc-2026w47.
    */
  def caseKey(name: String, build: ReferenceBuild, validation: TxEnv.Validation): String =
    val column = build match
      case ReferenceBuild.Release11_1 => "11.1"
      case ReferenceBuild.Release11_2 => "11.2"
      case ReferenceBuild.Leios       => "leios-rc-2026w47"
      case ReferenceBuild.Release12_0 => "12.0"
    s"$name $column $validation"

  /** A refusal: `R:` and the cell of the era's failures, whole and in order. */
  def refused(failures: Iterable[Any]): String = "R:" + FlatRecording.cell(failures.toList)

  /** An admission: `A:`, the digest of the ledger state after it as the flat block recordings take
    * it, with this recording's canonical text ([[FlatBlockRecordings.stateBy]]), and the cell of
    * each of `more` (the events told, the counters), each after a `:`.
    */
  def admitted[E <: EraTag](ls: LedgerState[E], more: Any*)(using ShelleyBasedEra[E]): String =
    ("A" +: FlatBlockRecordings.stateBy(ls, FlatRecording.canonical) +: more.map(
      FlatRecording.cell
    ))
      .mkString(":")

  /** An admission whose state is not a ledger state (UTXO's, UTXOW's): `A:` and the cell of the
    * state's canonical text, then the cell of each of `more`.
    */
  def admittedValue(state: Any, more: Any*): String =
    ("A" +: FlatRecording.cell(state) +: more.map(FlatRecording.cell)).mkString(":")

  /** Any other value the era side gives, by the cell of its canonical text. */
  def value(a: Any): String = "V:" + FlatRecording.cell(a)

  /** The bytes of a refusal's encoding, or `-` for none: `B:` and their digest. */
  def bytes(b: Option[Bytes]): String = b.fold("-")(x => "B:" + FlatRecording.digest(x.toArray))
