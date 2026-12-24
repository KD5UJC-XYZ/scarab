// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  DetachedRecordsReferenceSuite,
  TestLedger,
  TxEnvelope,
  TxEnvelopeReferenceSuite,
  TxIn
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Alonzo, Babbage, Conway, Mary, Shelley}
import xyz.kd5ujc.scarab.node.mempool.{MempoolState, Rejection, Submission}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** The engine reads a transaction's bytes as the node's mempool does, on the recorded encodings of
  * the reference's: what the one refuses the other refuses for the same cause, and what the one
  * reads the other judges.
  */
class LedgerEngineReaderSuite extends FunSuite:
  import EngineKit.*

  private def sessionOf(era: Era): Option[Session] = era match
    case Era.Shelley => Some(session(EngineEra.InShelley, state[Shelley](2, Map.empty)))
    case Era.Allegra => Some(session(EngineEra.InAllegra, state[Allegra](3, Map.empty)))
    case Era.Mary    => Some(session(EngineEra.InMary, state[Mary](4, Map.empty)))
    case Era.Alonzo  => Some(session(EngineEra.InAlonzo, state[Alonzo](5, Map.empty)))
    case Era.Babbage => Some(session(EngineEra.InBabbage, state[Babbage](7, Map.empty)))
    case Era.Conway  => Some(session(EngineEra.InConway, state[Conway](9, Map.empty)))
    case Era.Byron | Era.Dijkstra => None

  /** `Some` of the shared refusal, or `None` where both read the bytes. */
  private def agreed(name: String, era: Era, raw: Bytes): Option[MalformedTx] =
    val s = sessionOf(era).getOrElse(fail(s"$name: no session of $era"))
    val node = MempoolState.read(Submission(era.index, raw), ReferenceBuild.Release11_1)
    (node, LedgerEngine.submit(s, raw)) match
      case (Left(Rejection.Malformed(cause)), Right(TxVerdict.Malformed(found))) =>
        assertEquals(found, MalformedTx.Undecodable(cause), name)
        Some(found)
      case (Right(_), Right(TxVerdict.Refused(_))) => None
      case (read, verdict) => fail(s"$name: the node $read, the engine $verdict")

  private val envelopes =
    TxEnvelopeReferenceSuite.load.filter(r => sessionOf(r.era).isDefined).map { r =>
      (r.name, r.era, r.raw, r.accepted)
    }
  private val detached = DetachedRecordsReferenceSuite.load
    .filter(r =>
      r.kind == DetachedRecordsReferenceSuite.Kind.Transaction && sessionOf(r.era).isDefined
    )
    .map(r => (r.name, r.era, r.raw, r.accepted))

  for (corpus, rows) <- Vector("envelopes" -> envelopes, "detached records" -> detached) do
    test(s"the recorded $corpus of every era: one result, and the reference's") {
      assertEquals(rows.map(_._2).toSet.size, 6, "the eras")
      assert(rows.exists(_._4) && rows.exists(!_._4))
      rows.foreach((name, era, raw, accepted) =>
        assertEquals(agreed(name, era, raw).isEmpty, accepted, name)
      )
    }

    test(s"a byte after any of the recorded $corpus is refused by both") {
      rows.foreach((name, era, raw, _) =>
        assert(agreed(name, era, raw ++ Bytes(Vector(0))).isDefined, name)
      )
    }

  test("an envelope without its flag is the transaction with it, under the same id") {
    val alice = TestLedger.key(1)
    val in = TestLedger.txIn(1)
    val s = session(
      EngineEra.InConway,
      state[Conway](
        9,
        Map(in -> ConwayTestKit.stored(TestLedger.out(alice.address(), 100 * ada)))
      )
    )
    val tx = ConwayTestKit.encode(
      TestLedger.tx(
        TestLedger.body("pay", Vector(in), Vector(TestLedger.out(alice.address(), 99 * ada)), ada),
        Vector.empty
      ),
      Vector(alice)
    )
    val short = Cb.arr(tx.parts.body, tx.parts.witnesses, Cb.`null`)
    // the node reads it as the four-field one: one id, one flag
    val read = Vector(TxEnvelope.envelope(tx.parts), short).map(raw =>
      MempoolState.read(Submission(Era.Conway.index, raw), ReferenceBuild.Release11_1)
    )
    assert(read.forall(_.isRight), s"$read")
    assertEquals(read.distinct.size, 1)
    val after = Vector(TxEnvelope.envelope(tx.parts), short).map(raw =>
      LedgerEngine.submit(s, raw) match
        case Right(TxVerdict.Accepted(next, _)) => next.state(EngineEra.InConway)
        case other                              => fail(s"$other")
    )
    assertEquals(after.distinct.size, 1)
    assertEquals(
      after.flatten.map(_.es.ls.utxo.utxo.utxo.toMap.keySet.toSet).distinct,
      Vector(Set(TxIn(tx.id, 0)))
    )
  }
