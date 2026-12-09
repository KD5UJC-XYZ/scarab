// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import TxSubmissionPolicy.{OutboundVersion, Violation, acknowledge, answered}

/** How the side that offers transactions answers a request for more ids than its window holds
  * (`TxOutboundVersion`, `recvMsgRequestTxIds`, ouroboros-network 7732e7ec
  * `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:89-222`), and which builds'
  * connections answer so (`txOutboundVersion`, `cardano-diffusion/lib/Cardano/Network/
  * NodeToNode.hs:389-391` at 7732e7ec).
  */
class TxOutboundVersionSuite extends munit.FunSuite:
  private val five = Vector.fill(5)(())
  private val ten = Vector.fill(10)(())

  test("the Leios build answers by its own window from version 16; the release builds never do") {
    assertEquals(NtnVersionTable.Leios.txOutbound(NtnVersion.V15), OutboundVersion.V1)
    assertEquals(NtnVersionTable.Leios.txOutbound(NtnVersion.V16), OutboundVersion.V2)
    assertEquals(NtnVersionTable.Leios.txOutbound(NtnVersion.V17), OutboundVersion.V2)
    NtnVersionTable.Release.versions.foreach(v =>
      assertEquals(NtnVersionTable.Release.txOutbound(v), OutboundVersion.V1, v.toString)
    )
  }

  test("a request past the window is a violation under V1 and answered with what fits under V2") {
    assertEquals(
      acknowledge(five, blocking = false, ack = 0, request = 10, OutboundVersion.V1),
      Left(Violation.RequestedTooManyTxids(10, 5, 10))
    )
    assertEquals(
      acknowledge(five, blocking = false, ack = 0, request = 10, OutboundVersion.V2),
      Right(five)
    )
    assertEquals(answered(OutboundVersion.V2, 5, 10), 5)
    assertEquals(answered(OutboundVersion.V1, 5, 10), 10)
    // a blocking request with nothing outstanding: at most the window
    assertEquals(
      acknowledge(Vector.empty[Unit], blocking = true, ack = 0, request = 15, OutboundVersion.V2),
      Right(Vector.empty)
    )
    assertEquals(answered(OutboundVersion.V2, 0, 15), 10)
  }

  test("under V2 a full window answers a non-blocking request with no id, not a violation") {
    assertEquals(
      acknowledge(ten, blocking = false, ack = 0, request = 3, OutboundVersion.V2),
      Right(ten)
    )
    assertEquals(answered(OutboundVersion.V2, 10, 3), 0)
    assertEquals(
      acknowledge(ten, blocking = false, ack = 0, request = 3, OutboundVersion.V1),
      Left(Violation.RequestedTooManyTxids(3, 10, 10))
    )
  }

  test("the other refusals are the same under both: judged on the request as it came") {
    OutboundVersion.values.foreach { v =>
      assertEquals(
        acknowledge(five, blocking = false, ack = 0, request = 0, v),
        Left(Violation.RequestedNothing),
        v.toString
      )
      assertEquals(
        acknowledge(five, blocking = true, ack = 0, request = 1, v),
        Left(Violation.RequestBlocking),
        v.toString
      )
      assertEquals(
        acknowledge(five, blocking = false, ack = 6, request = 1, v),
        Left(Violation.AckedTooManyTxids),
        v.toString
      )
      assertEquals(
        acknowledge(Vector.empty[Unit], blocking = false, ack = 0, request = 1, v),
        Left(Violation.RequestNonBlocking),
        v.toString
      )
    }
  }
end TxOutboundVersionSuite
