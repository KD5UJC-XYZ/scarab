// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import cats.data.{NonEmptyVector, Writer}
import cats.mtl.Tell
import io.circe.Json
import munit.FunSuite
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import xyz.kd5ujc.scarab.ledger.{LedgerFailure, ProviderDefect}
import xyz.kd5ujc.scarab.ledger.state.VocabError
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{MempoolEvent, Rejection}
import xyz.kd5ujc.scarab.node.read.ConwayView

/** The reference's mempool lines beside the pool's own: built only where a sink wants their kind,
  * and a refusal's only where the reference traces one (`TraceMempoolRejectedTx`,
  * ouroboros-consensus 82ecba32 `Mempool/Update.hs`).
  */
class MempoolLinesSuite extends FunSuite:
  private val id = Bytes.fromArray(Array.fill(32)(0xab.toByte))
  private val every: EventKind => Boolean = _ => true

  private type Logged[A] = Writer[Vector[Line], A]

  /** The lines the log was told, in order. */
  private given Log[Logged] = new Tell[Logged, Line]:
    def functor = cats.Functor[Logged]
    def tell(line: Line): Logged[Unit] = Writer.tell(Vector(line))

  private def rejected(reason: Rejection): MempoolEvent =
    MempoolEvent.Rejected(Some(id), reason, 2, 600L)

  test(
    "a refusal by the soft time limit or of a transaction already held has the reference's line"
  ) {
    List(
      Rejection.AlreadyHeld(id),
      Rejection.TooSlow(
        id,
        xyz.kd5ujc.scarab.protocol.Era.Conway,
        2.seconds,
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
      )
    ).foreach(reason =>
      assertEquals(
        MempoolLines.beside(rejected(reason), every).map(_.kind),
        Some(EventKind.RejectedTx)
      )
    )
  }

  test(
    "a defect of the state, no verdict, a transaction larger than the pool or no ledger state: no line"
  ) {
    val unverifiable = LedgerFailure.Unverifiable(
      id,
      ProviderDefect.Ed25519(
        VerificationError.ImplementationFailure(new IllegalStateException("broke"))
      )
    )
    List(
      Rejection.Ledger(unverifiable),
      Rejection.Ledger(
        LedgerFailure.StateOutOfRange(id, VocabError.OutOfRange(VocabError.Kind.CompactCoin, -1))
      ),
      Rejection.Full(TxMeasure(300, 0, 0, 0), TxMeasure(100, 0, 0, 0)),
      Rejection.NoLedger(ConwayView.Unavailable.InByron)
    ).foreach(reason => assertEquals(MempoolLines.beside(rejected(reason), every), None, reason))
  }

  test("the removals' line lists the transactions last first, as the reference's fold prepends") {
    val other = Bytes.fromArray(Array.fill(32)(0xcd.toByte))
    val line = MempoolLines.removed(NonEmptyVector.of(id, other), 0, 0L)
    assertEquals(
      line.fields.toMap.get("txs"),
      Some(
        Json.arr(
          Vector(other, id).map(i =>
            Json.obj("tx" -> Json.obj("txid" -> Json.fromString(i.hex.take(8))))
          )*
        )
      )
    )
  }

  test("neither edge of TookSnapshot is built where no sink wants it") {
    import xyz.kd5ujc.scarab.storage.StorageEvent
    val started = StorageEvent.SnapshotStarted(LogSamples.block)
    val written = StorageEvent.SnapshotWritten("4200-abab", LogSamples.anchor, 2048L, 15L)
    def kinds(wanted: EventKind => Boolean, event: StorageEvent) =
      Log.storage[Logged](wanted).emit(event).run._1.map(_.kind)
    val unwanted: EventKind => Boolean = _ != EventKind.TookSnapshot
    assertEquals(kinds(unwanted, started), Vector.empty)
    assertEquals(kinds(unwanted, written), Vector(EventKind.SnapshotWritten))
    assertEquals(kinds(every, started), Vector(EventKind.TookSnapshot))
    assertEquals(kinds(every, written), Vector(EventKind.SnapshotWritten, EventKind.TookSnapshot))
  }

  test("a line no sink wants is not built, and neither is the removals' line") {
    val nothing: EventKind => Boolean = _ => false
    assertEquals(MempoolLines.beside(MempoolEvent.Added(id, 300, 2, 600L), nothing), None)
    assertEquals(MempoolLines.beside(rejected(Rejection.AlreadyHeld(id)), nothing), None)
    val invalidated = MempoolEvent.Invalidated(NonEmptyVector.one(id), 1, 300L)
    val (lines, _) = Log.mempool[Logged](_ != EventKind.RemoveTxs).emit(invalidated).run
    assertEquals(lines, Vector.empty)
    val (wanted, _) = Log.mempool[Logged](every).emit(invalidated).run
    assertEquals(wanted.map(_.kind), Vector(EventKind.RemoveTxs))
  }

  test(
    "a count of unspent outputs past an Int's range is written whole, as locli's Word64 reads it"
  ) {
    val line = LedgerLines.metrics(
      xyz.kd5ujc.scarab.node.LedgerMetrics(BigInt(1), 3000000000L, 0, 0.0)
    )
    assertEquals(line.fields.toMap.get("utxoSize"), Some(Json.fromLong(3000000000L)))
  }

  test(
    "the density is written as the reference writes it: the double's exact value, in aeson's form"
  ) {
    // the first two as cardano-node 11.1.3 pools of a devnet wrote them
    List(
      4.0 / 119.0 -> "3.3613445378151259046450860523691517300903797149658203125e-2",
      2.0 / 13.0 -> "0.15384615384615385469402326634735800325870513916015625",
      0.05 -> "5.000000000000000277555756156289135105907917022705078125e-2",
      0.5 -> "0.5",
      0.0 -> "0",
      2.0 -> "2"
    ).foreach((density, text) => assertEquals(LedgerLines.exact(density).noSpaces, text, density))
  }
