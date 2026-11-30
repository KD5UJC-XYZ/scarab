// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{Block, BlockTransport, BlockTransportError, Header}
import xyz.kd5ujc.scarab.ledger.byron.ByronError
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.consensus.{BlockRef, LeiosBlockInfo, LeiosCert}
import xyz.kd5ujc.scarab.ledger.{ChainError, StorageError}
import xyz.kd5ujc.scarab.ledger.DecodeField
import xyz.kd5ujc.scarab.ledger.LedgerDecodeError

class FetchedBlockIntegritySuite extends FunSuite:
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

  test("all 731 reference-adopted original bodies satisfy their exact announced headers") {
    assertEquals(originals.size, 731)
    // the node does not enter Dijkstra (#54)
    assertEquals(originals.map(_._1.era).toSet, Era.values.toSet - Era.Dijkstra)
    assert(originals.exists(_._1.header.isBoundary))
    originals.foreach { (block, raw) =>
      assertEquals(BlockTransport.check(block.header, raw), Right(block))
      assertEquals(FetchedBlockIntegrity.check(block.header, raw).map(_ => ()), Right(()))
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
