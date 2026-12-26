// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.Unsigned
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.{Block as FlatBlock, LeiosBlock, Nonce}
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxIn
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.*
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  BlockIssuer,
  BlocksMade,
  ChainAccountState,
  Coin,
  Dijkstra,
  EpochNo,
  KeyHash,
  LeiosCommittee,
  LeiosSeat,
  Network,
  StakePool,
  UnitInterval
}
import xyz.kd5ujc.scarab.plutus.{ExUnits, PlutusLanguage, ScarabEvaluator}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Dijkstra's BBODY on the era types (`era.rules.DijkstraBbody`; `Dijkstra/Rules/Bbody.hs`,
  * cardano-ledger 9df9f98c, and its Leios certificate and announcement at 2db03976), with the block
  * and header classes it reads:
  *   - every Dijkstra block of the captures (the public testnet's, ranking and certifying, and the
  *     devnet's) reads into the era's types with the flat block decoder's transactions, size, hash,
  *     certificates and header fields;
  *   - each of BBODY's header checks refuses a crafted block in its branch, in the reference's
  *     order, and admits the block at its boundary;
  *   - the block's execution units and reference scripts against the flat rules' sums on the
  *     chain's recorded transactions, the reference scripts at versions 10 and 12, the limits at
  *     their boundaries, and, as cardano-ledger cf400247 places them (24a556573b, e818d77ecb), a
  *     block past both refused by LEDGERS after its first transaction, LEDGER's failures of it
  *     first, the transactions after it not applied;
  *   - the node's run (`DijkstraBlockRun.bbody`) on the network of its globals with every check;
  *   - no derived `Mirror` for the block's body or header, which only the block decoder makes;
  *   - the block counted for its issuer, and an overlay slot not counted;
  *   - the injections into BBODY on built values against the reference's compositions, the 24 the
  *     reference lists, and none for the constructor the reference calls impossible or a failure
  *     LEDGERS has none for: they do not compile;
  *   - the Leios certificate on crafted blocks (cardano-ledger df9c5805, `BbodySpec` 's cases): the
  *     announcement recorded, replaced and cleared; `LeiosCertBlockHeaderFlagMismatch` either way,
  *     `LeiosCertWithoutEbAnnouncement` and `LeiosCertBlockBodyHasTxs` both recorded,
  *     `LeiosCertEbNotApplied`, LEIOSCERT only on a block nothing refused so far, and LEDGERS last
  *     and only on a block nothing refused (`whenFailureFreeDefault`); LEIOSCERT's failures
  *     embedded and a certificate accepted (`DijkstraLeiosCertSuite` has LEIOSCERT's own cases).
  *
  * The reference's verdicts on whole blocks are `DijkstraRulesOracleSuite` 's (node), on the 15
  * `bbody` cases of `fixtures/reference/dijkstra-rules`, byte for byte through the flat form; the
  * reference's own BBODY cases that run for Dijkstra are `DijkstraBbodyImpSuite` 's.
  *
  * Which UTxO set the reference scripts are measured against, before LEDGERS or after, the sample
  * does not tell apart (every sampled reference script is read through a reference input, which
  * LEDGERS does not spend): `DijkstraBbodyImpSuite` 's crafted case does, and says where the
  * union's bias shows.
  *
  * Incomplete (CNF-2): no recording holds a refusal of the units, the reference scripts or a Peras
  * certificate.
  */
class DijkstraBbodySuite extends FunSuite:
  private given xyz.kd5ujc.scarab.ledger.ByteStrings =
    xyz.kd5ujc.scarab.ledger.dijkstra.V12.byteStrings(
      xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios
    )
  private given BothLevels[TxLevel.Top] = BothLevels.Top
  private val tx = EraTx.dijkstra
  private val bodies = EraTxBody.dijkstra

  private def ok[A](e: Either[?, A]): A = e.fold(v => fail(s"$v"), identity)

  private def flatBlock(raw: Bytes): LeiosBlock = FlatBlock.decodeShelley(raw) match
    case Right(FlatBlock.Dijkstra(b)) => b
    case other                        => fail(s"not a Dijkstra block: $other")

  private lazy val captured: Vector[(String, Bytes, LeiosBlock)] =
    (testnetBlocks ++ devnetBlocks).map((name, raw) => (name, raw, flatBlock(raw)))

  test("every captured Dijkstra block reads into the era's types as the block decoder reads it") {
    assertEquals(captured.size, 13)
    captured.foreach { (name, raw, b) =>
      val block = ok(DijkstraBlock.decode(raw))
      val body = block.blockBody
      val bb = EraBlockBody.dijkstra
      val h = EraBlockHeader.dijkstra
      val l = LeiosEraBlockHeader.dijkstra
      val txs = bb.txSeqBlockBody(body)
      assertEquals(
        txs.map(t => bodies.id[TxLevel.Top](tx.body(t))),
        b.transactions.map(_.body.id),
        name
      )
      assertEquals(
        txs.map(t => IsPhase2Valid.of(true) == tx.isValid(t)),
        b.transactions.map(t => IsPhase2Valid.of(true) == DijkstraTx.isValid(t)),
        name
      )
      assertEquals(
        bb.blockBodySize(EraPParams.dijkstra.ppProtocolVersionL.get(testnetPParams), body),
        b.bodySize,
        name
      )
      assertEquals(bb.hashBlockBody(body).bytes, b.bodyHash, name)
      assertEquals(bb.leiosCertBlockBody(body), b.leiosCertificate, name)
      assertEquals(bb.perasCertBlockBody(body), b.perasCertificate.map(PerasCert(_)), name)
      assertEquals(h.slotNoBlockHeader(block).toBigInt, b.header.slot, name)
      assertEquals(BigInt(h.blockBodySizeBlockHeader(block)), b.header.bodySize, name)
      assertEquals(h.blockBodyHashBlockHeader(block).bytes, b.header.bodyHash, name)
      assertEquals(
        h.blockIssuerBlockHeader(block).bytes,
        Blake2b.hash224.hash(b.header.issuerVkey),
        name
      )
      val info = l.versionInfoBlockHeader(block)
      assertEquals(
        (info.bhviHighestSupportedMajorVersion.value, info.bhviSelfReportedSoftwareTag.value),
        (b.header.leios.versionInfo.highestSupportedMajor, b.header.leios.versionInfo.softwareTag),
        name
      )
      assertEquals(l.prevNonceBlockHeader(block), Nonce.Neutral, name)
      // each block's body and header agree, as the chain's ledger accepted them
      val protVer = EraPParams.dijkstra.ppProtocolVersionL.get(testnetPParams)
      assert(ShelleyBbody.validateBlockBodySize(block, protVer).isValid, name)
      assert(ShelleyBbody.validateBlockBodyHash(block).isValid, name)
    }
    // the captures hold a certifying block, blocks with transactions, and blocks with neither
    assert(captured.exists(_._3.leiosCertificate.isDefined))
    assert(captured.exists(_._3.transactions.nonEmpty))
  }

  // ---- BBODY on crafted blocks ----------------------------------------------------------------------

  private val globals: Globals =
    flat.TestLedger.globals
      .copy(ledger = flat.TestLedger.globals.ledger.copy(referenceBuild = ReferenceBuild.Leios))

  private lazy val history: flat.Horizon =
    val params = flat.Horizon.Params(100, 1000, 30, 30)
    flat.Horizon
      .History(
        xyz.kd5ujc.scarab.protocol.StateLayout.Leios,
        Vector.empty,
        flat.Horizon.Edge(0, 0, 0),
        params,
        Some(params)
      )
      .at(flat.Horizon.Transition.Unknown(Some(BigInt(0))))

  private val context =
    DijkstraUtxoContext(
      Network.Testnet,
      xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      history,
      flat.TxEnv.Validation.All
    )

  private lazy val empty: ShelleyBbodyState[Dijkstra] =
    ShelleyBbodyState[Dijkstra](
      xyz.kd5ujc.scarab.ledger.state.Build.dijkstra(EpochNo.fromUnsigned(0L), testnetStored).es.ls,
      BlocksMade.empty
    )

  /** The devnet's first Dijkstra block, which has no transaction: its bytes. */
  private lazy val plain: Bytes =
    devnetBlocks.map(_._2).find(raw => flatBlock(raw).transactions.isEmpty).getOrElse(fail("none"))

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  /** A definite array of the items encoded as `parts`. */
  private def array(parts: Vector[Bytes]): Bytes =
    val n = parts.size
    val head =
      if n < 24 then Bytes.fromArray(Array((0x80 + n).toByte))
      else if n < 256 then Bytes.fromArray(Array(0x98.toByte, n.toByte))
      else Bytes.fromArray(Array(0x99.toByte, (n >> 8).toByte, n.toByte))
    parts.foldLeft(head)(_ ++ _)

  private def encoded(v: Value): Bytes = ok(Cbor.encode(v))

  /** The block `raw`, `[8, [[header body, signature], body]]`, with its body's three parts and its
    * header body's fields as `body` and `header` make them from theirs, every other item the bytes
    * it was read as: a block whose body commits to what it holds, as its decoder reads it.
    */
  private def crafted(raw: Bytes)(
      body: Vector[Bytes] => Vector[Bytes],
      header: (Vector[Bytes], Bytes) => Vector[Bytes] = (fields, _) => fields
  ): Bytes =
    val outer = items(node(raw))
    val inner = items(outer(1))
    val signed = items(inner(0))
    val newBody = array(body(items(inner(1)).map(_.original)))
    val newHeader = array(
      Vector(array(header(items(signed(0)).map(_.original), newBody)), signed(1).original)
    )
    array(Vector(outer(0).original, array(Vector(newHeader, newBody))))

  /** A header body's fields with the body size and hash (fields 6 and 7) of `body`. */
  private def committing(fields: Vector[Bytes], body: Bytes): Vector[Bytes] =
    fields
      .updated(6, encoded(Value.UInt(BigInt(body.size))))
      .updated(7, encoded(Value.ByteString(Blake2b.hash256.hash(body))))

  private def run(
      raw: Bytes,
      pp: PParams[Dijkstra],
      state: ShelleyBbodyState[Dijkstra] = empty,
      judged: DijkstraUtxoContext = context
  ) =
    DijkstraBbodyRun.bbody(
      globals,
      DijkstraBbodyEnv.of(pp, ChainAccountState(Coin(0), Coin(0)), Right(LeiosCommittee.empty)),
      ok(DijkstraBlock.decode(raw)),
      judged,
      state,
      EraGovRun.dijkstraEmpty,
      ScarabEvaluator.default,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    )

  private def refused(raw: Bytes, pp: PParams[Dijkstra] = testnetPParams) =
    run(raw, pp) match
      case Right(Left(fs)) => fs.toChain.toVector
      case other           => fail(s"not refused: $other")

  private def admitted(raw: Bytes, pp: PParams[Dijkstra] = testnetPParams) =
    run(raw, pp) match
      case Right(Right(after)) => after
      case other               => fail(s"not admitted: $other")

  private def withMajor(major: Int): PParams[Dijkstra] =
    EraPParams.dijkstra.ppProtocolVersionL
      .modify(v => v.copy(pvMajor = Version.mkVersion(major).getOrElse(fail(s"$major"))))(
        testnetPParams
      )

  private def hash(byte: Int) =
    xyz.kd5ujc.scarab.ledger.state.Hash32
      .fromBytes(Bytes.fromArray(Array.fill(32)(byte.toByte)))
      .fold(e => fail(e.toString), identity)

  test(
    "only the block decoder makes an era body, so its contents are those its size and hash commit to"
  ) {
    // the control: a block's bytes make one
    assertEquals(compileErrors("DijkstraBlock.decode(plain)"), "")
    // a copied block does not, in this package either: the evidence only the decoder makes is
    // missing, and cannot be made here
    assert(compileErrors("DijkstraBlockBody.ofDecoded(flatBlock(plain))").nonEmpty)
    assert(compileErrors("new DijkstraBlock.Decoded()").nonEmpty)
  }

  test("BBODY admits a block whose body is its header's, counted once for its issuer") {
    // the crafting itself: the block with its own parts again is the same bytes
    assertEquals(crafted(plain)(identity), plain)
    val (after, _, events) = admitted(plain)
    val issuer = KeyHash
      .fromBytes[BlockIssuer](Blake2b.hash224.hash(flatBlock(plain).header.issuerVkey))
      .fold(e => fail(e.toString), identity)
    assertEquals(
      after.blocksMade.blocks.toVector.map((k, n) => (k.bytes, n.bits)),
      Vector((issuer.bytes, 1L))
    )
    assertEquals(after.ls, empty.ls)
    // LEDGERS over no transaction tells nothing
    assertEquals(events.toVector, Vector.empty)
  }

  test("BBODY refuses each check's crafted block in the reference's order, all of them recorded") {
    val original = flatBlock(plain)
    val declaredSize = original.header.bodySize + 1
    val other = crafted(plain)(
      identity,
      (fields, _) =>
        fields
          .updated(6, encoded(Value.UInt(declaredSize)))
          .updated(7, encoded(Value.ByteString(hash(9).bytes)))
    )
    // the size is checked before the hash; the judgment reports what each predicate recorded in
    // the order the reference's `applySTS` returns it, at rc-2026w48 the order they are emitted
    // (cardano-ledger 4aa786fdf, dd6e99648; `DijkstraRulesOracleSuite` 's
    // `bbody/other-body-size-and-hash` is rc-2026w47's, the reverse, until it is recorded again)
    assertEquals(
      refused(other, testnetPParams),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](
          Mismatch(original.bodySize, declaredSize.toLong)
        ),
        DijkstraBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](
          Mismatch(ok(xyz.kd5ujc.scarab.ledger.state.Hash32.fromBytes(original.bodyHash)), hash(9))
        )
      )
    )
    // the header's highest major below the parameters' is refused, equal to it admitted
    val highest = original.header.leios.versionInfo.highestSupportedMajor.toInt
    assertEquals(
      refused(plain, withMajor(highest + 1)),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.HeaderProtVerTooLow[Dijkstra](
          Mismatch(Unsigned.wrapping[W32](highest), Unsigned.wrapping[W32](highest + 1))
        )
      )
    )
    admitted(plain, withMajor(highest))
    // a highest major with its high bit set is a word past every major, not a negative number
    val highBit = crafted(plain)(
      identity,
      (fields, _) =>
        fields.updated(
          9,
          array(Vector(encoded(Value.UInt(BigInt(0xffffffffL))), encoded(Value.UInt(0))))
        )
    )
    admitted(highBit, withMajor(13))
    // a Peras certificate is refused whatever it is, with the header's previous nonce, the neutral
    // one; the header commits to the body that holds it
    val cert = Bytes.fromArray(Array.fill(4)(1))
    val peras = crafted(plain)(_.updated(2, encoded(Value.ByteString(cert))), committing)
    assertEquals(
      refused(peras),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.PerasCertValidationFailed[Dijkstra](PerasCert(cert), Nonce.Neutral)
      )
    )
    assertEquals(DijkstraBbody.validatePerasCert(Nonce.Neutral, PerasCert(cert)), false)
  }

  // ---- the block's units and reference scripts ------------------------------------------------------

  /** A chain transaction as recorded and in the era's types, with the outputs it spends. */
  private final case class Recorded(
      block: BigInt,
      index: Int,
      raw: Bytes,
      era: DijkstraTx[TxLevel.Top],
      utxo: UTxO[Dijkstra]
  )

  private lazy val recorded: Vector[Recorded] = chainContextCases.map { c =>
    val raw = hex(str(c, "bytes"))
    val utxo = c.hcursor
      .get[Vector[(String, String)]]("utxo")
      .fold(e => fail(e.message), identity)
      .map((i, o) =>
        txIn(ok(DijkstraTxIn.decode(node(hex(i))))) -> ok(DijkstraTxOut.decode(node(hex(o))))
      )
    Recorded(
      c.hcursor.get[BigInt]("block").fold(e => fail(e.message), identity),
      c.hcursor.get[Int]("index").fold(e => fail(e.message), identity),
      raw,
      ok(DijkstraTx.inBlock(node(raw))),
      UTxO[Dijkstra](utxo.toMap)
    )
  }

  /** The chain's transactions of each block the sample holds, in their order there. */
  private lazy val byBlock: Vector[Vector[Recorded]] =
    recorded.groupBy(_.block).toVector.sortBy(_._1).map(_._2.sortBy(_.index))

  test("the block's units are the sum of every redeemer's, and the limit is point-wise") {
    val txs = recorded.map(_.era)
    val units = txs.foldLeft(ExUnits.zero)((a, t) => a + tx.getTotalExUnits[TxLevel.Top](t))
    // every redeemer's units of each transaction and of its sub-transactions
    def own(w: DijkstraTxWits) =
      w.redeemers.entries.values.foldLeft(ExUnits.zero)((a, r) => a + r._2)
    assertEquals(
      units,
      txs.foldLeft(ExUnits.zero)((a, t) =>
        EraTxBody.dijkstra
          .subTransactions(t.body)
          .toVector
          .foldLeft(a + own(t.wits))((b, s) => b + own(s.wits))
      )
    )
    assert(units.mem > 0 && units.steps > 0, s"$units")
    assert(AlonzoBbody.validateExUnits[Dijkstra](txs, units).isValid)
    // point-wise: either component past its limit refuses
    Vector(ExUnits(units.mem, units.steps - 1), ExUnits(units.mem - 1, units.steps)).foreach {
      fewer =>
        assertEquals(
          AlonzoBbody
            .validateExUnits[Dijkstra](txs, fewer)
            .fold(_.toChain.toVector, _ => Vector.empty),
          Vector(new AlonzoBbodyPredFailure.TooManyExUnits[Dijkstra](Mismatch(units, fewer)))
        )
    }
  }

  test(
    "the block's reference scripts are the flat rules' at versions 10 and 12, and the limit inclusive"
  ) {
    // the block's UTxO set as recorded, and without the outputs its own transactions create, which
    // only from version 11 a later transaction of the block reads (`txouts`, `collOuts`)
    def recordedUtxo(rs: Vector[Recorded]) = UTxO[Dijkstra](rs.flatMap(_.utxo.unUTxO).toMap)
    def withoutOwn(rs: Vector[Recorded]) =
      val own =
        rs.flatMap(r => UTxOs.txouts[Dijkstra, TxLevel.Top](tx.body(r.era)).unUTxO.keys).toSet
      UTxO[Dijkstra](recordedUtxo(rs).unUTxO.filterNot((in, _) => own.contains(in)))
    def sized(major: Int, rs: Vector[Recorded], utxo: UTxO[Dijkstra]): Long =
      val era = ConwayBbody.totalRefScriptSizeInBlock[Dijkstra](
        EraPParams.dijkstra.ppProtocolVersionL.get(withMajor(major)),
        rs.map(_.era),
        utxo
      )
      era
    val sizes = for
      major <- Vector(10, 12)
      rs <- byBlock
      utxo <- Vector(recordedUtxo(rs), withoutOwn(rs))
    yield sized(major, rs, utxo)
    // as the flat rules sized them when the two were compared (#85): at version 10, then 12, each
    // block with its UTxO set as recorded and without its own outputs
    assertEquals(
      sizes,
      Vector[Long](15668, 15668, 2122, 2122, 8905, 8905, 25567, 25567, 0, 0, 0, 0, 0, 0, 2122, 2122,
        8905, 8905, 25567, 25567, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 3786, 3786, 6, 6, 2177, 2177, 2196, 2196, 0, 0, 1893, 1893, 6, 6, 2198, 2198, 0, 0,
        0, 0, 0, 0, 0, 0, 119, 119, 119, 119, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 4087, 4087, 4087, 4087, 0, 0, 0, 0, 0, 0, 14, 14, 0, 0, 0, 0, 0, 0, 6, 6,
        0, 0, 0, 0, 6, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1893, 1893, 2196,
        2196, 2135, 2135, 0, 0, 0, 0, 1899, 1899, 2198, 2198, 0, 0, 119, 119, 119, 119, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1893, 1893, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 12, 12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 1893, 1893, 0, 0, 1899, 1899, 0, 0, 119, 119, 119, 119, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 14, 14, 0, 0, 0, 0, 57, 57,
        0, 0, 26734, 26734, 26734, 26734) ++
        Vector[Long](15668, 15668, 2122, 2122, 8905, 8905, 25567, 25567, 0, 0, 0, 0, 0, 0, 2122,
          2122, 8905, 8905, 25567, 25567, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0, 3786, 3786, 6, 6, 2177, 2177, 2196, 2196, 0, 0, 1893, 1893, 6, 6,
          2198, 2198, 0, 0, 0, 0, 0, 0, 0, 0, 119, 119, 119, 119, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4087, 4087, 4087, 4087, 0, 0, 0, 0, 0, 0, 14, 14,
          0, 0, 0, 0, 0, 0, 6, 6, 0, 0, 0, 0, 6, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 1893, 1893, 2196, 2196, 2135, 2135, 0, 0, 0, 0, 1899, 1899, 2198, 2198, 0, 0,
          119, 119, 119, 119, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1893, 1893, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 12, 12, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1893, 1893, 0, 0, 1899,
          1899, 0, 0, 119, 119, 119, 119, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 14, 14, 0, 0, 0, 0, 57, 57, 0, 0, 26734, 26734, 26734, 26734)
    )
    assert(sizes.exists(_ > 0), "no reference script in the sample")
    // two sampled transactions spend an output an earlier sampled one of their block creates (in
    // block 59,559 and in block 59,563), but neither output has a reference script: so the two
    // versions agree on every block even without those outputs: the accumulation from version 11
    // is not told apart here, but by the reference's cases (`DijkstraBbodyImpSuite`)
    assert(byBlock.forall(rs => sized(10, rs, withoutOwn(rs)) == sized(12, rs, withoutOwn(rs))))
    // the limit admits a block at it and refuses one past it
    val rs = byBlock.maxBy(rs =>
      ConwayBbody.totalRefScriptSizeInBlock[Dijkstra](
        EraPParams.dijkstra.ppProtocolVersionL.get(testnetPParams),
        rs.map(_.era),
        UTxO[Dijkstra](rs.flatMap(_.utxo.unUTxO).toMap)
      )
    )
    val utxo = UTxO[Dijkstra](rs.flatMap(_.utxo.unUTxO).toMap)
    val total = ConwayBbody.totalRefScriptSizeInBlock[Dijkstra](
      EraPParams.dijkstra.ppProtocolVersionL.get(testnetPParams),
      rs.map(_.era),
      utxo
    )
    def limited(limit: Long): PParams[Dijkstra] =
      val stored = testnetStored.copy(maxRefScriptSizePerBlock = BigInt(limit))
      era(stored)
    assert(
      ConwayBbody
        .validateBodyRefScriptsSizeTooBig[Dijkstra](limited(total), rs.map(_.era), utxo)
        .isValid
    )
    assertEquals(
      ConwayBbody
        .validateBodyRefScriptsSizeTooBig[Dijkstra](limited(total - 1), rs.map(_.era), utxo)
        .fold(_.toChain.toVector, _ => Vector.empty),
      Vector(
        new ConwayBbodyPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](Mismatch(total, total - 1))
      )
    )
  }

  test(
    "LEDGERS checks the block's units and reference scripts after each transaction, and stops at the first failing one"
  ) {
    // the sampled block of several transactions with the most reference-script bytes, its
    // transactions in a block of the devnet's header, on a state holding the outputs they spend;
    // the checks that skip the signal's static checks, so no script is evaluated
    val pv = EraPParams.dijkstra.ppProtocolVersionL.get(testnetPParams)
    def refBytes(rs: Vector[Recorded]): Long =
      ConwayBbody.totalRefScriptSizeInBlock[Dijkstra](
        pv,
        rs.map(_.era),
        UTxO[Dijkstra](rs.flatMap(_.utxo.unUTxO).toMap)
      )
    val sampled = byBlock.filter(_.sizeIs > 1).maxBy(refBytes)
    val utxo = UTxO[Dijkstra](sampled.flatMap(_.utxo.unUTxO).toMap)
    // its transaction with the most reference-script bytes first, as LEDGER measures them
    // (`batchNonDistinctRefScriptsSize`, `dsattRefScriptsSize`, `Dijkstra.hs:192`, cardano-ledger
    // cf400247), against the set the block starts from, which it spends from first
    def own(r: Recorded): Long = DijkstraUTxO.batchNonDistinctRefScriptsSize(utxo, r.era)
    val first = sampled.maxBy(own)
    val rs = first +: sampled.filterNot(_ eq first)
    assert(rs.size > 1, s"${rs.size}")
    val refs = own(first)
    val units = tx.getTotalExUnits[TxLevel.Top](first.era)
    assert(refs > 0 && units.steps > 0, s"$refs $units")
    val ls = empty.ls
    val seeded = empty.copy(ls =
      ls.copy[Dijkstra](utxo =
        ls.utxo.copy[Dijkstra](
          utxo = xyz.kd5ujc.scarab.ledger.state.UtxoTables(
            flat.Utxo(utxo.unUTxO.view.mapValues(StoredTxOut.dijkstra.toStored).toMap)
          ),
          instantStake = ok(EraStake.dijkstra.addInstantStake(utxo, ls.utxo.instantStake))
        )
      )
    )
    // limits the first transaction alone is past
    val fewer = ExUnits(units.mem, units.steps - 1)
    val limited = era(
      testnetStored.copy(maxRefScriptSizePerBlock = BigInt(refs - 1), maxBlockExUnits = fewer)
    )
    val nonStatic =
      DijkstraUtxoContext(
        Network.Testnet,
        xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
        history,
        flat.TxEnv.Validation.NonStatic
      )
    // the transactions in the devnet block's body, its header committing to that body
    def refusal(txs: Vector[Recorded]) =
      run(
        crafted(plain)(_.updated(0, array(txs.map(_.raw))), committing),
        limited,
        seeded,
        nonStatic
      ) match
        case Right(Left(fs)) => fs.toChain.toVector
        case other           => fail(s"not refused: $other")
    val fs = refusal(rs)
    // the whole refusal, in the order the reference returns it, the order they are emitted
    // (cardano-ledger 4aa786fdf, dd6e99648): LEDGER's failures of the first transaction, which the
    // devnet block's slot and the empty certificate state refuse, then, inside LEDGERS, the block's
    // units and reference scripts after it, this transaction's alone
    // (`Conway/Rules/Ledgers.hs:220-228`, cardano-ledger cf400247)
    assertEquals(
      fs.takeRight(2),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](
          ConwayLedgersPredFailure.TooManyExUnits[Dijkstra](Mismatch(units, fewer))
        ),
        DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](
          ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](Mismatch(refs, refs - 1))
        )
      )
    )
    assert(fs.size > 2, s"$fs")
    fs.dropRight(2).foreach {
      case DijkstraBbodyPredFailure.LedgersFailure(
            ConwayLedgersPredFailure.LedgerFailureInLedgers(_)
          ) =>
        ()
      case other => fail(s"not LEDGER's: $other")
    }
    // and none of the transactions after it is applied (`whenFailureFreeDefault`, `:216`,
    // e818d77ecb): the block's refusal is that of the first transaction alone
    assertEquals(fs, refusal(rs.take(1)))
    // within the limits, the first transaction's LEDGER failures alone, and still none after it
    val roomy = refusal(rs.take(1)).dropRight(2)
    assertEquals(
      run(
        crafted(plain)(_.updated(0, array(rs.map(_.raw))), committing),
        testnetPParams,
        seeded,
        nonStatic
      ) match
        case Right(Left(fs)) => fs.toChain.toVector
        case other           => fail(s"not refused: $other"),
      roomy
    )
  }

  // ---- the node's run --------------------------------------------------------------------------------

  /** The chain's transactions `rs` in the devnet block's body, its header committing to that body,
    * and a state holding the outputs they spend.
    */
  private def sampled(rs: Vector[Recorded]): (Bytes, ShelleyBbodyState[Dijkstra]) =
    val utxo = UTxO[Dijkstra](rs.flatMap(_.utxo.unUTxO).toMap)
    val ls = empty.ls
    val seeded = empty.copy(ls =
      ls.copy[Dijkstra](utxo =
        ls.utxo.copy[Dijkstra](
          utxo = xyz.kd5ujc.scarab.ledger.state.UtxoTables(
            flat.Utxo(utxo.unUTxO.view.mapValues(StoredTxOut.dijkstra.toStored).toMap)
          ),
          instantStake = ok(EraStake.dijkstra.addInstantStake(utxo, ls.utxo.instantStake))
        )
      )
    )
    (crafted(plain)(_.updated(0, array(rs.map(_.raw))), committing), seeded)

  /** The globals with the network `n`. */
  private def onNetwork(n: Network): Globals =
    globals.copy(ledger = globals.ledger.copy(network = n))

  /** The node's run of BBODY (`DijkstraBlockRun.program`) on `raw` from `state` under `on`: serial,
    * and prepared for the node's bounded parallel evaluation of its scripts, each to the same
    * result ([[DijkstraPlanned.check]]).
    */
  private def nodeChecked(
      on: Globals,
      raw: Bytes,
      state: ShelleyBbodyState[Dijkstra]
  ): DijkstraPlanned.Checked =
    DijkstraPlanned
      .check[cats.Id]("the sampled block", ScarabEvaluator.default, DijkstraPlanned.threaded)(
        (e, o) =>
          DijkstraBlockRun.program(
            on,
            DijkstraBbodyEnv
              .of(testnetPParams, ChainAccountState(Coin(0), Coin(0)), Right(LeiosCommittee.empty)),
            ok(DijkstraBlock.decode(raw)),
            xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
            history,
            state,
            EraGovRun.dijkstraEmpty,
            e,
            flat.Verdicts.Direct,
            ScarabEvaluator.defaultDecoder,
            slot => Right(slot * 1000),
            o
          )
      )

  /** The node's serial run of BBODY on `raw` ([[nodeChecked]]). */
  private def nodeRun(on: Globals, raw: Bytes, state: ShelleyBbodyState[Dijkstra]) =
    nodeChecked(on, raw, state).serial

  test("the node's run reads its network from the globals and validates every check") {
    val (raw, seeded) = sampled(byBlock.head)
    // the refusal or the state after, of the node's run and of BBODY on a context given whole
    def ofNode(n: Network) = nodeRun(onNetwork(n), raw, seeded) match
      case Right(Left(fs))       => Left(fs.toChain.toVector)
      case Right(Right(applied)) => Right(applied.state)
      case Left(d)               => fail(s"a defect: $d")
    def judgedOn(network: Network, validation: flat.TxEnv.Validation) =
      run(
        raw,
        testnetPParams,
        seeded,
        DijkstraUtxoContext(
          network,
          xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
          history,
          validation
        )
      ) match
        case Right(Left(fs))             => Left(fs.toChain.toVector)
        case Right(Right((after, _, _))) => Right(after)
        case Left(d)                     => fail(s"a defect: $d")
    val all = flat.TxEnv.Validation.All
    // the two networks tell the block's transactions apart, and so do the two policies
    assertNotEquals(judgedOn(Network.Testnet, all), judgedOn(Network.Mainnet, all))
    assertNotEquals(
      judgedOn(Network.Mainnet, all),
      judgedOn(Network.Mainnet, flat.TxEnv.Validation.NonStatic)
    )
    // the run is BBODY on the globals' network (`networkId`) with every check
    assertEquals(ofNode(Network.Testnet), judgedOn(Network.Testnet, all))
    assertEquals(ofNode(Network.Mainnet), judgedOn(Network.Mainnet, all))
  }

  test(
    "every captured Dijkstra block and every block of the Leios corpus that decodes: the node's run prepared comes to its serial result"
  ) {
    val corpusBlocks = leiosCorpus
      .filter(c => str(c, "kind") == "block")
      .map(c => str(c, "id") -> hex(str(c, "bytes")))
    val decoded = (captured.map((name, raw, _) => name -> raw) ++ corpusBlocks).filter((_, raw) =>
      DijkstraBlock.decode(raw).isRight
    )
    val checked = decoded.map((name, raw) => name -> nodeChecked(globals, raw, empty))
    // what they exercise (CNF-2): no recorded state holds these blocks' inputs, so a block with
    // transactions is refused by LEDGERS before any script (`whenFailureFree`), and none defers a
    // job; the prepared run with jobs is shown on the recorded script transactions below, on
    // `DijkstraBbodyImpSuite`'s blocks and on the devnet chain (node)
    assertEquals(captured.size, 13)
    // the corpus's 55 less the block of a certificate signature outside the subgroup (rc-2026w49)
    // and the two blocks with chunked Peras/Leios certificate bytes refused at 8261c3ff
    // ([[xyz.kd5ujc.scarab.ledger.LeiosPinChanges]])
    assertEquals(corpusBlocks.size, 52)
    assertEquals(checked.size, 13 + 22)
    assertEquals(checked.filter((_, c) => c.jobs > 0), Vector.empty)
  }

  test(
    "the chain's recorded script transactions, each block's in a block of its own: the node's run prepared comes to its serial result"
  ) {
    val checked = DijkstraRecordedBlocks.samples.map(sample =>
      sample -> DijkstraPlanned.check[cats.Id](
        s"recorded block ${sample.block}",
        ScarabEvaluator.default,
        DijkstraPlanned.threaded
      )(
        DijkstraRecordedBlocks.program(sample, _, _)
      )
    )
    def admitted(c: DijkstraPlanned.Checked) = c.serial match
      case Right(Right(_))          => true
      case Right(Left(_)) | Left(_) => false
    // what the sample exercises (CNF-2): 173 blocks, 150 admitted; 17 with two or more scripted
    // batches, the plan's jobs, two of them in dependent batches (a later transaction spending an
    // earlier one's output, blocks 59,559 and 59,563); the rest of the refusals are for the state
    // the sample does not record (accounts, above all)
    assertEquals(checked.size, 173)
    assertEquals(checked.count((_, c) => admitted(c)), 150)
    assertEquals(checked.count((_, c) => c.jobs >= 2), 17)
    assertEquals(
      checked.collect { case (s, c) if c.batches.sizeIs > 1 => s.block -> c.batches },
      Vector(
        BigInt(59559) -> Vector(Vector(0), Vector(1)),
        BigInt(59563) -> Vector(Vector(0), Vector(1))
      )
    )
    // observed for the node's phase-2 observer (`--plutus-cases`, #85), serially and prepared alike
    // ([[DijkstraPlanned.check]]): what the sample's observations hold
    val observations = checked.flatMap((_, c) => c.observations)
    val evaluations = observations.flatMap(_.outcome match
      case DijkstraPhase2.Outcome.Ran(es)                  => es.toVector
      case DijkstraPhase2.Outcome.Unavailable(es, _, _, _) => es
      case DijkstraPhase2.Outcome.Uncollected(_)           => Vector.empty)
    def redeemerOf(l: flat.ScriptLocation) = l match
      case flat.ScriptLocation.Phase2(r)       => Some(r)
      case flat.ScriptLocation.SubPhase2(_, r) => Some(r)
      case flat.ScriptLocation.Phase1(_)       => None
    def sub(l: flat.ScriptLocation) = l match
      case flat.ScriptLocation.SubPhase2(_, _)                           => true
      case flat.ScriptLocation.Phase2(_) | flat.ScriptLocation.Phase1(_) => false
    // 171 batches whose scripts ran, every one to the end, 208 scripts of every language, three of
    // which failed; 15 of them a sub-transaction's, all Plutus V4; and seven guarding a batch
    // (`DijkstraGuarding`, tag 6), all Plutus V4, three of them a sub-transaction's
    assertEquals(observations.size, 171)
    assert(
      observations.forall(_.outcome match
        case DijkstraPhase2.Outcome.Ran(_) => true
        case DijkstraPhase2.Outcome.Unavailable(_, _, _, _) |
            DijkstraPhase2.Outcome.Uncollected(_) =>
          false)
    )
    assertEquals(evaluations.size, 208)
    assertEquals(
      evaluations.groupBy(_.request.language).view.mapValues(_.size).toMap,
      Map(
        PlutusLanguage.V1 -> 68,
        PlutusLanguage.V2 -> 52,
        PlutusLanguage.V3 -> 62,
        PlutusLanguage.V4 -> 26
      )
    )
    assertEquals(evaluations.count(!_.result.isSuccess), 3)
    val subs = evaluations.filter(e => sub(e.location))
    assertEquals(subs.size, 15)
    assert(subs.forall(_.request.language == PlutusLanguage.V4))
    val guarding = evaluations.filter(e => redeemerOf(e.location).exists(_.tag == 6))
    assertEquals(guarding.size, 7)
    assert(guarding.forall(_.request.language == PlutusLanguage.V4))
    assertEquals(guarding.count(e => sub(e.location)), 3)
  }

  test("no Dijkstra block value that keeps its bytes has a Mirror to build it from other fields") {
    // a case class's derived `Mirror.ProductOf` builds one from any fields (`fromProduct`), so the
    // block's body and header are plain classes: the body is made only by the block decoder, and
    // the header's fields only as projections of the header it is made from (`fromHeader`)
    Vector(
      compileErrors("summon[scala.deriving.Mirror.ProductOf[DijkstraBlockBody]]"),
      compileErrors("summon[scala.deriving.Mirror.ProductOf[DijkstraBlockHeader]]")
    ).foreach(errs => assert(errs.contains("No given instance"), errs))
    // nor does the header's companion build one from a product of fields
    val fromProduct = compileErrors("DijkstraBlockHeader.fromProduct(EmptyTuple)")
    assert(fromProduct.contains("fromProduct"), fromProduct)
    // the same summon compiles for a case class
    assertEquals(compileErrors("summon[scala.deriving.Mirror.ProductOf[ValidityInterval]]"), "")
  }

  // ---- the blocks made --------------------------------------------------------------------------------

  test("a block is counted for its issuer as a pool, twice for two, and not on an overlay slot") {
    val block = ok(DijkstraBlock.decode(plain))
    val issuer = EraBlockHeader.dijkstra.blockIssuerBlockHeader(block).coerceKeyRole[StakePool]
    val once = ShelleyBbody.incrBlocks(block, 0, UnitInterval.zero, BlocksMade.empty)
    val twice = ShelleyBbody.incrBlocks(block, 0, UnitInterval.zero, once)
    assertEquals(twice.blocks.get(issuer).map(_.bits), Some(2L))
    // with a decentralisation of one every slot is the overlay's (`isOverlaySlot`,
    // `Slot.hs:117-130`, cardano-ledger 9df9f98c)
    val d = UnitInterval.boundRational(Rational(1)).getOrElse(fail("d"))
    assertEquals(ShelleyBbody.incrBlocks(block, 0, d, BlocksMade.empty), BlocksMade.empty)
  }

  // ---- the injections ---------------------------------------------------------------------------------

  test("BBODY injects each failure as the reference composes it") {
    def into[F](f: F)(using i: InjectBbodyFailure[F, Dijkstra]): BbodyPredFailure[Dijkstra] =
      i.injectFailure(f)
    val size = Mismatch[RelEQ, Long](1L, 2L)
    val refScripts = Mismatch[RelLTEQ, Long](1L, 2L)
    val majors = Mismatch[RelGTEQ, Unsigned[W32]](Unsigned.lit(1), Unsigned.lit(2))
    val hashes = Mismatch[RelEQ, xyz.kd5ujc.scarab.ledger.state.Hash32](hash(1), hash(2))
    val units = Mismatch[RelLTEQ, ExUnits](ExUnits(1, 2), ExUnits(0, 0))
    val ledger: DijkstraLedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraTreasuryValueMismatch(Mismatch(Coin(1), Coin(2)))
    val ledgers = ConwayLedgersPredFailure.LedgerFailureInLedgers[Dijkstra](ledger)
    // Dijkstra's own: the identity
    val own: DijkstraBbodyPredFailure[Dijkstra] =
      DijkstraBbodyPredFailure.HeaderProtVerTooLow[Dijkstra](majors)
    assertEquals(into(own), own)
    // Shelley's: `conwayToDijkstra . shelleyToConway`
    assertEquals(
      into(ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](size)),
      DijkstraBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](size)
    )
    assertEquals(
      into(ShelleyBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](hashes)),
      DijkstraBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](hashes)
    )
    assertEquals(
      into(ShelleyBbodyPredFailure.LedgersFailure[Dijkstra](ledgers)),
      DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](ledgers)
    )
    // Alonzo's: `conwayToDijkstra . alonzoToConway`
    val alonzo = AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure[Dijkstra](
      ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(size)
    )
    assertEquals(
      into(alonzo),
      into(
        ConwayBbodyPredFailure.alonzoToConwayBbodyPredFailure(alonzo) match
          case c: ConwayBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra] => c
          case other                                                       => fail(s"$other")
      )
    )
    // the units as LEDGERS's (`Conway/Rules/Bbody.hs:225`, cardano-ledger cf400247)
    assertEquals(
      into(AlonzoBbodyPredFailure.TooManyExUnits[Dijkstra](units)),
      DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](
        ConwayLedgersPredFailure.TooManyExUnits[Dijkstra](units)
      )
    )
    // Alonzo's Shelley failures, each as Dijkstra's of the same name and payload
    assertEquals(
      into(
        AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure[Dijkstra](
          ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(size)
        )
      ),
      DijkstraBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](size)
    )
    assertEquals(
      into(
        AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure[Dijkstra](
          ShelleyBbodyPredFailure.InvalidBodyHashBBODY(hashes)
        )
      ),
      DijkstraBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](hashes)
    )
    assertEquals(
      into(
        AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure[Dijkstra](
          ShelleyBbodyPredFailure.LedgersFailure(ledgers)
        )
      ),
      DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](ledgers)
    )
    // Conway's, on the three it maps (`Dijkstra/Rules/Bbody.hs:486-492`, cardano-ledger cf400247)
    assertEquals(
      into(new ConwayBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](size)),
      DijkstraBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](size)
    )
    assertEquals(
      into(new ConwayBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](hashes)),
      DijkstraBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](hashes)
    )
    assertEquals(
      into(new ConwayBbodyPredFailure.LedgersFailure[Dijkstra](ledgers)),
      DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](ledgers)
    )
    // LEDGERS's and below: `LedgersFailure . injectFailure`, LEDGERS's own limits among them
    assertEquals(into(ledgers), DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](ledgers))
    assertEquals(into(ledger), DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](ledgers))
    val tooBig = ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](refScripts)
    assertEquals(into(tooBig), DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](tooBig))
    // and the embedding of LEDGERS
    assertEquals(
      EmbedLedgersInBbody.dijkstra.wrapFailed(ledgers),
      DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](ledgers)
    )
  }

  test("BBODY has an injection for each failure the reference lists, and the classes resolve") {
    // the four of BBODY's own (`Dijkstra/Rules/Bbody.hs:193-205`, cardano-ledger cf400247, but
    // LEIOSCERT's)
    val own = Vector[AnyRef](
      summon[InjectBbodyFailure[DijkstraBbodyPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ConwayBbodyFailureInDijkstra[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[AlonzoBbodyPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ShelleyBbodyPredFailure[Dijkstra], Dijkstra]]
    )
    // the twenty through LEDGERS (`:207-342`)
    val throughLedgers = Vector[AnyRef](
      summon[InjectBbodyFailure[ConwayLedgersPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraLedgerPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraUtxowPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[BabbageUtxowPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[AlonzoUtxowPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ShelleyUtxowPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraUtxoPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraUtxo.BabbageFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraUtxo.AlonzoFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[AlonzoUtxosPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ConwayUtxosPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraUtxo.ShelleyFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraUtxo.AllegraFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ConwayCertsPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ConwayCertPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ConwayDelegPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraPoolPredFailure.ShelleyFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraGovCertPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[ConwayGovPredFailure[Dijkstra], Dijkstra]],
      summon[InjectBbodyFailure[DijkstraGovPredFailure[Dijkstra], Dijkstra]]
    )
    assertEquals(own.size + throughLedgers.size, 24)
    // a failure LEDGERS has no instance for has none in BBODY either, as in the reference
    assert(
      compileErrors(
        "summon[InjectBbodyFailure[ShelleyLedgerPredFailure[Dijkstra], Dijkstra]]"
      ).nonEmpty
    )
    // the block classes resolve from both companions, to Dijkstra's instance
    assert(summon[EraBlockBody[Dijkstra]] eq summon[DijkstraEraBlockBody[Dijkstra]])
    assert(summon[EraBlockHeader[DijkstraBlockHeader, Dijkstra]] eq DijkstraBlockHeader.instance)
    assert(
      summon[LeiosEraBlockHeader[DijkstraBlockHeader, Dijkstra]] eq DijkstraBlockHeader.instance
    )
  }

  test("BBODY has no injection for the constructor the reference calls impossible") {
    // the control: a constructor `conwayToDijkstraBbodyPredFailure` maps has one
    assertEquals(
      compileErrors(
        "summon[InjectBbodyFailure[ConwayBbodyPredFailure.LedgersFailure[Dijkstra], Dijkstra]]"
      ),
      ""
    )
    // the block's units and reference scripts, which Conway's BBODY no longer has at cf400247
    // (`Conway/Rules/Bbody.hs:88-93`, 24a556573b), have none
    assert(
      compileErrors(
        "summon[InjectBbodyFailure[ConwayBbodyPredFailure.BodyRefScriptsSizeTooBig[Dijkstra], Dijkstra]]"
      ).nonEmpty
    )
    assert(
      compileErrors(
        "summon[InjectBbodyFailure[ConwayBbodyPredFailure.TooManyExUnits[Dijkstra], Dijkstra]]"
      ).nonEmpty
    )
    // `error "Impossible: HeaderProtVerTooHigh ..."` (`Dijkstra/Rules/Bbody.hs:492`, cardano-ledger
    // cf400247)
    assert(
      compileErrors(
        "summon[InjectBbodyFailure[ConwayBbodyPredFailure.HeaderProtVerTooHigh[Dijkstra], Dijkstra]]"
      ).nonEmpty
    )
    assert(
      compileErrors(
        "summon[InjectBbodyFailure[ConwayBbodyPredFailure[Dijkstra], Dijkstra]]"
      ).nonEmpty
    )
  }

  // ---- the Leios certificate and the announcement (cardano-ledger 2db03976, `Bbody.hs:464-502`)

  /** The parameters with announcement and vote periods of none, a diffusion period of one slot and
    * a quorum of three quarters: a certificate may be one slot after its announcement, and three of
    * four equal seats reach it.
    */
  private lazy val oneSlotPParams: PParams[Dijkstra] =
    val dp = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraEraPParams.dijkstra
    def period(n: Long) = Milliseconds32(Unsigned.wrapping[W32](BigInt(n)))
    PParams
      .lensHKD[Dijkstra]
      .andThen(dp.hkdLeiosAnnouncementPeriodLengthL[Identity])
      .replace(period(0L))
      .andThen(
        PParams
          .lensHKD[Dijkstra]
          .andThen(dp.hkdLeiosVotePeriodLengthL[Identity])
          .replace(period(0L))
      )
      .andThen(
        PParams
          .lensHKD[Dijkstra]
          .andThen(dp.hkdLeiosDiffusionPeriodLengthL[Identity])
          .replace(period(1000L))
      )
      .andThen(
        PParams
          .lensHKD[Dijkstra]
          .andThen(dp.hkdLeiosQuorumStakeThresholdL[Identity])
          .replace(UnitInterval.boundRational(Rational(3, 4)).getOrElse(fail("3/4")))
      )(testnetPParams)

  private val leiosKeys: Vector[
    (xyz.kd5ujc.scarab.crypto.bls.SecretKey, xyz.kd5ujc.scarab.crypto.bls.VerificationKey)
  ] =
    Vector.tabulate(4) { n =>
      val seed = ok(
        xyz.kd5ujc.scarab.crypto.bls.Seed
          .fromBytes(Bytes.fromArray(Array.tabulate[Byte](32)(i => (n + i * 3).toByte)))
      )
      val sk = ok(xyz.kd5ujc.scarab.crypto.bls.SecretKey.generate(seed))
      (sk, ok(xyz.kd5ujc.scarab.crypto.bls.VerificationKey.derive(sk)))
    }

  private lazy val leiosCommittee: LeiosCommittee =
    LeiosCommittee(leiosKeys.map(k => LeiosSeat(Rational(1, 4), Some(k._2.bytes))))

  /** A certificate of three of the four seats over `over`
    * ([[xyz.kd5ujc.scarab.crypto.bls.RbHash.signable]]).
    */
  private def leiosCertOver(over: xyz.kd5ujc.scarab.ledger.state.Hash32) =
    val committee = ok(DijkstraLeiosCert.committee(leiosCommittee))
    val message = ok(
      xyz.kd5ujc.scarab.crypto.bls.RbHash.fromBytes(over.bytes).toRight("width")
    ).signable
    ok(
      xyz.kd5ujc.scarab.crypto.bls.Certificate.aggregateLeiosCert(
        committee,
        (0 until 3)
          .map(i =>
            ok(xyz.kd5ujc.scarab.crypto.bls.SeatId.fromInt(i)) ->
              ok(xyz.kd5ujc.scarab.crypto.bls.MinSig.sign(leiosKeys(i)._1, message))
          )
          .toMap
      )
    )

  /** [[plain]] (slot 202) with the header's certificate flag `flag` and announcement `announced`,
    * its body's Leios certificate `cert`, the header committing to the body.
    */
  private def leiosBlock(
      flag: Boolean,
      announced: Option[flat.EbAnnouncement],
      cert: Option[xyz.kd5ujc.scarab.crypto.bls.Certificate]
  ): Bytes =
    crafted(plain)(
      parts => parts.updated(1, cert.fold(encoded(Value.Null))(_.encode)),
      (fields, body) =>
        committing(fields, body)
          .updated(10, encoded(Value.Bool(flag)))
          .updated(
            11,
            announced.fold(encoded(Value.Null))(a =>
              array(
                Vector(encoded(Value.ByteString(a.hash.bytes)), encoded(Value.UInt(BigInt(a.size))))
              )
            )
          )
    )

  private def leiosRun(
      raw: Bytes,
      lastEbAnnouncement: Option[xyz.kd5ujc.scarab.ledger.state.EbAnnouncement]
  ) =
    DijkstraBbodyRun.bbody(
      globals,
      DijkstraBbodyEnv
        .of(oneSlotPParams, ChainAccountState(Coin(0), Coin(0)), Right(leiosCommittee)),
      ok(DijkstraBlock.decode(raw)),
      context,
      empty.copy(ls = empty.ls.copy(lastEbAnnouncement = lastEbAnnouncement)),
      EraGovRun.dijkstraEmpty,
      ScarabEvaluator.default,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    )

  private def leiosRefused(
      raw: Bytes,
      lastEbAnnouncement: Option[xyz.kd5ujc.scarab.ledger.state.EbAnnouncement]
  ) =
    leiosRun(raw, lastEbAnnouncement) match
      case Right(Left(fs)) => fs.toChain.toVector
      case other           => fail(s"not refused: $other")

  private def leiosAdmitted(
      raw: Bytes,
      lastEbAnnouncement: Option[xyz.kd5ujc.scarab.ledger.state.EbAnnouncement]
  ) =
    leiosRun(raw, lastEbAnnouncement) match
      case Right(Right(after)) => after._1
      case other               => fail(s"not admitted: $other")

  private val announcedEb =
    flat.EbAnnouncement(xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(hash(3).bytes), 223L)

  /** The announcement of [[announcedEb]] made by a header of hash `over` in slot 201. */
  private def announcement(over: xyz.kd5ujc.scarab.ledger.state.Hash32, applied: Boolean) =
    xyz.kd5ujc.scarab.ledger.state.EbAnnouncement(
      announcedEb,
      xyz.kd5ujc.scarab.ledger.state.SlotNo.fromUnsigned(201L),
      over,
      isApplied = applied
    )

  private def headerHashOf(raw: Bytes) =
    ok(DijkstraBlock.decode(raw)).blockHeader.hash

  test(
    "BBODY records the announcement made in the block header, unapplied, with its slot and hash"
  ) {
    val raw = leiosBlock(flag = false, Some(announcedEb), None)
    val after = leiosAdmitted(raw, None)
    assertEquals(
      after.ls.lastEbAnnouncement,
      Some(
        xyz.kd5ujc.scarab.ledger.state.EbAnnouncement(
          announcedEb,
          xyz.kd5ujc.scarab.ledger.state.SlotNo.fromUnsigned(202L),
          headerHashOf(raw),
          isApplied = false
        )
      )
    )
    // the hash recorded is the header's, as the block's own hash is
    assertEquals(headerHashOf(raw).bytes, ok(LeiosBlock.decode(raw)).header.hash)
  }

  test(
    "BBODY replaces an announcement with a newer one, and clears it when a block announces none"
  ) {
    val earlier = Some(announcement(hash(4), applied = true))
    assertEquals(leiosAdmitted(leiosBlock(false, None, None), earlier).ls.lastEbAnnouncement, None)
    val raw = leiosBlock(false, Some(announcedEb), None)
    assertEquals(
      leiosAdmitted(raw, earlier).ls.lastEbAnnouncement.map(_.announcedInBlockHeader),
      Some(headerHashOf(raw))
    )
  }

  private def flagMismatch(supplied: Boolean, expected: Boolean) =
    DijkstraBbodyPredFailure.LeiosCertBlockHeaderFlagMismatch[Dijkstra](
      Mismatch[RelEQ, Boolean](supplied, expected)
    )

  test(
    "LeiosCertBlockHeaderFlagMismatch: the header says the body holds a certificate, and it holds none"
  ) {
    assertEquals(
      leiosRefused(
        leiosBlock(flag = true, None, None),
        Some(announcement(hash(4), applied = true))
      ),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](flagMismatch(supplied = false, expected = true))
    )
  }

  test(
    "LeiosCertBlockHeaderFlagMismatch: the body holds a certificate, and the header says it holds none"
  ) {
    // the certificate of the applied endorser block, which a header of flag true would carry: the
    // flag alone refuses it (cardano-ledger df9c5805, ledger #6336; at 7e72138b it was applied),
    // and LEIOSCERT, after a failure, does not run
    assertEquals(
      leiosRefused(
        leiosBlock(flag = false, None, Some(leiosCertOver(hash(4)))),
        Some(announcement(hash(4), applied = true))
      ),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](flagMismatch(supplied = true, expected = false))
    )
  }

  test("LeiosCertWithoutEbAnnouncement") {
    assertEquals(
      leiosRefused(leiosBlock(flag = true, None, Some(leiosCertOver(hash(4)))), None),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LeiosCertWithoutEbAnnouncement()
      )
    )
  }

  test("LeiosCertEbNotApplied, and LEIOSCERT checks no signature after it (whenFailureFree)") {
    // a certificate over another hash: had the signature been checked, it would not verify
    assertEquals(
      leiosRefused(
        leiosBlock(flag = true, None, Some(leiosCertOver(hash(5)))),
        Some(announcement(hash(4), applied = false))
      ),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](DijkstraBbodyPredFailure.LeiosCertEbNotApplied())
    )
  }

  test("a certificate of the applied endorser block over its announcing header is accepted") {
    val after = leiosAdmitted(
      leiosBlock(flag = true, None, Some(leiosCertOver(hash(4)))),
      Some(announcement(hash(4), applied = true))
    )
    // the certifying block announces nothing: the announcement it certified is gone
    assertEquals(after.ls.lastEbAnnouncement, None)
  }

  test("LEIOSCERT's failures are BBODY's LeiosCertFailure, after the announcement's") {
    assertEquals(
      leiosRefused(
        leiosBlock(flag = true, None, Some(leiosCertOver(hash(5)))),
        Some(announcement(hash(4), applied = true))
      ),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LeiosCertFailure(
          DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature()
        )
      )
    )
  }

  test("a certificate in the announcing slot is too early") {
    val early = announcement(hash(4), applied = true)
      .copy(slotNo = xyz.kd5ujc.scarab.ledger.state.SlotNo.fromUnsigned(202L))
    assertEquals(
      leiosRefused(leiosBlock(flag = true, None, Some(leiosCertOver(hash(4)))), Some(early)),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LeiosCertFailure(
          DijkstraLeiosCertPredFailure.LeiosCertTooEarly(
            Mismatch[RelGTEQ, xyz.kd5ujc.scarab.ledger.state.SlotNo](
              xyz.kd5ujc.scarab.ledger.state.SlotNo.fromUnsigned(202L),
              xyz.kd5ujc.scarab.ledger.state.SlotNo.fromUnsigned(203L)
            )
          )
        )
      )
    )
  }

  private lazy val withTxs = devnetBlocks
    .map(_._2)
    .find(raw => flatBlock(raw).transactions.nonEmpty)
    .getOrElse(fail("no devnet block with transactions"))

  /** [[withTxs]] with a certificate over `over` and a header that says so. */
  private def certifyingWithTxs(over: xyz.kd5ujc.scarab.ledger.state.Hash32) =
    crafted(withTxs)(
      parts => parts.updated(1, leiosCertOver(over).encode),
      (fields, body) => committing(fields, body).updated(10, encoded(Value.Bool(true)))
    )

  test("LeiosCertBlockBodyHasTxs, and neither LEIOSCERT nor LEDGERS after it (whenFailureFree)") {
    // the Leios checks come before LEDGERS (`Dijkstra/Rules/Bbody.hs:436-479`, cardano-ledger
    // df9c5805), and LEDGERS runs only on a block nothing refused (`whenFailureFreeDefault`): the
    // transactions, which spend nothing the empty state holds, are not applied nor refused
    assertEquals(
      leiosRefused(certifyingWithTxs(hash(4)), Some(announcement(hash(4), applied = true))),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LeiosCertBlockBodyHasTxs[Dijkstra]()
      )
    )
  }

  test("LeiosCertWithoutEbAnnouncement and LeiosCertBlockBodyHasTxs are both recorded, in order") {
    assertEquals(
      leiosRefused(certifyingWithTxs(hash(4)), None),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LeiosCertWithoutEbAnnouncement[Dijkstra](),
        DijkstraBbodyPredFailure.LeiosCertBlockBodyHasTxs[Dijkstra]()
      )
    )
  }

  test("LeiosCertBlockBodyHasTxs, then LeiosCertEbNotApplied: the application is checked anyway") {
    // only LEIOSCERT and LEDGERS wait for a block nothing refused (`whenFailureFree`); the
    // announced block's application is recorded after the transactions' failure
    // (`Dijkstra/Rules/Bbody.hs:446-454`, cardano-ledger df9c5805)
    assertEquals(
      leiosRefused(certifyingWithTxs(hash(4)), Some(announcement(hash(4), applied = false))),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.LeiosCertBlockBodyHasTxs[Dijkstra](),
        DijkstraBbodyPredFailure.LeiosCertEbNotApplied[Dijkstra]()
      )
    )
  }

  test("BBODY skips LEDGERS when the block is already invalid") {
    // a body hash the header does not commit to, over transactions LEDGERS would refuse (they
    // spend nothing the empty state holds): the refusal is the hash's alone (`BbodySpec`,
    // cardano-ledger df9c5805)
    val badHash = hash(9)
    val raw = crafted(withTxs)(
      identity,
      (fields, _) => fields.updated(7, encoded(Value.ByteString(badHash.bytes)))
    )
    val original = flatBlock(withTxs)
    assertEquals(
      leiosRefused(raw, None),
      Vector[DijkstraBbodyPredFailure[Dijkstra]](
        DijkstraBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](
          Mismatch(ok(xyz.kd5ujc.scarab.ledger.state.Hash32.fromBytes(original.bodyHash)), badHash)
        )
      )
    )
  }
