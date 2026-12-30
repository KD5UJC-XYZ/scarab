// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import cats.effect.{IO, Ref}
import cats.mtl.{Ask, Handle, Raise}
import cats.syntax.traverse.*
import com.comcast.ip4s.{Ipv4Address, SocketAddress, port}
import fs2.io.file.Files as Fs2Files
import xyz.kd5ujc.scarab.storage.StorageTestKit
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.{EraField, EraTxError, PParamsError}
import xyz.kd5ujc.scarab.ledger.state.VocabError
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockTransport,
  BlockTransportError,
  ChainError,
  DecodeField,
  DecoderVersion,
  Header,
  LedgerDecodeError,
  NodeError,
  PeerError,
  Prepared,
  StorageError,
  ValidationError
}
import xyz.kd5ujc.scarab.ledger.byron.ByronError
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlock
import xyz.kd5ujc.scarab.node.mempool.{MempoolEnv, MempoolState}
import xyz.kd5ujc.scarab.node.relay.ChainServer
import xyz.kd5ujc.scarab.node.tools.CaptureMain
import xyz.kd5ujc.scarab.network.{HotBundle, IngressLimits, Mux, Protocols}
import xyz.kd5ujc.scarab.node.read.ConwayView
import xyz.kd5ujc.scarab.plutus.ScarabEvaluator
import xyz.kd5ujc.scarab.protocol.{Era, NtNHeader, NtnVersion, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.consensus.{
  AcquiredLeiosEbs,
  Anchor,
  BlockRef,
  BlockRules,
  LeiosBlockInfo,
  LeiosCert,
  Scheduling,
  VolatileChain
}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.storage.{
  ChainStorage,
  CheckpointBinding,
  FileImmutableStore,
  LeiosBackground,
  LeiosStoreLocks,
  LeiosStoreSuite,
  RocksLeiosStore,
  SnapshotFormat,
  SnapshotPolicy,
  SnapshotRefusal,
  StateBacking,
  StateSnapshot,
  StorageEvent,
  StorageEvents,
  VolatileStore
}

class FetchedBlockIntegritySuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private val epochSlots = BigInt(50)
  private lazy val originals = Files
    .readString(Path.of("fixtures/eras/blocks.hex"))
    .linesIterator
    .filter(_.nonEmpty)
    .map(line => Bytes.fromHex(line).fold(e => fail(e.message), identity))
    .map(raw => Block.decode(raw, epochSlots).fold(e => fail(e.message), b => b -> raw))
    .toVector

  private def array(node: Node): Vector[Node] = node.value match
    case Value.Arr(items) => items
    case other            => fail(s"expected fixture array, got $other")

  private def parts(raw: Bytes): Vector[Node] =
    array(array(Cbor.decode(raw).fold(e => fail(e.message), identity))(1))

  private def replace(raw: Bytes, item: Node, value: Bytes): Bytes =
    raw.take(item.offset) ++ value ++ raw.drop(item.offset + item.original.size)

  private def encoded(value: Value): Bytes = Cbor.encode(value).fold(e => fail(e.message), identity)

  private def alternateEmpty(item: Node): Bytes =
    assertEquals(array(item), Vector.empty)
    if item.original == Bytes(Vector(0x80.toByte)) then Bytes(Vector(0x9f.toByte, 0xff.toByte))
    else Bytes(Vector(0x80.toByte))

  /** A block only the Leios build reads: a Dijkstra block of the public Leios testnet, whose
    * 12-field header the release builds refuse, and that header. Since rc-2026w50 no Babbage or
    * Conway block tells the builds apart: below version 12 each reads a Praos header with `RecD`
    * (cardano-ledger df9c5805 `Cardano/Protocol/Praos/BlockHeader.hs:207-236`, #1799).
    */
  private def leiosOnly: (Bytes, Bytes) =
    val raw = Files
      .readAllLines(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
      .asScala
      .toVector
      .map(_.split('\t'))
      .find(_(0) == "block-8562")
      .map(row => Bytes.fromHex(row(5)).fold(e => fail(e.message), identity))
      .getOrElse(fail("no block-8562 in the Leios testnet's blocks"))
    val block = array(array(Cbor.decode(raw).fold(e => fail(e.message), identity))(1))
    (raw, block(0).original)
  test("all 731 reference-adopted original bodies satisfy their exact announced headers") {
    assertEquals(originals.size, 731)
    // the node does not enter Dijkstra (#54)
    assertEquals(originals.map(_._1.era).toSet, Era.values.toSet - Era.Dijkstra)
    assert(originals.exists(_._1.header.isBoundary))
    originals.foreach { (block, raw) =>
      assertEquals(BlockTransport.check(block.header, raw), Right(block))
      assertEquals(FetchedBlockIntegrity.check(block.header, raw).map(_ => ()), Right(()))
      assertEquals(FetchedBlockIntegrity.fetched(block.header, raw), Right(block))
    }
  }

  test("original mainnet Byron transaction and large-address bodies pass native transport checks") {
    val rawBlocks = Vector(
      "fixtures/mainnet/byron-tx-blocks.hex",
      "fixtures/mainnet/byron-large-address-block.hex"
    ).flatMap(path => Files.readString(Path.of(path)).linesIterator.filter(_.nonEmpty).toVector)
    assertEquals(rawBlocks.size, 4)
    rawBlocks.foreach { hex =>
      val raw = Bytes.fromHex(hex).fold(e => fail(e.message), identity)
      val block = Block.decode(raw, BigInt(21600)).fold(e => fail(e.message), identity)
      assertEquals(BlockTransport.check(block.header, raw), Right(block))
    }
  }

  test(
    "seeding gives the check's metadata for every reference block, decoding a body only in Dijkstra"
  ) {
    originals.foreach { (block, raw) =>
      val header = block.header
      val ref = BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)
      val recovered = ReceivedBlockRecovery
        .checked(ref, raw, epochSlots)
        .fold(error => fail(error.message), identity)
      assertEquals(
        ReceivedBlockRecovery.seeded(raw, epochSlots),
        Right(recovered.metadata),
        s"a ${header.era} block is seeded from its header with what the check builds"
      )
    }
    val devnet = Files
      .readAllLines(Path.of("fixtures/dijkstra-devnet/blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.trim.nonEmpty)
      .map(_.split('\t'))
    val dijkstra = devnet
      .filter(_(0) == "8")
      .map(row => Bytes.fromHex(row(4)).fold(e => fail(e.message), identity))
    assert(dijkstra.nonEmpty, "the devnet chain reaches Dijkstra")
    dijkstra.foreach { raw =>
      val block = Block.decode(raw, epochSlots).fold(e => fail(e.message), identity)
      val seeded =
        ReceivedBlockRecovery.seeded(raw, epochSlots).fold(e => fail(e.message), identity)
      assertEquals(seeded.header, block.header)
      assertEquals(
        seeded.leios,
        LeiosBlockInfo.of(block),
        "a Dijkstra block's Leios fields are read from its decoded body"
      )
    }
    // the devnet's Dijkstra blocks carry no certificate: block 64,850 of the public Leios testnet
    // (`certifying`, fixtures/leios/README.md) carries one, so the seeded certificate is checked
    // when it is not `Absent` too
    val certifying = Files
      .readAllLines(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
      .asScala
      .toVector
      .map(_.split('\t'))
      .find(_(0) == "certifying")
      .map(row => Bytes.fromHex(row(5)).fold(e => fail(e.message), identity))
      .getOrElse(fail("no certifying block in the Leios testnet's blocks"))
    val certified = Block.decode(certifying, epochSlots).fold(e => fail(e.message), identity)
    val seededCertified =
      ReceivedBlockRecovery.seeded(certifying, epochSlots).fold(e => fail(e.message), identity)
    assertEquals(seededCertified.header, certified.header)
    assertEquals(
      seededCertified.leios.cert,
      LeiosCert.Carried,
      "a Dijkstra block that carries a certificate is seeded as carrying one"
    )
    assertEquals(
      seededCertified.leios,
      LeiosBlockInfo.of(certified),
      "and with the announcement its header makes"
    )
  }

  test(
    "the received log's index reads a testnet block's certificate and announcement from its header, as the body has them"
  ) {
    // `extractBlockInfo` (ouroboros-consensus 2416493b `Storage/VolatileDB/Impl/Parser.hs:119-140`):
    // biHasLeiosCert from the body, biLeiosAnnouncedEb from the header; the index reads both from
    // the header, whose flag the transport check holds to the body
    val rows = Files
      .readAllLines(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
      .asScala
      .toVector
      .map(_.split('\t'))
    def raw(label: String) = rows
      .find(_(0) == label)
      .map(row => Bytes.fromHex(row(5)).fold(e => fail(e.message), identity))
      .getOrElse(fail(s"no $label block in the Leios testnet's blocks"))
    Vector("certifying", "announcing-with-txs", "block-8562").foreach { label =>
      val block = Block.decode(raw(label), epochSlots).fold(e => fail(e.message), identity)
      val fields = xyz.kd5ujc.scarab.storage.ChainStorage
        .fieldsOf(epochSlots)(raw(label))
        .getOrElse(fail(s"$label: no fields"))
      val info = LeiosBlockInfo.of(block)
      assertEquals(fields.cert, info.cert, s"$label: the certificate as the body has it")
      assertEquals(fields.announced.map(_.ebHash), info.announced, s"$label: the announcement")
      assertEquals(
        fields.predecessor,
        block.header.predecessor.fold(xyz.kd5ujc.scarab.storage.ReceivedBlocks.Predecessor.Genesis)(
          xyz.kd5ujc.scarab.storage.ReceivedBlocks.Predecessor.Block(_)
        ),
        s"$label: the predecessor"
      )
    }
    assertEquals(
      xyz.kd5ujc.scarab.storage.ChainStorage.fieldsOf(epochSlots)(raw("certifying")).map(_.cert),
      Some(LeiosCert.Carried)
    )
    assert(
      xyz.kd5ujc.scarab.storage.ChainStorage
        .fieldsOf(epochSlots)(raw("announcing-with-txs"))
        .exists(_.announced.isDefined),
      "the announcing block's announcement is indexed"
    )
  }

  test("restart recovery verifies original bytes and every persisted reference field") {
    val (block, raw) = originals.find(_._1.header.isBoundary).getOrElse(fail("no Byron EBB"))
    val header = block.header
    val ref = BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)
    val recovered = ReceivedBlockRecovery
      .checked(ref, raw, epochSlots)
      .fold(error => fail(error.message), identity)
    assertEquals(recovered.header, header)
    assertEquals(recovered.block, raw)
    assertEquals(
      ReceivedBlockRecovery.seeded(raw, epochSlots),
      Right(recovered.metadata),
      "seeding builds from the header alone what the check builds"
    )
    val changed = Vector(
      ref.copy(slot = ref.slot + 1),
      ref.copy(hash = Bytes(Vector.fill(32)(0.toByte))),
      ref.copy(blockNo = ref.blockNo + 1),
      ref.copy(boundary = !ref.boundary)
    )
    changed.foreach { wrong =>
      assertEquals(
        ReceivedBlockRecovery.checked(wrong, raw, epochSlots),
        Left(
          StorageError.Corrupt(
            "received block metadata",
            ReceivedBlockRecovery.Problem.MetadataMismatch(wrong, ref)
          )
        )
      )
    }
    assert(ReceivedBlockRecovery.checked(ref, Bytes(Vector(0xff.toByte)), epochSlots) match {
      case Left(
            StorageError
              .Corrupt(_, ChainError.Decode(DecodeField.Block, LedgerDecodeError.Syntax(_)))
          ) =>
        true
      case _ => false
    })
    ReceivedBlockRecovery.seeded(Bytes(Vector(0xff.toByte)), epochSlots) match
      case Left(StorageError.Corrupt(_, _: ChainError)) => ()
      case other =>
        fail(s"bytes that are no block are not refused as a block that does not decode: $other")
  }

  for era <- Era.values.filterNot(e => e == Era.Byron || e == Era.Dijkstra) do
    test(s"$era declared-size-only failure remains semantic, not a transport body-hash failure") {
      val (block, raw) = originals.find(_._1.era == era).getOrElse(fail(s"missing $era"))
      val header = block.header match
        case h: Header.Shelley => h
        case _                 => fail(s"expected Shelley-based header for $era")
      val signed = array(array(parts(raw)(0))(0))
      val size = signed(if era.usesTPraos then 7 else 6)
      val changed = replace(raw, size, encoded(Value.UInt(header.bodySize + 1)))
      val decoded = Block.decode(changed, epochSlots).fold(e => fail(e.message), identity)
      val declared = decoded.header match
        case h: Header.Shelley => h.bodySize
        case _                 => fail("changed fixture era")
      assertEquals(declared, header.bodySize + 1)
      assertEquals(BlockTransport.check(decoded.header, changed), Right(decoded))
      // The signed header was deliberately changed; this is a transport-boundary test, not
      // evidence that the altered signature or the declared size passes ledger admission.
      assertNotEquals(decoded.header.raw, header.raw)
    }

  test("different original witness-container bytes fail the hash before semantic forgiveness") {
    val (block, raw) = originals
      .find { (block, raw) =>
        block.era == Era.Shelley && array(parts(raw)(2)).isEmpty
      }
      .getOrElse(fail("missing empty Shelley witness container"))
    val witnesses = parts(raw)(2)
    val changed = replace(raw, witnesses, alternateEmpty(witnesses))
    val decoded = Block.decode(changed, epochSlots).fold(e => fail(e.message), identity)
    assertEquals(decoded.header.raw, block.header.raw)
    BlockTransport.check(block.header, changed) match
      case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
      case other => fail(s"body commitment mismatch entered semantic admission: $other")
  }

  test("a hash-committed malformed transaction fails transport before tentative forgiveness") {
    val (_, raw) = originals
      .find { (block, bytes) =>
        block.era == Era.Babbage && array(parts(bytes)(1)).nonEmpty
      }
      .getOrElse(fail("missing nonempty Babbage block"))
    val changedBody = replace(raw, array(parts(raw)(1)).head, encoded(Value.UInt(0)))
    val decodedBody = Block.decode(changedBody, epochSlots).fold(e => fail(e.message), identity)
    val hash = decodedBody match
      case block: Block.Shelley => block.bodyHash
      case _                    => fail("expected Babbage block")
    val bodyHashField = array(array(parts(changedBody)(0))(0))(7)
    val changed = replace(changedBody, bodyHashField, encoded(Value.ByteString(hash)))
    val decoded = Block.decode(changed, epochSlots).fold(e => fail(e.message), identity)
    BlockTransport.check(decoded.header, changed) match
      case Left(BlockTransportError.TransactionDecode(_, _)) => ()
      case other => fail(s"malformed transaction entered semantic admission: $other")
    // The altered signed header is used only to distinguish decoding from commitment failure.
    // No signature or ledger-admission claim is made for this malformed fixture.
  }

  test("Byron main delegation proof is a transport check over original payload bytes") {
    val (block, raw) = originals
      .find { (block, _) => block.era == Era.Byron && !block.header.isBoundary }
      .getOrElse(fail("missing Byron main block"))
    val delegationProof = array(array(parts(raw)(0))(2))(2)
    val changedHash = delegationProof.value match
      case Value.ByteString(value) => Bytes(value.value.map(b => (b ^ 1).toByte))
      case other                   => fail(s"expected delegation hash, got $other")
    val changed = replace(raw, delegationProof, encoded(Value.ByteString(changedHash)))
    val decoded = Block.decode(changed, epochSlots).fold(e => fail(e.message), identity)
    assertEquals(parts(changed)(1).original, parts(raw)(1).original)
    assertNotEquals(decoded.header.raw, block.header.raw)
    // Changing the header proof leaves the body natively decodable. Like the size-only case,
    // this checks the transport predicate and makes no signature/admission claim.
    assertEquals(
      BlockTransport.check(decoded.header, changed),
      Left(
        BlockTransportError.ByronBodyProof(ByronError.ProofMismatch(ByronError.Proof.Delegation))
      )
    )
  }

  test("a session that names no build refuses a block of another era than announced for its era") {
    val conway = originals.find(_._1.era == Era.Conway).map(_._1).getOrElse(fail("no Conway"))
    val (raw, _) = leiosOnly
    val capture = Peer.Settings(
      SocketAddress(Ipv4Address.fromLong(0), port"3001"),
      magic = 164,
      byronEpochSlots = epochSlots
    )
    assertEquals(capture.readBlock(raw), ReferenceBuild.Leios)
    assertEquals(
      BlockTransport.check(conway.header, raw, capture.readBlock(raw)),
      Left(BlockTransportError.WrongEra(Era.Conway, Era.Dijkstra))
    )
    // a session of a node reads it as the node's build, whatever the tag
    ReferenceBuild.values.foreach(build =>
      assertEquals(capture.copy(referenceBuild = Some(build)).readBlock(raw), build)
    )
  }

  test("a different announced point or era and malformed input cannot reach ChainDB") {
    val (shelley, raw) = originals.find(_._1.era == Era.Shelley).getOrElse(fail("no Shelley"))
    val allegra = originals.find(_._1.era == Era.Allegra).map(_._1).getOrElse(fail("no Allegra"))
    assertEquals(
      BlockTransport.check(allegra.header, raw),
      Left(BlockTransportError.WrongEra(Era.Allegra, Era.Shelley))
    )
    val next = originals
      .find(b => b._1.era == Era.Shelley && b._1.header.point != shelley.header.point)
      .map(_._1)
      .getOrElse(fail("no distinct Shelley header"))
    assertEquals(
      BlockTransport.check(next.header, raw),
      Left(BlockTransportError.WrongHeader(next.header.point, shelley.header.point))
    )
    assert(BlockTransport.check(shelley.header, Bytes(Vector(0xff.toByte))) match {
      case Left(
            BlockTransportError.Decode(
              ChainError.Decode(DecodeField.Block, LedgerDecodeError.Syntax(_))
            )
          ) =>
        true
      case _ => false
    })
  }

  test(
    "ChainSync and BlockFetch agree on detached and indefinite Praos headers by ReferenceBuild"
  ) {
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val blockParts = parts(conwayRaw)
    val headerNode = blockParts(0)
    val headerOuter = array(headerNode)
    val bodyItems = array(headerOuter(0)).map(_.original).foldLeft(Bytes.empty)(_ ++ _)
    val kesBytes = headerOuter(1).original
    val detachedHeader =
      Bytes.wrap(Array(0x9f.toByte, 0xff.toByte, 0x9f.toByte, 0xff.toByte)) ++ bodyItems ++ kesBytes
    val indefStart = Bytes.wrap(Array(0x9f.toByte))
    val indefBreak = Bytes.wrap(Array(0xff.toByte))
    val indefHeader =
      indefStart ++ indefStart ++ bodyItems ++ indefBreak ++ kesBytes ++ indefBreak

    val conwayDetachedBlock = replace(conwayRaw, headerNode, detachedHeader)
    val conwayIndefBlock = replace(conwayRaw, headerNode, indefHeader)
    val outerTagNode = array(Cbor.decode(conwayRaw).fold(e => fail(e.message), identity))(0)
    val babbageDetachedBlock = replace(conwayDetachedBlock, outerTagNode, encoded(Value.UInt(6)))
    val babbageIndefBlock = replace(conwayIndefBlock, outerTagNode, encoded(Value.UInt(6)))

    List(
      (Era.Babbage, babbageDetachedBlock, babbageIndefBlock),
      (Era.Conway, conwayDetachedBlock, conwayIndefBlock)
    ).foreach { case (era, detachedBlock, indefBlock) =>
      // `RecD` records below version 12 in release 11.1, in 11.2 at 11.2.4 (cardano-protocol
      // 0.2.0.3, 526942ec) and in the Leios build (cardano-ledger df9c5805)
      List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach {
        build =>
          val detachedNtn = Header
            .fromNtN(NtNHeader(era, detachedHeader, None), BigInt(21600), build)
            .fold(e => fail(e.message), identity)
          assert(
            FetchedBlockIntegrity.check(detachedNtn, detachedBlock, build).isRight,
            s"$build rejected matching detached $era block"
          )
          assert(
            Header.fromNtN(NtNHeader(era, indefHeader, None), BigInt(21600), build).isLeft,
            s"$build read a non-empty indefinite-list $era header"
          )
          assert(
            ChainServer.headerOfBlock(BigInt(21600), build)(indefBlock).isLeft,
            s"$build read the header of a block with a non-empty indefinite-list $era header"
          )
      }
    }
  }

  test("Release 11.1 and 11.2 decode matching 2-element [header, DijkstraBlockBody] blocks") {
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val baseHeader = Block.decodeShelley(conwayRaw).fold(e => fail(e.message), _.header.raw)
    val headerOuter = array(Cbor.decode(baseHeader).fold(e => fail(e.message), identity))
    val bodyNodes = array(headerOuter(0))
    val kesBytes = headerOuter(1).original

    // Release 11.1 DijkstraBlockBodyRaw: [null, [], null, null] (4 elements)
    val body11_1 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x80.toByte, 0xf6.toByte, 0xf6.toByte))
    // Release 11.2 DijkstraBlockBodyRaw: [[], null, null] (3 elements)
    val body11_2 = Bytes.wrap(Array(0x83.toByte, 0x80.toByte, 0xf6.toByte, 0xf6.toByte))

    def headerBodyItems(bodyBytes: Bytes): Bytes =
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      (bodyNodes.take(6).map(_.original) ++ Vector(sizeNode, hashNode) ++ bodyNodes
        .drop(8)
        .map(_.original)).foldLeft(Bytes.empty)(_ ++ _)

    def definiteHeader(items: Bytes): Bytes =
      Bytes.wrap(Array(0x82.toByte, 0x8a.toByte)) ++ items ++ kesBytes
    def detachedHeader(items: Bytes): Bytes =
      Bytes.wrap(Array(0x9f.toByte, 0xff.toByte, 0x9f.toByte, 0xff.toByte)) ++ items ++ kesBytes
    def indefHeader(items: Bytes): Bytes =
      val start = Bytes.wrap(Array(0x9f.toByte))
      val brk = Bytes.wrap(Array(0xff.toByte))
      start ++ start ++ items ++ brk ++ kesBytes ++ brk
    def dijkstraEnvelope(headerBytes: Bytes, bodyBytes: Bytes): Bytes =
      Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++ headerBytes ++ bodyBytes

    val items11_1 = headerBodyItems(body11_1)
    val items11_2 = headerBodyItems(body11_2)

    List(definiteHeader(items11_1), detachedHeader(items11_1)).foreach { hBytes =>
      val ntnHeader = Header
        .fromNtN(NtNHeader(Era.Dijkstra, hBytes, None), BigInt(21600), ReferenceBuild.Release11_1)
        .fold(e => fail(e.message), identity)
      val rawBlock = dijkstraEnvelope(hBytes, body11_1)
      val checked = FetchedBlockIntegrity
        .check(ntnHeader, rawBlock, ReferenceBuild.Release11_1)
        .fold(e => fail(e.message), identity)
      assertEquals(checked.era, Era.Dijkstra)
      assertEquals(
        Block.decodeHeader(rawBlock, BigInt(21600), ReferenceBuild.Release11_1),
        Right(ntnHeader)
      )
    }
    // a fetched body no decoder reads and whose hash the header does not name: the hash is named
    List(
      (ReferenceBuild.Release11_1, items11_1, body11_1),
      (ReferenceBuild.Release11_2, items11_2, body11_2)
    ).foreach { (build, items, body) =>
      val hBytes = definiteHeader(items)
      val ntnHeader = Header
        .fromNtN(NtNHeader(Era.Dijkstra, hBytes, None), BigInt(21600), build)
        .fold(e => fail(e.message), identity)
      assert(
        FetchedBlockIntegrity
          .fetched(ntnHeader, dijkstraEnvelope(hBytes, body), build)
          .isRight,
        s"$build: the block itself"
      )
      val unread = dijkstraEnvelope(hBytes, encoded(Value.UInt(0)))
      assert(Block.decodeShelley(unread, build).isLeft, s"$build: the changed body decodes")
      FetchedBlockIntegrity.fetched(ntnHeader, unread, build) match
        case Left(
              PeerError.ProtocolProblem.FetchedBlockIntegrity(
                BlockTransportError.WrongBodyHash(_, _)
              )
            ) =>
          ()
        case other => fail(s"$build: expected WrongBodyHash, got $other")
    }
    val mismatch11_1Header = Header
      .fromNtN(
        NtNHeader(Era.Dijkstra, definiteHeader(items11_2), None),
        BigInt(21600),
        ReferenceBuild.Release11_1
      )
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(
        mismatch11_1Header,
        dijkstraEnvelope(definiteHeader(items11_2), body11_2),
        ReferenceBuild.Release11_1
      ) match
        case Left(PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.Decode(_))) =>
          true
        case _ => false
      ,
      "Release11_1 accepted 3-element DijkstraBlockBodyRaw"
    )

    List(definiteHeader(items11_2), indefHeader(items11_2)).foreach { hBytes =>
      val ntnHeader = Header
        .fromNtN(NtNHeader(Era.Dijkstra, hBytes, None), BigInt(21600), ReferenceBuild.Release11_2)
        .fold(e => fail(e.message), identity)
      val rawBlock = dijkstraEnvelope(hBytes, body11_2)
      val checked = FetchedBlockIntegrity
        .check(ntnHeader, rawBlock, ReferenceBuild.Release11_2)
        .fold(e => fail(e.message), identity)
      assertEquals(checked.era, Era.Dijkstra)
      assertEquals(
        Block.decodeHeader(rawBlock, BigInt(21600), ReferenceBuild.Release11_2),
        Right(ntnHeader)
      )
    }
    val mismatch11_2Header = Header
      .fromNtN(
        NtNHeader(Era.Dijkstra, definiteHeader(items11_1), None),
        BigInt(21600),
        ReferenceBuild.Release11_2
      )
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(
        mismatch11_2Header,
        dijkstraEnvelope(definiteHeader(items11_1), body11_1),
        ReferenceBuild.Release11_2
      ) match
        case Left(PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.Decode(_))) =>
          true
        case _ => false
      ,
      "Release11_2 accepted 4-element DijkstraBlockBodyRaw"
    )
    val detached11_2Header = Header
      .fromNtN(
        NtNHeader(Era.Dijkstra, detachedHeader(items11_2), None),
        BigInt(21600),
        ReferenceBuild.Release11_1
      )
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(
        detached11_2Header,
        dijkstraEnvelope(detachedHeader(items11_2), body11_2),
        ReferenceBuild.Release11_2
      ) match
        case Left(PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.Decode(_))) =>
          true
        case _ => false
      ,
      "Release11_2 accepted RecD detached header in Dijkstra block"
    )
    // at an explicit version below 12, 11.2 reads Praos header bodies with `RecD` (cardano-protocol
    // 0.2.0.3, 526942ec `Praos/BlockHeader.hs:207-248`): the detached header alone and inside its
    // block get the same verdict, at 11 and at 12
    val detachedBlock = dijkstraEnvelope(detachedHeader(items11_2), body11_2)
    List(DecoderVersion.high(Era.Conway) -> true, DecoderVersion.Dijkstra -> false).foreach {
      case (v, read) =>
        val alone = Header.fromRaw(
          Era.Dijkstra,
          detachedHeader(items11_2),
          v,
          ReferenceBuild.Release11_2
        )
        val inBlock = Block.decodeShelley(detachedBlock, _ => v, ReferenceBuild.Release11_2)
        assertEquals(alone.isRight, read, s"header alone at ${v.value}")
        assertEquals(inBlock.isRight, read, s"header in its block at ${v.value}")
    }
  }

  test(
    "an indefinite-outer-list Conway header is refused under Leios as under 11.1: by ChainSync, preparation, ledger read, relay and recovery"
  ) {
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val blockParts = parts(conwayRaw)
    val headerNode = blockParts(0)
    val headerOuter = array(headerNode)
    val bodyItems = array(headerOuter(0)).map(_.original).foldLeft(Bytes.empty)(_ ++ _)
    val kesBytes = headerOuter(1).original
    val indefStart = Bytes.wrap(Array(0x9f.toByte))
    val indefBreak = Bytes.wrap(Array(0xff.toByte))
    val indefHeader =
      indefStart ++ indefStart ++ bodyItems ++ indefBreak ++ kesBytes ++ indefBreak
    val conwayIndefBlock = replace(conwayRaw, headerNode, indefHeader)

    // below version 12 the Leios build reads a Praos header body with `RecD`, as the release
    // builds do (cardano-ledger df9c5805 `Cardano/Protocol/Praos/BlockHeader.hs:207-236`)
    List(
      ReferenceBuild.Release11_1 -> StateLayout.Node11_1,
      ReferenceBuild.Leios -> StateLayout.Leios
    ).foreach { case (build, layout) =>
      assert(
        Header.fromNtN(NtNHeader(Era.Conway, indefHeader, None), BigInt(21600), build).isLeft,
        s"$build: ChainSync"
      )
      assert(Prepared.decode(conwayIndefBlock, layout).isEmpty, s"$build: preparation")
      assert(ConwayBlock.read(conwayIndefBlock, layout).isLeft, s"$build: ledger read")
      assert(
        ChainServer.headerOfBlock(BigInt(21600), build)(conwayIndefBlock).isLeft,
        s"$build: relay"
      )
      assert(
        ReceivedBlockRecovery.seeded(conwayIndefBlock, BigInt(21600), build).isLeft,
        s"$build: recovery"
      )
    }
  }

  test(
    "CaptureMain defaults to unconfigured Peer.Settings so historical Dijkstra capture stays active"
  ) {
    val unconfigured = CaptureMain
      .parseOptions(
        List(
          "capture",
          "--peer",
          "127.0.0.1:3001",
          "--magic",
          "2",
          "--blocks",
          "1",
          "--out",
          "out.hex"
        )
      )
      .getOrElse(fail("failed to parse capture flags"))
    assertEquals(unconfigured.peerSettings.referenceBuild, None)

    val configured = CaptureMain
      .parseOptions(
        List(
          "capture",
          "--peer",
          "127.0.0.1:3001",
          "--magic",
          "2",
          "--blocks",
          "1",
          "--out",
          "out.hex",
          "--reference-build",
          "11.1"
        )
      )
      .getOrElse(fail("failed to parse capture flags with --reference-build"))
    assertEquals(configured.peerSettings.referenceBuild, Some(ReferenceBuild.Release11_1))

    // the capture dials with the ingress limits of the build it names
    def chainSync(settings: Peer.Settings) =
      val ingress = settings.network.mux.ingress
      (ingress.limit(Protocols.ChainSync, Mux.Role.Initiator), ingress.accounting)
    val release11_2 = CaptureMain
      .parseOptions(
        List(
          "capture",
          "--peer",
          "127.0.0.1:3001",
          "--magic",
          "2",
          "--blocks",
          "1",
          "--out",
          "out.hex",
          "--reference-build",
          "11.2"
        )
      )
      .getOrElse(fail("failed to parse capture flags with --reference-build 11.2"))
    assertEquals(chainSync(release11_2.peerSettings), (464640L, IngressLimits.Accounting.Framed))
    assertEquals(chainSync(unconfigured.peerSettings), (462000L, IngressLimits.Accounting.Payload))

    // and with its handshake: its version table and the newest version it has released
    def handshake(build: Option[ReferenceBuild]) =
      val network = configured.copy(referenceBuild = build).peerSettings.network
      (network.bundle, network.maxVersion)
    assertEquals(handshake(None), (HotBundle.Release, NtnVersion.V15))
    assertEquals(
      ReferenceBuild.values.toList.map(build => build -> handshake(Some(build))),
      List(
        ReferenceBuild.Release11_1 -> (HotBundle.Release, NtnVersion.V15),
        ReferenceBuild.Release11_2 -> (HotBundle.Release11_2, NtnVersion.V15),
        ReferenceBuild.Leios -> (HotBundle.Leios, NtnVersion.V15),
        ReferenceBuild.Release12_0 -> (HotBundle.Node12, NtnVersion.V16)
      )
    )
  }

  test(
    "Release 11.1 Dijkstra transactions reject Leios-only pool voting-key field while 11.2 accepts it"
  ) {
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val baseHeader = Block.decodeShelley(conwayRaw).fold(e => fail(e.message), _.header.raw)
    val headerOuter = array(Cbor.decode(baseHeader).fold(e => fail(e.message), identity))
    val bodyNodes = array(headerOuter(0))
    val kesBytes = headerOuter(1).original

    val opBytes = encoded(Value.ByteString(Bytes(Vector.fill(28)(0x11.toByte))))
    val vrfBytes = encoded(Value.ByteString(Bytes(Vector.fill(32)(0x22.toByte))))
    val pledgeBytes = encoded(Value.UInt(1000000L))
    val costBytes = encoded(Value.UInt(340000000L))
    val marginBytes = encoded(
      Value.Tag(
        30,
        Node(
          Value.Arr(Vector(Node(Value.UInt(1), Bytes.empty), Node(Value.UInt(2), Bytes.empty))),
          Bytes.empty
        )
      )
    )
    val rewardBytes =
      encoded(Value.ByteString(Bytes(Vector(0xe0.toByte) ++ Vector.fill(28)(0x33.toByte))))
    val ownersBytes = encoded(
      Value.Arr(Vector(Node(Value.ByteString(Bytes(Vector.fill(28)(0x44.toByte))), Bytes.empty)))
    )
    val relaysBytes = encoded(Value.Arr(Vector.empty))
    val nullBytes = encoded(Value.Null)

    // Release 11.1 StakePoolParams: 9 pool fields after tag 3 (`f649f975` StakePool.hs:578-589).
    val cert9 = Bytes.wrap(Array(0x8a.toByte, 0x03.toByte)) ++
      opBytes ++ vrfBytes ++ pledgeBytes ++ costBytes ++ marginBytes ++ rewardBytes ++ ownersBytes ++ relaysBytes ++ nullBytes
    // 11.2 / Leios StakePoolParams: optional voting-key null (`29a7d656` StakePool.hs:746-772).
    val cert10 = Bytes.wrap(Array(0x8b.toByte, 0x03.toByte)) ++
      opBytes ++ vrfBytes ++ nullBytes ++ pledgeBytes ++ costBytes ++ marginBytes ++ rewardBytes ++ ownersBytes ++ relaysBytes ++ nullBytes

    def txBodyForCert(certBytes: Bytes): Bytes =
      val inputs = encoded(
        Value.Arr(
          Vector(
            Node(
              Value.Arr(
                Vector(
                  Node(Value.ByteString(Bytes(Vector.fill(32)(0x01.toByte))), Bytes.empty),
                  Node(Value.UInt(0), Bytes.empty)
                )
              ),
              Bytes.empty
            )
          )
        )
      )
      val addr = Bytes(Vector(0x60.toByte) ++ Vector.fill(28)(0x05.toByte))
      val outputs = encoded(
        Value.Arr(
          Vector(
            Node(
              Value.Arr(
                Vector(
                  Node(Value.ByteString(addr), Bytes.empty),
                  Node(Value.UInt(1000000L), Bytes.empty)
                )
              ),
              Bytes.empty
            )
          )
        )
      )
      val fee = encoded(Value.UInt(200000L))
      Bytes.wrap(Array(0xa4.toByte, 0x00.toByte)) ++ inputs ++
        Bytes.wrap(Array(0x01.toByte)) ++ outputs ++
        Bytes.wrap(Array(0x02.toByte)) ++ fee ++
        Bytes.wrap(Array(0x04.toByte, 0x81.toByte)) ++ certBytes

    val emptyWits = encoded(Value.Map(Vector.empty))
    val tx9 = Bytes.wrap(Array(0x83.toByte)) ++ txBodyForCert(cert9) ++ emptyWits ++ nullBytes
    val tx10_11_1 =
      Bytes.wrap(Array(0x83.toByte)) ++ txBodyForCert(cert10) ++ emptyWits ++ nullBytes
    val tx10_11_2 =
      Bytes.wrap(Array(0x84.toByte)) ++ txBodyForCert(cert10) ++ emptyWits ++ nullBytes ++ encoded(
        Value.Bool(true)
      )

    val body11_1_valid =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x81.toByte)) ++ tx9 ++ nullBytes ++ nullBytes
    val body11_1_leiosSlot = Bytes.wrap(
      Array(0x84.toByte, 0xf6.toByte, 0x81.toByte)
    ) ++ tx10_11_1 ++ nullBytes ++ nullBytes
    val body11_2_leiosSlot =
      Bytes.wrap(Array(0x83.toByte, 0x81.toByte)) ++ tx10_11_2 ++ nullBytes ++ nullBytes

    def headerAndBlock(bodyBytes: Bytes): (Bytes, Bytes) =
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      val items = (bodyNodes.take(6).map(_.original) ++ Vector(sizeNode, hashNode) ++ bodyNodes
        .drop(8)
        .map(_.original)).foldLeft(Bytes.empty)(_ ++ _)
      val h = Bytes.wrap(Array(0x82.toByte, 0x8a.toByte)) ++ items ++ kesBytes
      val b = Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++ h ++ bodyBytes
      (h, b)

    val (h11_1_ok, b11_1_ok) = headerAndBlock(body11_1_valid)
    val ntn11_1_ok = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_1_ok, None), BigInt(21600), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(ntn11_1_ok, b11_1_ok, ReferenceBuild.Release11_1).isRight)

    val (h11_1_bad, b11_1_bad) = headerAndBlock(body11_1_leiosSlot)
    val ntn11_1_bad = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_1_bad, None), BigInt(21600), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(ntn11_1_bad, b11_1_bad, ReferenceBuild.Release11_1) match
        case Left(PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.Decode(_))) =>
          true
        case _ => false
      ,
      "Release11_1 accepted Leios-only nullable voting-key slot in StakePoolParams"
    )

    val (h11_2_ok, b11_2_ok) = headerAndBlock(body11_2_leiosSlot)
    val ntn11_2_ok = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_2_ok, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(ntn11_2_ok, b11_2_ok, ReferenceBuild.Release11_2).isRight
    )
  }

  test("Release 11.1 Dijkstra governance proposals reject key 43 while 11.2 accepts it") {
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val conwayHeader = parts(conwayRaw)(0)
    val headerParts = array(conwayHeader)
    val bodyNodes = array(headerParts(0))
    val kesBytes = headerParts(1).original

    def encoded(v: Value): Bytes =
      Cbor.encode(v).fold(e => fail(e.message), identity)

    val inputs = encoded(
      Value.Arr(
        Vector(
          Node(
            Value.Arr(
              Vector(
                Node(Value.ByteString(Bytes(Vector.fill(32)(0x01.toByte))), Bytes.empty),
                Node(Value.UInt(0), Bytes.empty)
              )
            ),
            Bytes.empty
          )
        )
      )
    )
    val addr = Bytes(Vector(0x60.toByte) ++ Vector.fill(28)(0x05.toByte))
    val outputs = encoded(
      Value.Arr(
        Vector(
          Node(
            Value.Arr(
              Vector(
                Node(Value.ByteString(addr), Bytes.empty),
                Node(Value.UInt(1000000L), Bytes.empty)
              )
            ),
            Bytes.empty
          )
        )
      )
    )
    val fee = encoded(Value.UInt(200000L))
    val nullBytes = encoded(Value.Null)
    val rewardAccount = Bytes(Vector(0xe0.toByte) ++ Vector.fill(28)(0x11.toByte))
    val anchor = Node(
      Value.Arr(
        Vector(
          Node(Value.Text("https://example.com"), Bytes.empty),
          Node(Value.ByteString(Bytes(Vector.fill(32)(0x22.toByte))), Bytes.empty)
        )
      ),
      Bytes.empty
    )
    val paramUpdate43 = Node(
      Value.Map(
        Vector(Node(Value.UInt(43), Bytes.empty) -> Node(Value.UInt(100), Bytes.empty))
      ),
      Bytes.empty
    )
    val govAction = Node(
      Value.Arr(
        Vector(
          Node(Value.UInt(0), Bytes.empty),
          Node(Value.Null, Bytes.empty),
          paramUpdate43,
          Node(Value.Null, Bytes.empty)
        )
      ),
      Bytes.empty
    )
    val proposal = encoded(
      Value.Arr(
        Vector(
          Node(Value.UInt(1000000L), Bytes.empty),
          Node(Value.ByteString(rewardAccount), Bytes.empty),
          govAction,
          anchor
        )
      )
    )
    val txBody =
      Bytes.wrap(Array(0xa4.toByte, 0x00.toByte)) ++ inputs ++
        Bytes.wrap(Array(0x01.toByte)) ++ outputs ++
        Bytes.wrap(Array(0x02.toByte)) ++ fee ++
        Bytes.wrap(Array(0x14.toByte, 0x81.toByte)) ++ proposal
    val emptyWits = encoded(Value.Map(Vector.empty))
    val tx11_1 = Bytes.wrap(Array(0x83.toByte)) ++ txBody ++ emptyWits ++ nullBytes
    val tx11_2 =
      Bytes.wrap(Array(0x84.toByte)) ++ txBody ++ emptyWits ++ nullBytes ++ encoded(
        Value.Bool(true)
      )
    val body11_1 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x81.toByte)) ++ tx11_1 ++ nullBytes ++ nullBytes
    val body11_2 =
      Bytes.wrap(Array(0x83.toByte, 0x81.toByte)) ++ tx11_2 ++ nullBytes ++ nullBytes

    def headerAndBlock(bodyBytes: Bytes): (Bytes, Bytes) =
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      val items = (bodyNodes.take(6).map(_.original) ++ Vector(sizeNode, hashNode) ++ bodyNodes
        .drop(8)
        .map(_.original)).foldLeft(Bytes.empty)(_ ++ _)
      val h = Bytes.wrap(Array(0x82.toByte, 0x8a.toByte)) ++ items ++ kesBytes
      val b = Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++ h ++ bodyBytes
      (h, b)

    val (h11_1, b11_1) = headerAndBlock(body11_1)
    val ntn11_1 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_1, None), BigInt(21600), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)
    assertEquals(
      FetchedBlockIntegrity.check(ntn11_1, b11_1, ReferenceBuild.Release11_1),
      Left(
        PeerError.ProtocolProblem.FetchedBlockIntegrity(
          BlockTransportError.Decode(
            ChainError.Decode(
              DecodeField.Transaction,
              LedgerDecodeError.UnknownKey(DecodeField.ParameterUpdate, 43)
            )
          )
        )
      )
    )

    val (h11_2, b11_2) = headerAndBlock(body11_2)
    val ntn11_2 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_2, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(ntn11_2, b11_2, ReferenceBuild.Release11_2).isRight)

    // Paired check: chunked proposal anchor URL (`048b78d2` `Decoder.hs:1614-1616`) fails 11.1 and passes 11.2.
    val chunkedUrl =
      Bytes.fromHex("7f656874747073673a2f2f612e636fff").getOrElse(fail("chunked url hex"))
    val chunkedAnchor =
      Bytes.wrap(Array(0x82.toByte)) ++ chunkedUrl ++ encoded(
        Value.ByteString(Bytes(Vector.fill(32)(0x22.toByte)))
      )
    val infoProposal = Bytes.wrap(Array(0x84.toByte)) ++
      encoded(Value.UInt(1000000L)) ++
      encoded(Value.ByteString(rewardAccount)) ++
      encoded(Value.Arr(Vector(Node(Value.UInt(6), Bytes.empty)))) ++
      chunkedAnchor
    val chunkedTxBody =
      Bytes.wrap(Array(0xa4.toByte, 0x00.toByte)) ++ inputs ++
        Bytes.wrap(Array(0x01.toByte)) ++ outputs ++
        Bytes.wrap(Array(0x02.toByte)) ++ fee ++
        Bytes.wrap(Array(0x14.toByte, 0x81.toByte)) ++ infoProposal
    val chunkedTx11_1 = Bytes.wrap(Array(0x83.toByte)) ++ chunkedTxBody ++ emptyWits ++ nullBytes
    val chunkedTx11_2 =
      Bytes.wrap(Array(0x84.toByte)) ++ chunkedTxBody ++ emptyWits ++ nullBytes ++ encoded(
        Value.Bool(true)
      )
    val chunkedBody11_1 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x81.toByte)) ++
        chunkedTx11_1 ++ nullBytes ++ nullBytes
    val chunkedBody11_2 =
      Bytes.wrap(Array(0x83.toByte, 0x81.toByte)) ++ chunkedTx11_2 ++ nullBytes ++ nullBytes
    val (ch11_1, cb11_1) = headerAndBlock(chunkedBody11_1)
    val cntn11_1 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, ch11_1, None), BigInt(21600), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)
    assertEquals(
      FetchedBlockIntegrity.check(cntn11_1, cb11_1, ReferenceBuild.Release11_1),
      Left(
        PeerError.ProtocolProblem.FetchedBlockIntegrity(
          BlockTransportError.Decode(
            ChainError.Decode(
              DecodeField.Transaction,
              LedgerDecodeError.IndefiniteLength(DecodeField.AnchorUrl)
            )
          )
        )
      )
    )
    val (ch11_2, cb11_2) = headerAndBlock(chunkedBody11_2)
    val cntn11_2 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, ch11_2, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(cntn11_2, cb11_2, ReferenceBuild.Release11_2).isRight)

    // P2 #1: Release 11.1 witness sets end at key 7 (reject key 8 Plutus V4), while 11.2 accepts key 8.
    val minimalTxBody =
      Bytes.wrap(Array(0xa3.toByte, 0x00.toByte)) ++ inputs ++
        Bytes.wrap(Array(0x01.toByte)) ++ outputs ++
        Bytes.wrap(Array(0x02.toByte)) ++ fee
    val v4Wits = Bytes.fromHex("a10881424e00").getOrElse(fail("v4 wits hex"))
    val v4Tx11_1 = Bytes.wrap(Array(0x83.toByte)) ++ minimalTxBody ++ v4Wits ++ nullBytes
    val v4Tx11_2 =
      Bytes.wrap(Array(0x84.toByte)) ++ minimalTxBody ++ v4Wits ++ nullBytes ++ encoded(
        Value.Bool(true)
      )
    val v4Body11_1 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x81.toByte)) ++ v4Tx11_1 ++ nullBytes ++ nullBytes
    val v4Body11_2 =
      Bytes.wrap(Array(0x83.toByte, 0x81.toByte)) ++ v4Tx11_2 ++ nullBytes ++ nullBytes
    val (v4h11_1, v4b11_1) = headerAndBlock(v4Body11_1)
    val v4Ntn11_1 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, v4h11_1, None), BigInt(21600), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)
    assertEquals(
      FetchedBlockIntegrity.check(v4Ntn11_1, v4b11_1, ReferenceBuild.Release11_1),
      Left(
        PeerError.ProtocolProblem.FetchedBlockIntegrity(
          BlockTransportError.Decode(
            ChainError.Decode(
              DecodeField.Transaction,
              LedgerDecodeError.UnknownKey(DecodeField.WitnessSet, 8)
            )
          )
        )
      )
    )
    val (v4h11_2, v4b11_2) = headerAndBlock(v4Body11_2)
    val v4Ntn11_2 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, v4h11_2, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(v4Ntn11_2, v4b11_2, ReferenceBuild.Release11_2).isRight)

    // P2 #2: Release 11.1 key-5 redeemer value `[data, exUnits]` rejects indefinite lists while 11.2 accepts them.
    val indefRedeemersWits =
      Bytes.fromHex("a105a18200009f0082186418c8ff").getOrElse(fail("indef redeemer hex"))
    val rdTx11_1 =
      Bytes.wrap(Array(0x83.toByte)) ++ minimalTxBody ++ indefRedeemersWits ++ nullBytes
    val rdTx11_2 =
      Bytes.wrap(Array(0x84.toByte)) ++ minimalTxBody ++ indefRedeemersWits ++ nullBytes ++ encoded(
        Value.Bool(true)
      )
    val rdBody11_1 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x81.toByte)) ++ rdTx11_1 ++ nullBytes ++ nullBytes
    val rdBody11_2 =
      Bytes.wrap(Array(0x83.toByte, 0x81.toByte)) ++ rdTx11_2 ++ nullBytes ++ nullBytes
    val (rdh11_1, rdb11_1) = headerAndBlock(rdBody11_1)
    val rdNtn11_1 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, rdh11_1, None), BigInt(21600), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)
    assertEquals(
      FetchedBlockIntegrity.check(rdNtn11_1, rdb11_1, ReferenceBuild.Release11_1),
      Left(
        PeerError.ProtocolProblem.FetchedBlockIntegrity(
          BlockTransportError.Decode(
            ChainError.Decode(
              DecodeField.Transaction,
              LedgerDecodeError.IndefiniteLength(DecodeField.RedeemerValue)
            )
          )
        )
      )
    )
    val (rdh11_2, rdb11_2) = headerAndBlock(rdBody11_2)
    val rdNtn11_2 = Header
      .fromNtN(NtNHeader(Era.Dijkstra, rdh11_2, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(rdNtn11_2, rdb11_2, ReferenceBuild.Release11_2).isRight)
  }

  test(
    "Release 11.1 accepts 8193-byte LeiosCert signers while 11.2 and Leios enforce the 8192-byte cap"
  ) {
    val testnet = Files
      .readAllLines(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
      .asScala
      .drop(1)
      .map { line =>
        val cols = line.split('\t')
        cols(0) -> Bytes.fromHex(cols(5)).fold(e => fail(e.message), identity)
      }
      .toMap
    val certifyingRaw = testnet("certifying")
    val certifyingRoot = array(Cbor.decode(certifyingRaw).fold(e => fail(e.message), identity))
    val certifyingBlockParts = array(certifyingRoot(1))
    val certifyingHeaderRaw = certifyingBlockParts(0).original
    val certifyingBodyParts = array(certifyingBlockParts(1))
    val validSigNode = array(certifyingBodyParts(1))(1)
    val validSigBytes = validSigNode.original

    val signers8192 = encoded(Value.ByteString(Bytes(Vector.fill(8192)(0x00.toByte))))
    val signers8193 = encoded(Value.ByteString(Bytes(Vector.fill(8193)(0x00.toByte))))
    val cert8192 = Bytes.wrap(Array(0x82.toByte)) ++ signers8192 ++ validSigBytes
    val cert8193 = Bytes.wrap(Array(0x82.toByte)) ++ signers8193 ++ validSigBytes

    // Check release 11.1 and 11.2 on 10-field Praos header + DijkstraBlockBody
    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val baseHeader = Block.decodeShelley(conwayRaw).fold(e => fail(e.message), _.header.raw)
    val headerOuter = array(Cbor.decode(baseHeader).fold(e => fail(e.message), identity))
    val bodyNodes = array(headerOuter(0))
    val kesBytes = headerOuter(1).original

    def releaseHeaderAndBlock(bodyBytes: Bytes): (Bytes, Bytes) =
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      val items = (bodyNodes.take(6).map(_.original) ++ Vector(sizeNode, hashNode) ++ bodyNodes
        .drop(8)
        .map(_.original)).foldLeft(Bytes.empty)(_ ++ _)
      val h = Bytes.wrap(Array(0x82.toByte, 0x8a.toByte)) ++ items ++ kesBytes
      val b = Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++ h ++ bodyBytes
      (h, b)

    val rel11_1_8192 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x80.toByte)) ++ cert8192 ++ Bytes.wrap(
        Array(0xf6.toByte)
      )
    val rel11_1_8193 =
      Bytes.wrap(Array(0x84.toByte, 0xf6.toByte, 0x80.toByte)) ++ cert8193 ++ Bytes.wrap(
        Array(0xf6.toByte)
      )
    List(rel11_1_8192, rel11_1_8193).foreach { bodyBytes =>
      val (h, b) = releaseHeaderAndBlock(bodyBytes)
      val announced = Header
        .fromNtN(NtNHeader(Era.Dijkstra, h, None), BigInt(21600), ReferenceBuild.Release11_1)
        .fold(e => fail(e.message), identity)
      assert(FetchedBlockIntegrity.check(announced, b, ReferenceBuild.Release11_1).isRight)
    }

    val rel11_2_8192 =
      Bytes.wrap(Array(0x83.toByte, 0x80.toByte)) ++ cert8192 ++ Bytes.wrap(Array(0xf6.toByte))
    val rel11_2_8193 =
      Bytes.wrap(Array(0x83.toByte, 0x80.toByte)) ++ cert8193 ++ Bytes.wrap(Array(0xf6.toByte))
    val (h11_2_ok, b11_2_ok) = releaseHeaderAndBlock(rel11_2_8192)
    val ntn11_2_ok = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_2_ok, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(ntn11_2_ok, b11_2_ok, ReferenceBuild.Release11_2).isRight)

    val (h11_2_over, b11_2_over) = releaseHeaderAndBlock(rel11_2_8193)
    val ntn11_2_over = Header
      .fromNtN(NtNHeader(Era.Dijkstra, h11_2_over, None), BigInt(21600), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(ntn11_2_over, b11_2_over, ReferenceBuild.Release11_2) match
        case Left(PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.Decode(_))) =>
          true
        case _ => false
    )

    // And under Leios (`LeiosBlock`): 8192 accepted, 8193 refused.
    val leiosOuter = array(Cbor.decode(certifyingHeaderRaw).fold(e => fail(e.message), identity))
    val leiosBodyNodes = array(leiosOuter(0))
    def leiosHeaderAndBlock(bodyBytes: Bytes): (Bytes, Bytes) =
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      val items =
        (leiosBodyNodes.take(6).map(_.original) ++ Vector(sizeNode, hashNode) ++ leiosBodyNodes
          .drop(8)
          .map(_.original)).foldLeft(Bytes.empty)(_ ++ _)
      val h = Bytes.wrap(Array(0x82.toByte, 0x8c.toByte)) ++ items ++ leiosOuter(1).original
      val b = Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++ h ++ bodyBytes
      (h, b)

    val (lhOk, lbOk) = leiosHeaderAndBlock(rel11_2_8192)
    val lAnnouncedOk = Header
      .fromNtN(NtNHeader(Era.Dijkstra, lhOk, None), BigInt(21600), ReferenceBuild.Leios)
      .fold(e => fail(e.message), identity)
    assert(FetchedBlockIntegrity.check(lAnnouncedOk, lbOk, ReferenceBuild.Leios).isRight)

    val (lhOver, lbOver) = leiosHeaderAndBlock(rel11_2_8193)
    val lAnnouncedOver = Header
      .fromNtN(NtNHeader(Era.Dijkstra, lhOver, None), BigInt(21600), ReferenceBuild.Leios)
      .fold(e => fail(e.message), identity)
    assert(
      FetchedBlockIntegrity.check(lAnnouncedOver, lbOver, ReferenceBuild.Leios) match
        case Left(PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.Decode(_))) =>
          true
        case _ => false
    )
  }

  test(
    "a block only the Leios build reads survives MempoolSync target, volatile resume and immutable replay"
  ) {
    val (leiosOnlyBlock, leiosOnlyHeader) = leiosOnly
    val announced = Header
      .fromNtN(NtNHeader(Era.Dijkstra, leiosOnlyHeader, None), BigInt(21600), ReferenceBuild.Leios)
      .fold(e => fail(e.message), identity)
    val ref = BlockRef(announced.slot, announced.hash, announced.blockNo, announced.isBoundary)
    // the release builds read a Dijkstra header as Praos's 10 fields; the Leios header has 12
    val rel11_1Refusal: ChainError =
      ChainError.Decode(
        DecodeField.Header,
        LedgerDecodeError.ArrayLength(DecodeField.Header, 10, 12)
      )
    assertEquals(
      Header.fromNtN(
        NtNHeader(Era.Dijkstra, leiosOnlyHeader, None),
        BigInt(21600),
        ReferenceBuild.Release11_1
      ),
      Left(rel11_1Refusal)
    )

    val setup = NodeSetup
      .fromDirectory(ReferenceBuild.Release11_1)(Path.of("fixtures/eras/genesis"))
      .fold(e => fail(e.message), identity)
    val transition = setup.praos.forks.transition(setup.geometry.k)

    given SnapshotFormat[IO, Unit] = new SnapshotFormat[IO, Unit]:
      def encode(s: StateSnapshot[Unit]): IO[Either[SnapshotRefusal, Array[Byte]]] =
        IO.pure(Right(Array.emptyByteArray))
      def decode(bytes: Array[Byte]): IO[Either[StorageError, StateSnapshot[Unit]]] =
        IO.pure(Right(StateSnapshot(None, (), CheckpointBinding.Unbacked)))

    def recordingRules(seen: Ref[IO, Vector[Bytes]]): BlockRules[IO, Unit] =
      new BlockRules[IO, Unit]:
        def apply(state: Unit, header: Header, raw: Bytes)(using
            Raise[IO, ValidationError],
            Raise[IO, StorageError],
            Raise[IO, ChainError]
        ): IO[Unit] = seen.update(_ :+ header.hash)

    val noEvents: StorageEvents[IO] = _ => IO.unit
    val leiosConfig = StorageTestKit.Opening(
      snapshotPolicy = SnapshotPolicy.EverySlots(100000),
      byronEpochSlots = BigInt(21600),
      referenceBuild = ReferenceBuild.Leios
    )
    val rel11_1Config = leiosConfig.copy(referenceBuild = ReferenceBuild.Release11_1)

    for
      // 1. MempoolSync target (`Main.mempoolTarget`) decodes with `environment.globals.referenceBuild`.
      scheduling <- Scheduling.inline[IO]
      synced <- Ref.of[IO, Vector[Option[Bytes]]](Vector(None))
      chain = VolatileChain[MirrorState](
        10,
        Anchor(None, setup.mirrorStart),
        Vector(ref -> setup.mirrorStart),
        setup.origin
      )
      poolState = MempoolState.empty(Left(ConwayView.Unavailable.InByron), BigInt(-1), None)
      leiosEnv = MempoolEnv(
        setup.globals.copy(referenceBuild = ReferenceBuild.Leios),
        setup.geometry,
        ScarabEvaluator.default,
        ScarabEvaluator.defaultDecoder
      )
      rel11_1Env = leiosEnv.copy(globals =
        setup.globals.copy(referenceBuild = ReferenceBuild.Release11_1)
      )
      leiosTarget = Main.mempoolTarget(
        scheduling,
        BigInt(21600),
        transition,
        h => IO.pure(Option.when(h == ref.hash)(leiosOnlyBlock)),
        synced
      )(using Ask.const[IO, MempoolEnv](leiosEnv))
      leiosResult <- Handle
        .allow[NodeError](leiosTarget(poolState, chain).map(Right(_)))
        .rescue(e => IO.pure(Left(e)))
      _ <- IO(assert(leiosResult match
        case Right(Some(t)) => t.tipHash.contains(ref.hash)
        case other          => fail(s"MempoolTarget under Leios failed: $other")))

      syncedRel <- Ref.of[IO, Vector[Option[Bytes]]](Vector(None))
      relTarget = Main.mempoolTarget(
        scheduling,
        BigInt(21600),
        transition,
        h => IO.pure(Option.when(h == ref.hash)(leiosOnlyBlock)),
        syncedRel
      )(using Ask.const[IO, MempoolEnv](rel11_1Env))
      relResult <- Handle
        .allow[NodeError](relTarget(poolState, chain).map(Right(_)))
        .rescue(e => IO.pure(Left(e)))
      _ <- IO(
        assertEquals(
          relResult,
          Left(rel11_1Refusal)
        )
      )

      // 2. Volatile resume (`ChainStorage.open` + `ChainStorage.resume`) preserves the block without rollback.
      _ <- Fs2Files.forAsync[IO].tempDirectory.use { dir =>
        for
          _ <- Handle
            .allow[NodeError](
              VolatileStore
                .open[IO](dir / "volatile", leiosConfig.volatileFileBlocks)
                .use(_._1.append(ref, leiosOnlyBlock))
            )
            .rescue(e => IO(fail(e.message)))
          replayedVol <- Ref.of[IO, Vector[Bytes]](Vector.empty)
          reopenedRes <- Handle
            .allow[NodeError](
              StorageTestKit
                .opened[IO, Unit](
                  dir,
                  leiosConfig,
                  recordingRules(replayedVol),
                  (),
                  noEvents,
                  StateBacking.none[IO, Unit],
                  _ => IO.unit
                )(ReceivedBlockRecovery.startUp(BigInt(21600), ReferenceBuild.Leios))
                .use { recovered =>
                  for
                    _ <- recovered.received.put(ref, leiosOnlyBlock)
                    resumedLeios <- ChainStorage.resume[IO, Unit](
                      recovered,
                      10,
                      announced.prevHash,
                      recordingRules(replayedVol),
                      BigInt(21600),
                      noEvents,
                      _ => IO.unit,
                      AcquiredLeiosEbs.empty,
                      referenceBuild = ReferenceBuild.Leios
                    )
                    resumed11_1 <- ChainStorage.resume[IO, Unit](
                      recovered,
                      10,
                      announced.prevHash,
                      recordingRules(replayedVol),
                      BigInt(21600),
                      noEvents,
                      _ => IO.unit,
                      AcquiredLeiosEbs.empty,
                      referenceBuild = ReferenceBuild.Release11_1
                    )
                  yield (resumedLeios.map(_.ref), resumed11_1.map(_.ref))
                }
                .map(Right(_))
            )
            .rescue(e => IO.pure(Left(e)))
          _ <- IO(reopenedRes match
            case Right((leiosRefs, relRefs)) =>
              assertEquals(leiosRefs, Vector(ref))
              assertEquals(relRefs, Vector.empty)
            case Left(err) => fail(s"volatile resume failed: ${err.message}"))
        yield ()
      }

      // 3. Immutable replay (`ChainStorage.open` replaying from `ImmutableStore`) succeeds under Leios and fails under Release11_1.
      _ <- Fs2Files.forAsync[IO].tempDirectory.use { dir =>
        for
          _ <- Handle
            .allow[NodeError](
              FileImmutableStore
                .open[IO](dir / "immutable", leiosConfig.chunkSlots)
                .use(_._1.append(ref, leiosOnlyBlock))
            )
            .rescue(e => IO(fail(e.message)))
          replayedLeios <- Ref.of[IO, Vector[Bytes]](Vector.empty)
          okRes <- Handle
            .allow[NodeError](
              StorageTestKit
                .opened[IO, Unit](
                  dir,
                  leiosConfig,
                  recordingRules(replayedLeios),
                  (),
                  noEvents,
                  StateBacking.none[IO, Unit],
                  _ => IO.unit
                )(ReceivedBlockRecovery.startUp(BigInt(21600), ReferenceBuild.Leios))
                .use(r => replayedLeios.get.map(hs => Right((r.anchor, hs))))
            )
            .rescue(e => IO.pure(Left(e)))
          _ <- IO(okRes match
            case Right((anchor, hs)) =>
              assertEquals(anchor, Some(ref))
              assertEquals(hs, Vector(ref.hash))
            case Left(err) => fail(s"immutable replay under Leios failed: ${err.message}"))
          replayedRel <- Ref.of[IO, Vector[Bytes]](Vector.empty)
          _ <- Fs2Files.forAsync[IO].deleteRecursively(dir / "snapshots")
          badRes <- Handle
            .allow[NodeError](
              StorageTestKit
                .opened[IO, Unit](
                  dir,
                  rel11_1Config,
                  recordingRules(replayedRel),
                  (),
                  noEvents,
                  StateBacking.none[IO, Unit],
                  _ => IO.unit
                )(ReceivedBlockRecovery.startUp(BigInt(21600), ReferenceBuild.Release11_1))
                .use(_ => IO.pure(Right(())))
            )
            .rescue(e => IO.pure(Left(e)))
          _ <- IO(
            assertEquals(
              badRes,
              Left(rel11_1Refusal)
            )
          )
        yield ()
      }
    yield ()
  }

  test(
    "the copy's promotion, the open and its check preserve the active ReferenceBuild across " +
      "ChainStorage"
  ) {
    val (leiosOnlyBlock, leiosOnlyHeader) = leiosOnly
    val announced = Header
      .fromNtN(NtNHeader(Era.Dijkstra, leiosOnlyHeader, None), BigInt(21600), ReferenceBuild.Leios)
      .fold(e => fail(e.message), identity)
    val ref = BlockRef(announced.slot, announced.hash, announced.blockNo, announced.isBoundary)
    // the release builds read a Dijkstra header as Praos's 10 fields; the Leios header has 12
    val rel11_1Refusal: ChainError =
      ChainError.Decode(
        DecodeField.Header,
        LedgerDecodeError.ArrayLength(DecodeField.Header, 10, 12)
      )
    assertEquals(
      Header.fromNtN(
        NtNHeader(Era.Dijkstra, leiosOnlyHeader, None),
        BigInt(21600),
        ReferenceBuild.Release11_1
      ),
      Left(rel11_1Refusal)
    )

    assertEquals(
      LeiosBackground.Info
        .of(BigInt(21600), ReferenceBuild.Leios)(leiosOnlyBlock)
        .map(_.hash),
      Right(ref.hash)
    )
    assertEquals(
      LeiosBackground.Info.of(BigInt(21600), ReferenceBuild.Release11_1)(leiosOnlyBlock),
      Left(rel11_1Refusal)
    )

    given SnapshotFormat[IO, Unit] = new SnapshotFormat[IO, Unit]:
      def encode(s: StateSnapshot[Unit]): IO[Either[SnapshotRefusal, Array[Byte]]] =
        IO.pure(Right(Array.emptyByteArray))
      def decode(bytes: Array[Byte]): IO[Either[StorageError, StateSnapshot[Unit]]] =
        IO.pure(Right(StateSnapshot(None, (), CheckpointBinding.Unbacked)))

    val rules: BlockRules[IO, Unit] = new BlockRules[IO, Unit]:
      def apply(state: Unit, header: Header, raw: Bytes)(using
          Raise[IO, ValidationError],
          Raise[IO, StorageError],
          Raise[IO, ChainError]
      ): IO[Unit] = IO.unit

    val noEvents: StorageEvents[IO] = _ => IO.unit
    val leiosConfig = StorageTestKit.Opening(
      snapshotPolicy = SnapshotPolicy.EverySlots(100000),
      byronEpochSlots = BigInt(21600),
      referenceBuild = ReferenceBuild.Leios
    )

    Fs2Files.forAsync[IO].tempDirectory.use { dir =>
      for
        eventsPromoted <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
        // 1. The copy's promotion (`promoted`) and the reopen succeed under Leios.
        promoted <- LeiosStoreLocks
          .resource[IO]
          .flatMap(locks =>
            LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
          )
          .use { leios =>
            Handle
              .allow[NodeError](
                StorageTestKit
                  .opened[IO, Unit](
                    dir,
                    leiosConfig,
                    rules,
                    (),
                    e => eventsPromoted.update(_ :+ e),
                    StateBacking.none[IO, Unit],
                    _ => IO.unit,
                    leios = Some(leios)
                  )(ReceivedBlockRecovery.startUp(BigInt(21600), ReferenceBuild.Leios))
                  .use { recovered =>
                    for
                      _ <- VolatileStore
                        .open[IO](dir / "volatile", leiosConfig.volatileFileBlocks)
                        .use(_._1.append(ref, leiosOnlyBlock))
                      _ <- recovered.persistence
                        .extended(ref, leiosOnlyBlock, Vector(ref), Anchor(Some(ref), ()))
                      _ <- recovered.persistence.published
                      _ <- recovered.copied
                    yield ()
                  }
                  .map(Right(_))
              )
              .rescue(e => IO.pure(Left(e)))
          }
        _ <- IO(assertEquals(promoted, Right(())))
        promotedEvents <- eventsPromoted.get
        _ <- IO(
          assert(
            promotedEvents.exists {
              case StorageEvent.ScheduledGC(slot, _) => slot == ref.slot
              case _                                 => false
            },
            s"expected ScheduledGC(${ref.slot}) proving promotion returned, got $promotedEvents"
          )
        )
        _ <- Fs2Files.forAsync[IO].deleteRecursively(dir / "snapshots")
        reopenedLeios <- LeiosStoreLocks
          .resource[IO]
          .flatMap(locks =>
            LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
          )
          .use { leios =>
            Handle
              .allow[NodeError](
                StorageTestKit
                  .opened[IO, Unit](
                    dir,
                    leiosConfig,
                    rules,
                    (),
                    noEvents,
                    StateBacking.none[IO, Unit],
                    _ => IO.unit,
                    leios = Some(leios)
                  )(ReceivedBlockRecovery.startUp(BigInt(21600), ReferenceBuild.Leios))
                  .use(r => IO.pure(Right(r.anchor)))
              )
              .rescue(e => IO.pure(Left(e)))
          }
        _ <- IO(assertEquals(reopenedLeios, Right(Some(ref))))
        _ <- Fs2Files.forAsync[IO].deleteRecursively(dir / "snapshots")
        // 2. The open's check of each immutable block against the Leios store reads the block
        // under the active build: under Leios it reads this one, which carries no certificate,
        // and under Release11_1 it does not decode, so the block fails and the store is cut there
        checks <- LeiosStoreLocks
          .resource[IO]
          .flatMap(locks =>
            LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
          )
          .use { leios =>
            Vector(ReferenceBuild.Leios, ReferenceBuild.Release11_1).traverse(build =>
              Handle
                .allow[NodeError](
                  ChainStorage
                    .certifiesPromotedEb[IO](leios, BigInt(21600), build)
                    .apply(leiosOnlyBlock, leiosOnlyBlock)
                    .map(Right(_))
                )
                .rescue(e => IO.pure(Left(e)))
            )
          }
        _ <- IO(
          assertEquals(
            checks,
            Vector(Right(true), Right(false))
          )
        )
      yield ()
    }
  }

  /** A reader that counts the transactions it is given and refuses each. */
  private def counting: (
      java.util.concurrent.atomic.AtomicInteger,
      (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ) =
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    calls -> { (_, _, _) =>
      calls.incrementAndGet()
      Left(EraTxError.NotInEra(EraField.Update))
    }

  /** A block of `era` with a transaction, and its bytes: a captured one, or for Conway, whose
    * captured blocks have none, the captured header naming the hash of a body of one transaction.
    */
  private def withTransaction(era: Era): (Block, Bytes) =
    originals
      .find((b, bytes) => b.era == era && array(parts(bytes)(1)).nonEmpty)
      .orElse(Option.when(era == Era.Conway) {
        val body = SharedHashCodeInputs.datumsBody(
          (n, size) => Vector.fill(n)(Bytes(Vector.fill(size)(1.toByte))),
          1
        )
        val hash = Block.decode(body, epochSlots).fold(e => fail(e.message), identity) match
          case b: Block.Shelley => b.bodyHash
          case other            => fail(s"expected a Conway block, got $other")
        val field = array(array(parts(body)(0))(0))(7)
        val raw = replace(body, field, encoded(Value.ByteString(hash)))
        Block.decode(raw, epochSlots).fold(e => fail(e.message), identity) -> raw
      })
      .getOrElse(fail(s"no $era block with a transaction"))

  test("a fetched body that is not the header's is refused before a transaction is decoded") {
    val eras = Era.values.toVector.filterNot(e => e == Era.Byron || e == Era.Dijkstra)
    eras.foreach { era =>
      val (block, raw) = withTransaction(era)
      assertEquals(FetchedBlockIntegrity.fetched(block.header, raw), Right(block))
      // a body whose lists disagree, which the reading of its segments refuses: nothing of the
      // contents is read before the hash
      val uneven = replace(raw, parts(raw)(2), Bytes(Vector(0x80.toByte)))
      assert(Block.decode(uneven, epochSlots).isLeft, s"$era: the uneven body decodes")
      FetchedBlockIntegrity.fetched(block.header, uneven) match
        case Left(
              PeerError.ProtocolProblem.FetchedBlockIntegrity(
                BlockTransportError.WrongBodyHash(_, _)
              )
            ) =>
          ()
        case other => fail(s"$era: expected WrongBodyHash of the uneven body, got $other")
      // the first transaction's body replaced by an integer: undecodable, and another hash
      val changed = replace(raw, array(parts(raw)(1)).head, encoded(Value.UInt(0)))
      val (calls, readTx) = counting
      BlockTransport.fetchedWith(block.header, changed, readTx) match
        case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
        case other => fail(s"$era: expected WrongBodyHash, got $other")
      assertEquals(calls.get(), 0, s"$era: transactions decoded")
      // the body the header names is still read
      BlockTransport.fetchedWith(block.header, raw, readTx) match
        case Left(BlockTransportError.TransactionEraDecode(_, _)) => ()
        case other => fail(s"$era: expected the reader's refusal, got $other")
      assertEquals(calls.get(), 1, s"$era: the matching body's transactions")
    }
  }

  // the builds that decode a Dijkstra block as Leios has it: each named, not one read as the other
  Vector(ReferenceBuild.Leios, ReferenceBuild.Release12_0).foreach(build =>
    test(s"$build: a fetched Dijkstra body that is not the header's is refused undecoded") {
      val (raw, ntn) = leiosOnly
      val header = Block
        .decode(raw, epochSlots, build)
        .fold(e => fail(e.message), _.header)
      assertEquals(
        FetchedBlockIntegrity.fetched(header, raw, build).map(_.header),
        Right(header)
      )
      assertEquals(ntn, header.raw)
      // a body no decoder reads: only a check before the decode names its hash
      val changed = replace(raw, parts(raw)(1), encoded(Value.UInt(0)))
      assert(Block.decode(changed, epochSlots, build).isLeft)
      FetchedBlockIntegrity.fetched(header, changed, build) match
        case Left(
              PeerError.ProtocolProblem.FetchedBlockIntegrity(
                BlockTransportError.WrongBodyHash(_, _)
              )
            ) =>
          ()
        case other => fail(s"expected WrongBodyHash, got $other")
    }
  )

  test("the recovery of a stored block still tells an undecodable transaction from a wrong hash") {
    val (block, raw) = withTransaction(Era.Babbage)
    val ref =
      BlockRef(block.header.slot, block.header.hash, block.header.blockNo, block.header.isBoundary)
    val changed = replace(raw, array(parts(raw)(1)).head, encoded(Value.UInt(0)))
    ReceivedBlockRecovery.startUp(epochSlots)(ref, changed) match
      case Left(VolatileStore.Refusal.Undecodable(_)) => ()
      case other                                      => fail(s"expected Undecodable, got $other")
  }

  test(
    "local projection failures withhold judgment on fetch, local check and recovery without hiding body hash"
  ) {
    val (block, raw) = originals
      .find { (b, bytes) =>
        b.era == Era.Conway && array(parts(bytes)(1)).nonEmpty
      }
      .orElse(originals.find { (b, bytes) =>
        b.era == Era.Babbage && array(parts(bytes)(1)).nonEmpty
      })
      .getOrElse(fail("missing non-empty Conway or Babbage block"))
    val ref =
      BlockRef(block.header.slot, block.header.hash, block.header.blockNo, block.header.isBoundary)
    val projections: Vector[EraTxError] = Vector(
      EraTxError.WitnessDataReadAgain,
      EraTxError.Vocab(VocabError.OutOfRange(VocabError.Kind.EpochNo, BigInt(-1))),
      EraTxError.PParams(PParamsError.UnknownKey(999))
    )
    projections.foreach { cause =>
      val readTx: (
          Block.Transaction,
          Era,
          xyz.kd5ujc.scarab.protocol.StateLayout
      ) => Either[EraTxError, Unit] =
        (_, _, _) => Left(cause)
      assertEquals(BlockTransport.checkWith(block.header, raw, readTx), Right(block))
      assertEquals(BlockTransport.fetchedWith(block.header, raw, readTx), Right(block))
      assertEquals(FetchedBlockIntegrity.checkWith(block.header, raw, readTx), Right(block))
      assert(ReceivedBlockRecovery.checkedWith(ref, raw, epochSlots, readTx).isRight)
      assertEquals(ReceivedBlockRecovery.startUpWith(epochSlots, readTx)(ref, raw), Right(()))
    }

    val bodyHashField = array(array(parts(raw)(0))(0))(7)
    val badHashRaw = replace(
      raw,
      bodyHashField,
      encoded(Value.ByteString(Bytes(Vector.fill(32)(0xff.toByte))))
    )
    val badHashBlock = Block.decode(badHashRaw, epochSlots).fold(e => fail(e.message), identity)
    val badHashRef = BlockRef(
      badHashBlock.header.slot,
      badHashBlock.header.hash,
      badHashBlock.header.blockNo,
      badHashBlock.header.isBoundary
    )
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val projRead: (
        Block.Transaction,
        Era,
        xyz.kd5ujc.scarab.protocol.StateLayout
    ) => Either[EraTxError, Unit] = { (_, _, _) =>
      calls.incrementAndGet()
      Left(EraTxError.WitnessDataReadAgain)
    }
    BlockTransport.checkWith(badHashBlock.header, badHashRaw, projRead) match
      case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
      case other => fail(s"expected WrongBodyHash with projection reader, got $other")
    val afterTransport = calls.get()
    assert(afterTransport > 0, "projection tx reader did not run before body-hash check")
    FetchedBlockIntegrity.checkWith(badHashBlock.header, badHashRaw, projRead) match
      case Left(
            PeerError.ProtocolProblem.FetchedBlockIntegrity(BlockTransportError.WrongBodyHash(_, _))
          ) =>
        ()
      case other => fail(s"expected FetchedBlockIntegrity WrongBodyHash, got $other")
    assert(calls.get() > afterTransport, "projection tx reader did not run on the local check")
    val afterCheck = calls.get()
    BlockTransport.fetchedWith(badHashBlock.header, badHashRaw, projRead) match
      case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
      case other => fail(s"expected WrongBodyHash of the fetched block, got $other")
    assertEquals(calls.get(), afterCheck, "a fetched block's transaction was read before its hash")
    ReceivedBlockRecovery.checkedWith(badHashRef, badHashRaw, epochSlots, projRead) match
      case Left(
            StorageError.Corrupt(
              "received block transport",
              BlockTransportError.WrongBodyHash(_, _)
            )
          ) =>
        ()
      case other => fail(s"expected Corrupt WrongBodyHash on recovery, got $other")
    assert(calls.get() > afterCheck, "projection tx reader did not run on recovery")

    val eraFault: (
        Block.Transaction,
        Era,
        xyz.kd5ujc.scarab.protocol.StateLayout
    ) => Either[EraTxError, Unit] =
      (_, _, _) => Left(EraTxError.NotInEra(EraField.Update))
    BlockTransport.checkWith(block.header, raw, eraFault) match
      case Left(
            BlockTransportError.TransactionEraDecode(_, EraTxError.NotInEra(EraField.Update))
          ) =>
        ()
      case other => fail(s"expected TransactionEraDecode for era fault, got $other")
    assert(ReceivedBlockRecovery.checkedWith(ref, raw, epochSlots, eraFault).isLeft)
  }
