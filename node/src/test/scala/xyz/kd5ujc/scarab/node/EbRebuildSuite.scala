// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{BothLevels, EraTx, Mismatch, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.EbReferences
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.node.LeiosClosureCheck.{EbLimits, Rebuild}
import xyz.kd5ujc.scarab.node.mempool.DijkstraRead
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.LeiosTxHash

/** The re-builder's checks of an endorser block that rc-2026w49's voter adds to its transactions'
  * own (`validateEraEndorserBlock`, ouroboros-consensus a65b396b `ouroboros-consensus-cardano/src/
  * shelley/Ouroboros/Consensus/Shelley/Leios.hs:178-272`; `mkInitEbReBuilderStateDijkstra`,
  * `snocTxEbReBuilderDijkstra`, `finalizeEbReBuilderDijkstra`, `eras/dijkstra/impl/src/Cardano/
  * Ledger/Dijkstra/Block/Endorser/ReBuilder.hs:203-403`, cardano-ledger cf400247): the references'
  * size and their declared sizes' sum, saturated at a `Word32`; each transaction's hash and size
  * against its reference; the transactions' bytes, units and reference scripts within the endorser
  * block's limits.
  */
class EbRebuildSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private val word32 = (1L << 32) - 1
  private val roomy =
    EbLimits(1L << 20, 1L << 20, ExUnits(BigInt(1) << 40, BigInt(1) << 40), 1L << 20)

  private def hashOf(n: Int): LeiosTxHash = LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(n.toByte)))

  /** References of the given sizes, written as the map `eb_references` is. */
  private def declaring(sizes: Long*): EbReferences =
    val entries = sizes.toVector.zipWithIndex.map((n, i) =>
      "5820" + hashOf(i + 1).bytes.hex + (if n <= 23 then f"$n%02x" else f"1a$n%08x")
    )
    val head = f"${0xa0 + entries.size}%02x"
    EbReferences.decode(hex(head + entries.mkString)).fold(e => fail(e.toString), identity)

  test("the references' size at most maxEndorserBlockReferencesSize") {
    val refs = declaring(10, 20)
    assertEquals(LeiosClosureCheck.initChecks(refs, roomy), Right(()))
    val tight = roomy.copy(references = refs.originalBytesSize - 1)
    assertEquals(
      LeiosClosureCheck.initChecks(refs, tight),
      Left(EbRefusal.ReferencesSizeTooBig(Mismatch(refs.originalBytesSize, tight.references)))
    )
  }

  test("the declared sizes are summed saturated at a Word32 against maxEndorserBlockTxsSize") {
    // two of 2^32 - 1: their sum saturates at 2^32 - 1 (`ReBuilder.hs:246-251`, cardano-ledger
    // cf400247)
    val refs = declaring(word32, word32)
    assertEquals(
      LeiosClosureCheck.initChecks(refs, roomy.copy(txs = word32 - 1)),
      Left(EbRefusal.DeclaredTxsSizeTooBig(Mismatch(word32, word32 - 1)))
    )
    assertEquals(LeiosClosureCheck.initChecks(refs, roomy.copy(txs = word32)), Right(()))
  }

  /** The devnet wallet's transaction, the only one these checks need a value of. */
  private lazy val tx: Tx[TxLevel.Top, Dijkstra] =
    val json =
      parser.parse(Files.readString(Path.of("fixtures", "dijkstra-devnet", "transaction.json")))
    val raw = hex(
      json.flatMap(_.hcursor.get[String]("cborHex")).fold(e => fail(e.getMessage), identity)
    )
    DijkstraRead.submitted(raw).fold(e => fail(e.toString), _.tx)

  private val units: ExUnits = EraTx.dijkstra.getTotalExUnits[TxLevel.Top](tx)(using BothLevels.Top)

  private def rebuild(limits: EbLimits, refs: (LeiosTxHash, Long)*): Rebuild =
    Rebuild(refs.toVector, Vector(100L), limits)

  test("a transaction is its reference's: the hash, then the size, at its position") {
    val ok = rebuild(roomy, hashOf(1) -> 100L)
    assertEquals(
      LeiosClosureCheck.snoc(ok, 0, hashOf(1), tx, 0L, ExUnits.zero, 7L),
      Right((100L, units, 7L))
    )
    assertEquals(
      LeiosClosureCheck.snoc(ok, 0, hashOf(2), tx, 0L, ExUnits.zero, 0L),
      Left(EbRefusal.TxHashMismatch(0, Mismatch(hashOf(2), hashOf(1))))
    )
    assertEquals(
      LeiosClosureCheck
        .snoc(rebuild(roomy, hashOf(1) -> 99L), 0, hashOf(1), tx, 0L, ExUnits.zero, 0L),
      Left(EbRefusal.TxSizeMismatch(0, Mismatch(100L, 99L)))
    )
    assertEquals(
      LeiosClosureCheck.snoc(ok, 1, hashOf(1), tx, 0L, ExUnits.zero, 0L),
      Left(EbRefusal.NoSuchReference(1))
    )
  }

  test("the transactions so far within the endorser block's bytes, units and reference scripts") {
    def at(limits: EbLimits, txsSize: Long, refScripts: Long) =
      LeiosClosureCheck.snoc(
        rebuild(limits, hashOf(1) -> 100L),
        0,
        hashOf(1),
        tx,
        txsSize,
        ExUnits.zero,
        refScripts
      )
    assertEquals(
      at(roomy.copy(txs = 149L), 50L, 0L),
      Left(EbRefusal.TxsSizeTooBig(Mismatch(150L, 149L)))
    )
    assertEquals(at(roomy.copy(txs = 150L), 50L, 0L).map(_._1), Right(150L))
    assertEquals(
      at(roomy.copy(refScripts = 9L), 0L, 10L),
      Left(EbRefusal.RefScriptsSizeTooBig(Mismatch(10L, 9L)))
    )
    val fewer = ExUnits(units.mem - 1, units.steps)
    if units.mem > 0 then
      assertEquals(
        at(roomy.copy(units = fewer), 0L, 0L),
        Left(EbRefusal.ExUnitsTooBig(Mismatch(units, fewer)))
      )
  }
