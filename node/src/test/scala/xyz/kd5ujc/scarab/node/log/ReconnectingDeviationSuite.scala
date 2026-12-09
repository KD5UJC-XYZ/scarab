// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.FollowerEvent
import xyz.kd5ujc.scarab.ledger.PeerError
import xyz.kd5ujc.scarab.protocol.{NetworkError, TxSubmissionPolicy}

/** A connection lost to the approved deviation of ADR 0008's amendment of 2026-11-14 (a body asked
  * for again under the same advertisement) says so on its `reconnecting` line, with the id, while
  * its `reason` stays the reference's refusal: so that the deviation's firings can be counted.
  */
class ReconnectingDeviationSuite extends FunSuite:
  private val id = Bytes(Vector.fill(31)(0.toByte) :+ 7.toByte)

  private def fields(reason: PeerError): Map[String, Json] =
    summon[Traced[Traced.FollowerLine]]
      .line(FollowerEvent.Reconnecting(reason, 3))
      .fields
      .toMap

  private def lost(violation: TxSubmissionPolicy.Violation): PeerError =
    PeerError.Protocol(NetworkError.TxSubmission(violation))

  test(
    "the deviation's firing names its record, its rule and the id; the reason is the reference's"
  ) {
    val deviation = fields(lost(TxSubmissionPolicy.Violation.AlreadyRequested(id)))
    assertEquals(
      deviation.get("approvedDeviation"),
      Some(
        Json.obj(
          "record" -> Json.fromString(
            "ADR 0008, amendment of 2026-11-14 (requests for transaction bodies)"
          ),
          "rule" -> Json.fromString("AlreadyRequested"),
          "txId" -> Json.fromString(id.hex)
        )
      )
    )
    // the reason does not tell them apart: the reference refuses an id outside the window so
    val reference = fields(lost(TxSubmissionPolicy.Violation.RequestedUnavailableTx))
    assertEquals(deviation.get("reason"), reference.get("reason"))
    assertEquals(deviation.get("attempt"), Some(Json.fromInt(3)))
  }

  test("no other loss carries the field") {
    List(
      TxSubmissionPolicy.Violation.RequestedUnavailableTx,
      TxSubmissionPolicy.Violation.DuplicateTxIds(id),
      TxSubmissionPolicy.Violation.RequestedTooManyTxids(11, 0, 10)
    ).foreach(v => assertEquals(fields(lost(v)).get("approvedDeviation"), None, v.toString))
  }
