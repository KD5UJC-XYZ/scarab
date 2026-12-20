// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.Unsigned
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{BothLevels, EraTx, Mismatch, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.EbAnnouncement as LedgerEbAnnouncement
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraTx, EbReferences}
import xyz.kd5ujc.scarab.ledger.era.rules.EbPredFailure
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, EbAnnouncement, Hash32, SlotNo}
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

  private val pp = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.testnetPParams
  private val slot = SlotNo.fromUnsigned(7L)
  private val header =
    Hash32.fromBytes(Bytes(Vector.fill(32)(9.toByte))).fold(e => fail(e.toString), identity)

  /** The state's announcement of `refs`, made at `slot`, not applied. */
  private def announcing(refs: EbReferences): EbAnnouncement =
    EbAnnouncement(LedgerEbAnnouncement(refs.hash, refs.originalBytesSize), slot, header, false)

  private def init(announced: Option[EbAnnouncement], refs: EbReferences, limits: EbLimits) =
    LeiosClosureCheck.initChecks(announced, slot, refs, pp, limits)

  test("the references are the state's announcement's, in the re-builder's order") {
    val refs = declaring(10, 20)
    val ebA = announcing(refs)
    assertEquals(init(Some(ebA), refs, roomy), Right(()))
    assertEquals(
      init(None, refs, roomy),
      Left(EbRefusal.Announcement(EbPredFailure.EbWasNotAnnouncedInEB(refs.hash)))
    )
    val other = declaring(10, 21)
    assertEquals(
      init(
        Some(ebA.copy(announcement = LedgerEbAnnouncement(other.hash, refs.originalBytesSize))),
        refs,
        roomy
      ),
      Left(
        EbRefusal.Announcement(
          EbPredFailure.EbAnnouncementHashMismatchInEB(Mismatch(refs.hash, other.hash))
        )
      )
    )
    assertEquals(
      init(
        Some(ebA.copy(announcement = LedgerEbAnnouncement(refs.hash, refs.originalBytesSize + 1))),
        refs,
        roomy
      ),
      Left(
        EbRefusal.Announcement(
          EbPredFailure.EbAnnouncementSizeMismatchInEB(
            Mismatch(refs.originalBytesSize, refs.originalBytesSize + 1)
          )
        )
      )
    )
    assertEquals(
      init(Some(ebA.copy(isApplied = true)), refs, roomy),
      Left(EbRefusal.Announcement(EbPredFailure.EbAlreadyAppliedInEB(refs.hash)))
    )
    val later = SlotNo.fromUnsigned(8L)
    assertEquals(
      init(Some(ebA.copy(slotNo = later)), refs, roomy),
      Left(
        EbRefusal.Announcement(EbPredFailure.EbAnnouncementSlotMismatchInEB(Mismatch(slot, later)))
      )
    )
  }

  test("the declared sizes are summed saturated at a Word32 against maxEndorserBlockTxsSize") {
    // two of 2^32 - 1: their sum saturates at 2^32 - 1 (`ReBuilder.hs:246-251`, cardano-ledger
    // cf400247)
    val refs = declaring(word32, word32)
    assertEquals(
      init(Some(announcing(refs)), refs, roomy.copy(txs = word32 - 1)),
      Left(EbRefusal.DeclaredTxsSizeTooBig(Mismatch(word32, word32 - 1)))
    )
    assertEquals(init(Some(announcing(refs)), refs, roomy.copy(txs = word32)), Right(()))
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
  private val txHash: LeiosTxHash = DijkstraTx.hashAnnotated(tx)
  private val txSize: Long = DijkstraTx.originalBytesSize32(tx).value.toLong

  private def w32(n: Long): Unsigned[W32] = Unsigned.wrapping[W32](BigInt(n))

  private def rebuild(limits: EbLimits, refs: (LeiosTxHash, Long)*): Rebuild =
    Rebuild(refs.toVector.map((h, n) => (h, w32(n))), limits)

  test("a transaction is its reference's: the hash, then the size, at its position") {
    val ok = rebuild(roomy, txHash -> txSize)
    assertEquals(
      LeiosClosureCheck.snoc(ok, 0, tx, w32(0L), ExUnits.zero, 7L),
      Right((w32(txSize), units, 7L))
    )
    // the transaction's own hash against the reference, whatever label it is stored under
    assertEquals(
      LeiosClosureCheck.snoc(
        rebuild(roomy, hashOf(2) -> txSize),
        0,
        tx,
        w32(0L),
        ExUnits.zero,
        0L
      ),
      Left(EbRefusal.TxHashMismatch(0, Mismatch(txHash, hashOf(2))))
    )

    assertEquals(
      LeiosClosureCheck
        .snoc(rebuild(roomy, txHash -> (txSize - 1)), 0, tx, w32(0L), ExUnits.zero, 0L),
      Left(EbRefusal.TxSizeMismatch(0, Mismatch(txSize, txSize - 1)))
    )
    assertEquals(
      LeiosClosureCheck.snoc(ok, 1, tx, w32(0L), ExUnits.zero, 0L),
      Left(EbRefusal.NoSuchReference(1))
    )
  }

  test("the transactions so far within the endorser block's bytes, units and reference scripts") {
    def at(limits: EbLimits, txsSize: Unsigned[W32], refScripts: Long) =
      LeiosClosureCheck.snoc(
        rebuild(limits, txHash -> txSize),
        0,
        tx,
        txsSize,
        ExUnits.zero,
        refScripts
      )
    assertEquals(
      at(roomy.copy(txs = 50L + txSize - 1), w32(50L), 0L),
      Left(EbRefusal.TxsSizeTooBig(Mismatch(50L + txSize, 50L + txSize - 1)))
    )
    assertEquals(
      at(roomy.copy(txs = 50L + txSize), w32(50L), 0L).map(_._1),
      Right(w32(50L + txSize))
    )
    assertEquals(
      at(roomy.copy(refScripts = 9L), w32(0L), 10L),
      Left(EbRefusal.RefScriptsSizeTooBig(Mismatch(10L, 9L)))
    )
    // the units so far count: ten of each before the transaction's own
    val so = ExUnits(10, 10)
    val fewer = ExUnits(so.mem + units.mem - 1, so.steps + units.steps)
    assertEquals(
      LeiosClosureCheck.snoc(
        rebuild(roomy.copy(units = fewer), txHash -> txSize),
        0,
        tx,
        w32(0L),
        so,
        0L
      ),
      Left(EbRefusal.ExUnitsTooBig(Mismatch(so + units, fewer)))
    )
    assertEquals(
      LeiosClosureCheck
        .snoc(
          rebuild(roomy.copy(units = so + units), txHash -> txSize),
          0,
          tx,
          w32(0L),
          so,
          0L
        )
        .map(_._2),
      Right(so + units)
    )
  }

  test("cumulative transaction size wraps modulo 2^32 like EBLEDGERS (ConwayBlockBodyLimits)") {
    val prior = w32(word32 - 5L)
    val wrapped = w32((word32 - 5L + txSize) & word32)
    assert(wrapped.value.toLong < txSize, s"expected wrap across 2^32, got $wrapped")
    assertEquals(
      LeiosClosureCheck
        .snoc(rebuild(roomy.copy(txs = word32), txHash -> txSize), 0, tx, prior, ExUnits.zero, 0L)
        .map(_._1),
      Right(wrapped)
    )
  }
