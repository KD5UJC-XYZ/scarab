// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.consensus.leios.VersionWord16
import xyz.kd5ujc.scarab.ledger.era.Version
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.bls.Certificate
import xyz.kd5ujc.scarab.ledger.{
  HeaderVersionInfo,
  LeiosBlock,
  LeiosHeader,
  LeiosHeaderBody,
  LeiosHeaderFields,
  LedgerDecodeError,
  TestLedger
}
import xyz.kd5ujc.scarab.ledger.era.{
  BothLevels,
  EraTx,
  EraTxBody,
  EraTxError,
  IsPhase2Valid,
  Tx,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraCorpus, DijkstraRecordedTxs, DijkstraTx}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraRecordedTxs.{Form, Recorded}
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{Capacity, DijkstraRead, EbCapacityScale, EbMeasure}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.LeiosTxHash
import xyz.kd5ujc.scarab.storage.LeiosEb

/** The forger's Dijkstra path in the era's types (`Tx TopTx DijkstraEra`, #85) against what the
  * reference writes: the blocks, the endorser blocks, the transactions' bytes in them, the measures
  * and the partitions, byte for byte and value for value.
  *
  * The expected values are the recorded bytes and what the reference's definitions derive from them
  * ([[Expected]]), not the forger's functions: a transaction's block form
  * (`toCBORForBlockInclusion`, cardano-ledger 9df9f98c
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:527-533`) and its size
  * (`toCBORForSizeComputation` and `sizeDijkstraTxF`, `Tx.hs:297-320`) from the parts the recorded
  * bytes hold, its execution units with its sub-transactions' (`getTotalExUnits`, `Tx.hs:417-422`)
  * from the recorded redeemers, its cost in an endorser block (`txEbMeasureDijkstra` and
  * `encodeLeiosEbItemSize`), a partition as the longest prefix whose summed measure fits
  * (`splitAfterTxSize`, ouroboros-consensus 2416493b
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/TxSeq.hs:211-231`), a
  * block body from its transactions' bytes, and an endorser block as `forgeLeiosEb` makes it
  * (`Leios/Types.hs:359-368` at ouroboros-consensus d6856cd1), its body `encodeEndorserBlock` 's
  * encoding. The header body and the block envelope are written by the node's encoders
  * (`LeiosHeaderBody.encode`, `LeiosBlock.encode`), which `LeiosEncodingSuite` checks on every
  * recorded Dijkstra header and block. The recorded block 64,853 and the endorser block it
  * announces are forged again, byte for byte.
  *
  * The transactions are the 1,108 the fixtures record that the reference reads, each selected by
  * its recorded verdict and read as the node reads it ([[DijkstraRecordedTxs]]): the Dijkstra
  * blocks' (the Leios corpus's blocks the build reads, the public testnet's and the devnet's), the
  * 323 of the endorser block of slot 1,455,869 (`fixtures/leios/testnet`), the Leios corpus's
  * transactions alone the build reads, the script-context fixtures' (written by hand, recorded on
  * the testnet's chain, and the context refusals'), the reference's distinct UTXOW and ENTITIES
  * transactions, and the submitted forms (the devnet's and the crossing corpus's), read by the
  * pool's read ([[DijkstraRead.submitted]]).
  */
class DijkstraEraPathSuite extends munit.FunSuite:
  import DijkstraCorpus.hex

  /** The parts of a transaction as recorded bytes hold them: the body, the witnesses and the
    * auxiliary data's bytes, and the flag of a block form (true in a submitted form).
    */
  private final case class Parts(body: Bytes, wits: Bytes, aux: Option[Bytes], valid: Boolean)

  /** The values the reference derives from recorded bytes, by its definitions. */
  private object Expected:
    private def head(major: Int, n: Long): Array[Byte] =
      val m = major << 5
      if n < 24 then Array((m | n.toInt).toByte)
      else if n < 256 then Array((m | 24).toByte, n.toByte)
      else if n < 65536 then Array((m | 25).toByte, (n >> 8).toByte, n.toByte)
      else Array((m | 26).toByte, (n >> 24).toByte, (n >> 16).toByte, (n >> 8).toByte, n.toByte)

    private val nullByte = Bytes.fromArray(Array(0xf6.toByte))

    private def flag(valid: Boolean): Bytes =
      Bytes.fromArray(Array((if valid then 0xf5 else 0xf4).toByte))

    /** The parts of a block form `[body, witnesses, auxiliary data / null, is_valid]`, a mempool
      * form `[body, witnesses, auxiliary data / null]` or a legacy submission `[body, witnesses,
      * true, auxiliary data / null]` (`decodeDijkstraTopTx`, `Tx.hs:147-169`, cardano-ledger
      * 9df9f98c).
      */
    def parts(raw: Bytes, inBlock: Boolean): Parts =
      def aux(n: Node) = Option.when(n.original != nullByte)(n.original)
      def bool(n: Node) = n.value match
        case Value.Bool(b) => b
        case other         => fail(s"not a flag: $other")
      Cbor.decode(raw).fold(e => fail(e.toString), identity).value match
        case Value.Arr(Vector(b, w, a, v)) if inBlock =>
          Parts(b.original, w.original, aux(a), bool(v))
        case Value.Arr(Vector(b, w, a)) if !inBlock => Parts(b.original, w.original, aux(a), true)
        case Value.Arr(Vector(b, w, v, a)) if !inBlock && bool(v) =>
          Parts(b.original, w.original, aux(a), true)
        case other => fail(s"not a transaction's form: $other")

    /** `toCBORForBlockInclusion` (`Tx.hs:527-533`, cardano-ledger 9df9f98c) with the flag `valid`.
      */
    def blockForm(p: Parts, valid: Boolean): Bytes =
      Bytes.fromArray(Array(0x84.toByte)) ++ p.body ++ p.wits ++ p.aux.getOrElse(nullByte) ++
        flag(valid)

    /** `toCBORForMempoolSubmission` and `toCBORForSizeComputation` (`Tx.hs:297-305, 500-515`,
      * cardano-ledger 9df9f98c): `[body, witnesses, auxiliary data / null]`, the flag omitted.
      */
    def mempoolForm(p: Parts): Bytes =
      Bytes.fromArray(Array(0x83.toByte)) ++ p.body ++ p.wits ++ p.aux.getOrElse(nullByte)

    /** The legacy submission `[body, witnesses, flag, auxiliary data / null]` (`Tx.hs:147-169`,
      * cardano-ledger 9df9f98c).
      */
    def legacy(p: Parts, valid: Boolean): Bytes =
      Bytes.fromArray(Array(0x84.toByte)) ++ p.body ++ p.wits ++ flag(valid) ++
        p.aux.getOrElse(nullByte)

    /** The pool's measure of a transaction: `sizeDijkstraTxF` (`Tx.hs:310-319`, cardano-ledger
      * 9df9f98c, the length of [[mempoolForm]]) plus `Capacity.PerTxOverhead`, `getTotalExUnits`
      * and the reference scripts' bytes.
      */
    def measure(p: Parts, units: ExUnits, refScriptBytes: Long): TxMeasure =
      TxMeasure(
        mempoolForm(p).size.toLong + Capacity.PerTxOverhead,
        units.mem,
        units.steps,
        refScriptBytes
      )

    /** A block body, `[transactions, Leios certificate / null, Peras certificate / null]`, the
      * transactions' list definite up to 23 items and indefinite past them, as the recorded block
      * 64,853 holds its 40.
      */
    def body(txs: Vector[Bytes], cert: Option[Certificate]): Bytes =
      val items = txs.map(_.toArray)
      val seq =
        if items.sizeIs <= 23 then head(4, items.size.toLong) +: items
        else (Array(0x9f.toByte) +: items) :+ Array(0xff.toByte)
      Bytes.wrap(
        (Vector(head(4, 3)) ++ seq ++ Vector(
          cert.fold(Array(0xf6.toByte))(_.encode.toArray),
          Array(0xf6.toByte)
        )).flatten.toArray
      )

    /** A ranking block's body: no transactions when it certifies. */
    def rankingBody(txs: Vector[Bytes], cert: Option[Certificate]): Bytes =
      body(cert.fold(txs)(_ => Vector.empty), cert)

    /** `cborIntBytesSize` (`Leios/Types.hs:283-288` at ouroboros-consensus 2416493b). */
    private def intSize(n: Long): Long =
      if n < 24 then 1 else if n < 0x100 then 2 else if n < 0x10000 then 3 else 5

    /** A transaction's cost in an endorser block (`txEbMeasureDijkstra`, `Mempool.hs:845-855` at
      * ouroboros-consensus 2416493b): its pool measure, and for its reference
      * `encodeLeiosEbItemSize` of the measure's bytes, a 32-byte hash under its head and the size
      * (`Leios/Types.hs:229-233` at 2416493b).
      */
    def ebMeasure(m: TxMeasure): EbMeasure = EbMeasure(m, 2 + 32 + intSize(m.bytes))

    /** W49 `endorserBlockFromTxBytes` (ouroboros-consensus d6856cd1) builds an ordered map. Each
      * key takes its first position and size, while the closure keeps every input.
      */
    def ebBody(txs: Vector[Bytes]): Bytes =
      val entries = txs.map(tx => Blake2b.hash256.hash(tx) -> tx.size.toLong).distinctBy(_._1)
      Bytes.wrap(
        (head(5, entries.size.toLong) +: entries.flatMap { (hash, size) =>
          Vector(head(2, 32), hash.toArray, head(0, size))
        }).flatten.toArray
      )

    /** `forgeLeiosEb` (`Leios/Types.hs:359-368` at ouroboros-consensus d6856cd1): the slot and the
      * hash of the body's encoding (`endorserBlockHash`, Blake2b-256), the body's encoding, and the
      * closure of the block forms by hash.
      */
    def forge(slot: BigInt, txs: Vector[Bytes]): (BigInt, Bytes, Bytes, Vector[(Bytes, Bytes)]) =
      val body = ebBody(txs)
      (slot, Blake2b.hash256.hash(body), body, txs.map(tx => Blake2b.hash256.hash(tx) -> tx))

    private def fits(m: TxMeasure, limit: TxMeasure): Boolean =
      m.bytes <= limit.bytes && m.exUnitsMemory <= limit.exUnitsMemory &&
        m.exUnitsSteps <= limit.exUnitsSteps && m.refScriptsBytes <= limit.refScriptsBytes

    /** `splitAfterTxSize` (`TxSeq.hs:211-231` at ouroboros-consensus 2416493b): how many of the
      * first measures fit `limit` together, every component of their sum at most the limit's.
      */
    def cut(measures: Vector[TxMeasure], limit: TxMeasure): Int =
      measures.scanLeft(TxMeasure.zero)(_ + _).drop(1).takeWhile(fits(_, limit)).size

    /** The same for an endorser block, `DijkstraEbMeasure`'s order pointwise. */
    def ebCut(measures: Vector[EbMeasure], limit: EbMeasure): Int =
      measures
        .scanLeft(EbMeasure.zero)(_ + _)
        .drop(1)
        .takeWhile(m => fits(m.closure, limit.closure) && m.references <= limit.references)
        .size

  /** A transaction the node read, with the parts of the recorded bytes it was read from. */
  private final case class Item(recorded: Recorded):
    def name: String = recorded.name
    def era: Tx[TxLevel.Top, Dijkstra] = recorded.tx
    val parts: Parts = Expected.parts(recorded.raw, recorded.form == Form.InBlock)
    def blockForm: Bytes = Expected.blockForm(parts, parts.valid)

    /** The execution units of its redeemers and its sub-transactions', from the recorded bytes
      * (`getTotalExUnits`, `Tx.hs:417-422`, cardano-ledger 9df9f98c).
      */
    lazy val units: ExUnits =
      val (mem, steps) = DijkstraRecordedTxs
        .levels(recorded)
        .map(_.units)
        .foldLeft((BigInt(0), BigInt(0)))((a, b) => (a._1 + b._1, a._2 + b._2))
      ExUnits(mem, steps)

  private val testnet = Path.of("fixtures", "leios", "testnet")

  private lazy val announcingRaw: Bytes =
    DijkstraCorpus.testnetBlocks
      .collectFirst { case ("announcing-with-txs", raw) => raw }
      .getOrElse(fail("no block 64,853"))

  private lazy val announcing: LeiosBlock =
    LeiosBlock.decode(announcingRaw).fold(e => fail(e.message), identity)

  /** The endorser block block 64,853 announces, as recorded: its point, body and closure. */
  private lazy val ebRows: Vector[Vector[String]] =
    new String(
      new GZIPInputStream(
        new ByteArrayInputStream(Files.readAllBytes(testnet.resolve("eb-1455869.tsv.gz")))
      ).readAllBytes(),
      StandardCharsets.US_ASCII
    ).linesIterator.map(_.split('\t').toVector).toVector

  /** The closure, in its order. */
  private lazy val closureBytes: Vector[Bytes] =
    ebRows.collect { case Vector("tx", _, t) => hex(t) }

  private lazy val closure: Vector[Item] =
    closureBytes.zipWithIndex.map((raw, i) =>
      Item(DijkstraRecordedTxs.inBlock(s"closure $i", raw, None))
    )

  /** Block 64,853's 40 transactions, then the 323 of the endorser block it announces. */
  private lazy val recorded: Vector[Item] =
    DijkstraRecordedTxs.ofBlock("block 64,853", announcingRaw).map(Item(_)) ++ closure

  /** Every Dijkstra transaction the repository records that the reference reads, each selected by
    * its recorded verdict ([[DijkstraRecordedTxs]]): the Dijkstra blocks' (the Leios corpus's
    * blocks the build reads, the public testnet's and the devnet's), the closure of the endorser
    * block of slot 1,455,869, the Leios corpus's transactions the build reads, the script-context
    * fixtures' (written by hand, the chain's and the context refusals), the reference's distinct
    * UTXOW and ENTITIES transactions, and the submitted forms.
    */
  private lazy val corpus: Vector[Item] =
    val rules = DijkstraRecordedTxs.rulesTxs
    (DijkstraRecordedTxs.leiosBlockTxs ++ DijkstraRecordedTxs.testnetBlockTxs ++
      DijkstraRecordedTxs.devnetBlockTxs).map(Item(_)) ++ closure ++
      (DijkstraRecordedTxs.leiosTxs ++ DijkstraRecordedTxs.contextTxs ++
        rules.collect { case ("utxow", r) => r }.distinctBy(_.raw) ++
        rules.collect { case ("entities", r) => r }.distinctBy(_.raw) ++
        DijkstraRecordedTxs.submittedTxs).map(Item(_))

  /** The submitted forms. */
  private lazy val forms: Vector[Item] = corpus.filter(_.recorded.form == Form.Submitted)

  private val unbounded =
    TxMeasure(Long.MaxValue, BigInt(Long.MaxValue), BigInt(Long.MaxValue), Long.MaxValue)

  /** The endorser-block parameters of the testnet's state at slot 2,168,639. */
  private lazy val ebCapacity: EbMeasure =
    Capacity
      .endorserBlockCapacity(
        TestLedger
          .params(12)
          .copy(
            maxEndorserBlockTxsSize = BigInt(2000000),
            maxEndorserBlockExUnits = ExUnits(BigInt(2160000000L), BigInt(600000000000L)),
            maxRefScriptSizePerEndorserBlock = BigInt(12000000),
            maxEndorserBlockReferencesSize = BigInt(308000)
          )
      )

  private lazy val certificate: Certificate =
    DijkstraCorpus.testnetBlocks
      .collectFirst { case ("certifying", raw) => raw }
      .flatMap(raw => LeiosBlock.decode(raw).toOption)
      .flatMap(_.leiosCertificate)
      .map(_.certificate)
      .getOrElse(fail("no certifying block"))

  test("the corpus holds the transactions the comparison is claimed for") {
    assertEquals(recorded.size, 363)
    // the Dijkstra blocks' 104 (the Leios corpus's 63, the testnet's 40, the devnet's one), the
    // closure's 323, the Leios corpus's 273 alone, the script-context fixtures' 233 (11 written by
    // hand, the chain's 200, the context refusals' 22), the reference's 12 distinct UTXOW and 13
    // ENTITIES transactions, and the 150 submitted; less three historical ledger verdicts, the four
    // historical compressed-key registrations, the ten chunked transactions and two chunked blocks
    // refused at rc-2026w51 (8261c3ff), and the submitted one the build's new pin refuses
    // (`xyz.kd5ujc.scarab.ledger.LeiosPinChanges`)
    assertEquals(corpus.size, (104 - 2) + 323 + (273 - 3 - 4 - 10) + 233 + 12 + 13 + (150 - 1))
    assertEquals(forms.size, 150 - 1)
    assert(corpus.exists(_.parts.aux.isDefined))
    assert(corpus.exists(_.parts.aux.isEmpty))
    assert(
      corpus.exists(i =>
        EraTxBody.dijkstra
          .subTransactions(EraTx.dijkstra.body[TxLevel.Top](i.era)(using BothLevels.Top))
          .toVector
          .nonEmpty
      )
    )
    assert(corpus.exists(_.units != ExUnits.zero))
    // more than 23 transactions in a block, written indefinite
    assert(recorded.size > 23)
  }

  test("each transaction's block form, flag, id, measure and Leios key are the reference's") {
    corpus.foreach { item =>
      val (name, parts, era) = (item.name, item.parts, item.era)
      assertEquals(era.id, Blake2b.hash256.hash(parts.body), name)
      // the bytes a block and an endorser block hold, `Entry.leiosTx` 's bytes and key
      val bytes = DijkstraTx.forBlockInclusion(era)
      assertEquals(bytes, item.blockForm, name)
      assertEquals(
        LeiosEb.hashTx(bytes),
        LeiosTxHash.fromBytes(Blake2b.hash256.hash(item.blockForm))
      )
      // either flag, the refused script's one of which no recorded transaction carries
      IsPhase2Valid.values.foreach(v =>
        assertEquals(
          DijkstraTx.forBlockInclusion(DijkstraTx.withIsValid(era, v)),
          Expected.blockForm(parts, v == IsPhase2Valid.Phase2Valid),
          s"$name $v"
        )
      )
      Vector(0L, 7L, 1048576L).foreach(r =>
        assertEquals(
          Capacity.dijkstraMeasure(era, r),
          Expected.measure(parts, item.units, r),
          s"$name $r"
        )
      )
      // a submitted transaction as the pool reads it: it relays the mempool form
      if item.recorded.form == Form.Submitted then
        DijkstraRead.submitted(item.recorded.raw) match
          case Right(read) =>
            assertEquals(read.raw, Expected.mempoolForm(parts), name)
            assertEquals(read.size, Expected.mempoolForm(parts).size.toLong, name)
          case Left(e) => fail(s"$name: $e")
      // the mempool form, as the pool relays and lists a block's transaction once submitted
      if parts.valid then
        val form = Expected.mempoolForm(parts)
        DijkstraRead.submitted(form) match
          case Right(read) =>
            assertEquals(read.raw, form, name)
            assertEquals(read.id, era.id, name)
          case Left(e) => fail(s"$name: $e")
    }
  }

  test(
    "a legacy submission with the flag true is relayed in the mempool form; with false refused"
  ) {
    // `decodeDijkstraTopTx` (`Tx.hs:147-169`, cardano-ledger 9df9f98c): `[body, witnesses, true,
    // auxiliary data / null]` is read as the transaction with its flag valid, which the pool relays
    // as `[body, witnesses, auxiliary data / null]`; `false` is refused
    val checked = forms.map { item =>
      val (name, parts) = (item.name, item.parts)
      val read = DijkstraRead.submitted(item.recorded.raw).fold(e => fail(s"$name: $e"), identity)
      val form = Expected.mempoolForm(parts)
      DijkstraRead.submitted(Expected.legacy(parts, valid = true)) match
        case Right(legacy) =>
          assertEquals(legacy.raw, form, name)
          assertEquals(legacy.id, read.id, name)
          assertEquals(legacy.isValid, IsPhase2Valid.Phase2Valid, name)
          assertEquals(DijkstraTx.forBlockInclusion(legacy.tx), Expected.blockForm(parts, true))
        case Left(e) => fail(s"$name: the legacy form refused: $e")
      DijkstraRead.submitted(Expected.legacy(parts, valid = false)) match
        case Left(EraTxError.Decode(LedgerDecodeError.InvalidFlagSubmitted)) => ()
        case other => fail(s"$name: the flag false not refused as the reference refuses it: $other")
      parts.aux.isDefined
    }
    // every submitted form the repository holds but the one the build's new pin refuses, four of
    // them with auxiliary data
    assertEquals((checked.size, checked.count(identity)), (150 - 1, 4))
  }

  /** The snapshot of `items` as the era's forger holds it, each measured with `refScriptBytes`. */
  private def snapshot(items: Vector[Item], refScriptBytes: Long): DijkstraSnapshot =
    DijkstraSnapshot(
      items.map(i => DijkstraHeld(i.era, Capacity.dijkstraMeasure(i.era, refScriptBytes)))
    )

  /** The ranking block of a partition, its header body and the block, and the endorser block it
    * announces, under the header of block 64,853, against the expected: the transactions of the
    * longest prefix that fits each limit, and the bytes the reference writes of their block forms.
    * The result is how many the ranking block and the endorser block take.
    */
  private def sameBlocks(
      items: Vector[Item],
      blockLimit: TxMeasure,
      ebLimit: EbMeasure,
      cert: Option[Certificate],
      what: String,
      refScriptBytes: Long = 0L
  ): (Int, Int) =
    val measures = items.map(i => Expected.measure(i.parts, i.units, refScriptBytes))
    val k = Expected.cut(measures, blockLimit)
    val e = Expected.ebCut(measures.drop(k).map(Expected.ebMeasure), ebLimit)
    val inBlock = items.take(k)
    val inEb = items.slice(k, k + e)
    val split = BlockBuilder.partition(snapshot(items, refScriptBytes), blockLimit, ebLimit)
    // the partition: the same transactions, in order, counting for the same
    assertEquals(split.ranking.transactions.map(_.id), inBlock.map(_.era.id), what)
    assertEquals(split.ranking.used, measures.take(k).foldLeft(TxMeasure.zero)(_ + _), what)
    assertEquals(split.endorsedTransactions.map(_.id), inEb.map(_.era.id), what)
    assertEquals(
      split.endorsedUsed,
      measures.slice(k, k + e).map(Expected.ebMeasure).foldLeft(EbMeasure.zero)(_ + _),
      what
    )
    val slot = announcing.header.slot
    val assembly =
      BlockBuilder.Assembly.dijkstra(
        split.ranking.transactions,
        cert,
        split.endorsing(slot, VersionWord16.toVersionWord16(Version.lit(12)))
      )
    // the endorser block: its point, body, closure and announcement
    val expectedEb = Option.when(inEb.nonEmpty)(Expected.forge(slot, inEb.map(_.blockForm)))
    val announcement = assembly match
      case BlockBuilder.Assembly.InDijkstra(_, eb) =>
        assertEquals(
          eb.map(x =>
            (
              x.forged.point.slot.toBigInt,
              x.forged.point.hash.bytes,
              x.forged.body.encoded,
              x.forged.closure.toVector.map((h, tx) => h.bytes -> tx)
            )
          ),
          expectedEb,
          what
        )
        eb.map(_.forged.announcement)
      case other => fail(s"$what: not a Dijkstra body: $other")
    assertEquals(
      announcement.map(a => (a.hash.bytes, a.size)),
      expectedEb.map((_, hash, body, _) => (hash, body.size.toLong)),
      what
    )
    // the body, the header body and the block
    val expectedBody = Expected.rankingBody(inBlock.map(_.blockForm), cert)
    assertEquals(assembly.size, expectedBody.size.toLong, what)
    assertEquals(assembly.ids, cert.fold(inBlock.map(_.era.id))(_ => Vector.empty), what)
    assertEquals(assembly.endorsedIds, inEb.map(_.era.id), what)
    val h = announcing.header.body
    val pv = (h.leios.versionInfo.highestSupportedMajor, h.leios.versionInfo.softwareTag)
    val headerBody =
      assembly.headerBody(
        h.blockNo,
        h.slot,
        h.prevHash,
        h.issuerVkey,
        h.vrfVkey,
        h.vrf,
        h.opCert,
        pv
      )
    val expectedHeaderBody = LeiosHeaderBody(
      h.blockNo,
      h.slot,
      h.prevHash,
      h.issuerVkey,
      h.vrfVkey,
      h.vrf,
      BigInt(expectedBody.size),
      Blake2b.hash256.hash(expectedBody),
      h.opCert,
      LeiosHeaderFields(HeaderVersionInfo(pv._1, pv._2), cert.isDefined, announcement)
    ).encode
    assertEquals(headerBody, expectedHeaderBody, what)
    val signature = announcing.header.kesSignature
    assertEquals(
      assembly.block(headerBody, signature),
      LeiosBlock.encode(LeiosHeader.signed(expectedHeaderBody, signature), expectedBody),
      what
    )
    (k, e)

  test("block 64,853 and its endorser block are forged again, byte for byte the recorded") {
    val block = TxMeasure(89088L, BigInt(72000000), BigInt(20000000000L), 1048576L)
    // the block takes its 40 transactions and the endorser block the 323 of its closure
    assertEquals(
      sameBlocks(recorded, block, ebCapacity, None, "the testnet's capacities"),
      (40, 323)
    )
    // the recorded bytes: the block's transactions and the closure as the block and the endorser
    // block hold them
    assertEquals(recorded.drop(40).map(_.blockForm), closureBytes)
    // the body the derived encoding writes of them is the one the header commits to
    val body = Expected.body(recorded.take(40).map(_.blockForm), None)
    assertEquals(BigInt(body.size), announcing.header.body.bodySize)
    assertEquals(Blake2b.hash256.hash(body), announcing.header.body.bodyHash)
    val split = BlockBuilder.partition(snapshot(recorded, 0L), block, ebCapacity)
    val assembly =
      BlockBuilder.Assembly.dijkstra(
        split.ranking.transactions,
        None,
        split.endorsing(announcing.header.slot, VersionWord16.toVersionWord16(Version.lit(12)))
      )
    // the endorser block is the one the header announces
    val eb = assembly match
      case BlockBuilder.Assembly.InDijkstra(_, Some(e)) => e.forged
      case other                                        => fail(s"no endorser block: $other")
    assertEquals(Some(eb.announcement), announcing.header.body.leios.announcement)
    assertEquals(eb.closure.map(_._2).toVector, closureBytes)
    // the endorser block the testnet recorded at slot 1,455,869: its point, and its body, which the
    // reference's encoding of the closure writes again
    val point = ebRows.collectFirst { case Vector("point", slot, hash, size) => (slot, hash, size) }
    val recordedBody = ebRows.collectFirst { case Vector("body", b) => hex(b) }
    assertEquals(recordedBody, Some(Expected.ebBody(closureBytes)))
    assertEquals(
      point,
      recordedBody.map(b =>
        (
          announcing.header.slot.toString,
          Blake2b.hash256.hash(b).hex,
          b.size.toString
        )
      )
    )
    assertEquals(eb.body.encoded, Expected.ebBody(closureBytes))
    // the testnet's endorser-block capacity: the closure's three limits, and the references'
    // `maxEndorserBlockReferencesSize` less the widest map head (`leiosReferencesCapacity`,
    // `Leios/Types.hs:263-273` at ouroboros-consensus 2416493b)
    assertEquals(
      ebCapacity,
      EbMeasure(
        TxMeasure(2000000L, BigInt(2160000000L), BigInt(600000000000L), 12000000L),
        308000L - 5L
      )
    )
    val h = announcing.header.body
    val headerBody = assembly.headerBody(
      h.blockNo,
      h.slot,
      h.prevHash,
      h.issuerVkey,
      h.vrfVkey,
      h.vrf,
      h.opCert,
      (h.leios.versionInfo.highestSupportedMajor, h.leios.versionInfo.softwareTag)
    )
    assertEquals(assembly.block(headerBody, announcing.header.kesSignature), announcingRaw)
  }

  test("the partitions and blocks are the reference's at every boundary, certifying or not") {

    /** The limits at each boundary of a prefix of `k`, with the counts the ranking block and the
      * endorser block take at it where the boundary decides them.
      */
    def boundaries(items: Vector[Item]): Vector[(TxMeasure, EbMeasure, Option[(Int, Int)])] =
      val measures = items.map(i => Expected.measure(i.parts, i.units, 0L))
      val ks =
        Vector(0, 1, 2, 23, 24, 40, items.size / 2, items.size).distinct.filter(_ <= items.size)
      ks.flatMap { k =>
        val total = measures.take(k).foldLeft(TxMeasure.zero)(_ + _)
        val rest = measures.drop(k).map(Expected.ebMeasure)
        val n = k.max(1).min(rest.size)
        val ebTotal = rest.take(k.max(1)).foldLeft(EbMeasure.zero)(_ + _)
        // an exact fit takes the k, and the endorser block's the n after them; a byte or a
        // reference's byte less takes one fewer, as every transaction has bytes
        Vector(
          (total, ebCapacity, None),
          (total.copy(bytes = (total.bytes - 1).max(0)), ebCapacity, None),
          (total, ebTotal, Some((k, n))),
          (
            total,
            ebTotal.copy(references = (ebTotal.references - 1).max(0)),
            Some((k, (n - 1).max(0)))
          ),
          (total, EbMeasure.zero, Some((k, 0))),
          (
            total,
            EbCapacityScale
              .of(xyz.kd5ujc.scarab.codec.Rational(1, 10))
              .fold(ebCapacity)(_(ebCapacity)),
            None
          )
        ) ++ Option
          .when(k > 0)((total.copy(bytes = total.bytes - 1), EbMeasure.zero, Some((k - 1, 0))))
          .toVector
      } ++ Vector(
        (unbounded, ebCapacity, Some((items.size, 0))),
        (TxMeasure.zero, ebCapacity, None),
        (TxMeasure.zero, EbMeasure(unbounded, Long.MaxValue), Some((0, items.size)))
      )
    Vector("the recorded" -> recorded, "the corpus" -> corpus).foreach { (label, items) =>
      boundaries(items).zipWithIndex.foreach { case ((block, eb, counts), i) =>
        val taken = sameBlocks(items, block, eb, None, s"$label $i")
        counts.foreach(c => assertEquals(taken, c, s"$label $i"))
        // a certifying block partitions with a zero block limit (`partitionMempool`)
        val certifying = sameBlocks(items, TxMeasure.zero, eb, Some(certificate), s"$label $i cert")
        assertEquals(certifying._1, 0, s"$label $i certifying")
      }
    }
  }

  test("the reference scripts' bytes bind a partition as the other components do") {
    // every transaction counted with 1,000 bytes of reference scripts: a block limit of k times
    // that, every other component unbounded, takes k, and the endorser block's closure the same
    val r = 1000L
    val items = recorded.take(40)
    Vector(0, 1, 7, 23, 40).foreach { k =>
      val limit = unbounded.copy(refScriptsBytes = k * r)
      assertEquals(sameBlocks(items, limit, EbMeasure.zero, None, s"block $k", r), (k, 0))
      val ebLimit = EbMeasure(unbounded.copy(refScriptsBytes = k * r), Long.MaxValue)
      assertEquals(
        sameBlocks(items, TxMeasure.zero, ebLimit, None, s"endorser block $k", r),
        (0, k)
      )
      if k > 0 then
        val tight = unbounded.copy(refScriptsBytes = k * r - 1)
        assertEquals(sameBlocks(items, tight, EbMeasure.zero, None, s"block $k - 1", r), (k - 1, 0))
    }
  }

  test("the minimal block is the reference's") {
    assertEquals(sameBlocks(Vector.empty, unbounded, ebCapacity, None, "empty"), (0, 0))
    assertEquals(
      sameBlocks(Vector.empty, TxMeasure.zero, ebCapacity, Some(certificate), "empty certifying"),
      (0, 0)
    )
    // the 4 bytes of the first block's body (`LeiosEncodingSuite`)
    assertEquals(BlockBuilder.Assembly.minimalDijkstra.size, 4L)
    assertEquals(Expected.rankingBody(Vector.empty, None).hex, "8380f6f6")
  }
