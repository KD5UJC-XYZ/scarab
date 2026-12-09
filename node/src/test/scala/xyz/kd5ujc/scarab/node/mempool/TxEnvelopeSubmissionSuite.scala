// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.ledger.{
  DecodeField,
  LedgerDecodeError,
  TransactionDecodeProblem,
  TxEnvelope,
  TxEnvelopeReferenceSuite
}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** The mempool reads a submitted Conway transaction as the reference reads it, with or without its
  * validity flag, definite or indefinite (`decodeRecordNamed "AlonzoTx"`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:532-553`, cardano-ledger f649f975), and would
  * relay what the reference relays for it: the Conway lines of
  * `fixtures/reference/tx-envelope/cases.jsonl` with their verdicts, ids and relayed bytes (#699).
  */
class TxEnvelopeSubmissionSuite extends FunSuite:
  private val rows = TxEnvelopeReferenceSuite.load.filter(_.era == Era.Conway)

  test("the Conway lines are there, with and without the flag") {
    assert(rows.exists(r => r.accepted && r.name.endsWith(" without its flag")))
    assert(rows.exists(r => !r.accepted))
  }

  for row <- rows do
    test(row.name) {
      MempoolState.read(
        Submission(Era.Conway.index, row.raw),
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
      ) match
        case Right(MempoolState.Read.Decoded(InEra.InConway(parsed))) =>
          assert(row.accepted, s"the reference refuses this encoding: ${row.failure}")
          row.txid.foreach(id => assertEquals(parsed.id.hex, id, "the transaction id"))
          row.wire.foreach(w =>
            assertEquals(TxEnvelope.envelope(parsed.parts).hex, w, "the relayed bytes")
          )
        case Right(other) => fail(s"unexpected read: $other")
        case Left(r) => assert(!row.accepted, s"the reference accepts this encoding: ${r.message}")
    }

  test("truncated and size-mismatched Conway envelopes report the reference's first failure") {
    val by = rows.map(r => r.name -> r).toMap
    def readCause(name: String) =
      val row = by.getOrElse(name, fail(s"no case $name"))
      MempoolState.read(Submission(Era.Conway.index, row.raw), ReferenceBuild.Release11_1)
    def malformed(cause: LedgerDecodeError): Either[Rejection, MempoolState.Read] =
      Left(Rejection.Malformed(TransactionDecodeProblem.Ledger(cause)))
    assertEquals(
      readCause("conway transaction a flag and no auxiliary data"),
      malformed(LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd))
    )
    assertEquals(
      readCause("conway transaction indefinite with a flag and no auxiliary data"),
      malformed(
        LedgerDecodeError.Expected(
          DecodeField.AuxiliaryData,
          LedgerDecodeError.Shape.ArrayOrMap,
          Value.Simple(31)
        )
      )
    )
    assertEquals(
      readCause("conway transaction four items with null third"),
      malformed(LedgerDecodeError.ArrayLength(DecodeField.Transaction, 3, 4))
    )
    assertEquals(
      readCause("conway transaction four items with auxiliary data third"),
      malformed(LedgerDecodeError.ArrayLength(DecodeField.Transaction, 3, 4))
    )
    assertEquals(
      readCause("conway transaction indefinite four items with null third"),
      malformed(LedgerDecodeError.IndefiniteLength(DecodeField.Transaction))
    )
    val badBody = Bytes.fromHex("8100").fold(e => fail(e.toString), identity)
    assertEquals(
      MempoolState.read(Submission(Era.Conway.index, badBody), ReferenceBuild.Release11_1),
      malformed(
        LedgerDecodeError.Expected(
          DecodeField.TransactionBody,
          LedgerDecodeError.Shape.Map,
          Value.UInt(0)
        )
      )
    )
  }
