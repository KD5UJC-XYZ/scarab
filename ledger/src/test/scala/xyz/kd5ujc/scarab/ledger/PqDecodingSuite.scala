// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.{Files, Path}
import cats.syntax.either.*
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxow
import xyz.kd5ujc.scarab.ledger.era.{EraTx, TxLevel}
import xyz.kd5ujc.scarab.ledger.state.Dijkstra

/** A block and a transaction of a devnet of Dingo's post-quantum prototype (`fixtures/pq/dingo`,
  * provenance in `fixtures/pq/README.md`), as the decoders read them whatever the network's
  * setting.
  */
object PqFixtures:
  private def file(name: String): Bytes =
    Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/pq/dingo", name)))

  val block: Bytes = file("block-slot-75.cbor")
  val tx: Bytes = file("tx.cbor")

  /** What the devnet's nodes logged for them. */
  val blockHash = "f9f650a59f474893543d877fbf7d95535fc3bc46b2a7b5e9df7f6578b7dc975c"
  val txId = "2a92a282fd694788cbfc873e87a901109aad72a0517088b1273d26d28ee2cc27"

  /** The network's Shelley genesis: its hash, the nonce of epoch 0, and its `pqCrypto` seed. */
  val genesisHash = "135ab365c5e85bac46657edb678b0e7229ea82b4091d0e7846bd70ce77ccfaa7"
  val vrfParamsSeed = "64696e676f2d70712d6465766e65742d6c61762d706172616d732d7631000000"
  val slotsPerKesPeriod: BigInt = 100
  val maxKesEvolutions: BigInt = 62

  def header: Option[LeiosHeader] = LeiosBlock.dijkstraHeader(block).toOption.flatten

  /** The transaction in the form of four items an endorser block's closure brought it in. */
  def transaction: Either[xyz.kd5ujc.scarab.ledger.era.EraTxError, DijkstraTx[TxLevel.Top]] =
    Cbor
      .decode(tx, Cbor.Limits.Unbounded)
      .leftMap(e => xyz.kd5ujc.scarab.ledger.era.EraTxError.Decode(LedgerDecodeError.Syntax(e)))
      .flatMap(DijkstraTx.inBlock)

  /** The signature checks UTXOW asks of the transaction. */
  def witnessChecks(tx: DijkstraTx[TxLevel.Top]): Vector[WitnessCheck] =
    val t = summon[EraTx[Dijkstra]]
    ShelleyUtxow.verifiedWitsAsked[Dijkstra, TxLevel.Top](tx)(using t, t.bodyOf.top)

class PqDecodingSuite extends FunSuite:
  private def get[E, A](e: Either[E, A]): A = e.fold(why => fail(why.toString), identity)
  private def header: LeiosHeader = PqFixtures.header.getOrElse(fail("the header does not read"))

  private def scheme(bytes: Bytes): Option[(PqAlgorithm, PqKind)] =
    PqObject.parse(bytes).toOption.map(o => (o.algorithm, o.kind))

  test("the header: keys, signatures and the VRF certificate are objects, the hot key is not") {
    val h = header
    assertEquals(h.slot, BigInt(75))
    assertEquals(h.blockNo, BigInt(4))
    assertEquals(h.hash.hex, PqFixtures.blockHash)
    assertEquals(scheme(h.issuerVkey), Some((PqAlgorithm.FnDsa512, PqKind.PublicKey)))
    assertEquals(h.issuerVkey.size, 901)
    assertEquals(scheme(h.vrfVkey), Some((PqAlgorithm.LaV128Fs, PqKind.PublicKey)))
    assertEquals(h.vrfVkey.size, 6148)
    assertEquals(h.vrf.output.size, 128)
    assertEquals(scheme(h.vrf.proof), Some((PqAlgorithm.LaV128Fs, PqKind.VrfProof)))
    assertEquals(h.opCert.hotVkey.size, 32)
    assertEquals(scheme(h.opCert.sigma), Some((PqAlgorithm.FnDsa512, PqKind.Signature)))
    assertEquals(scheme(h.kesSignature), Some((PqAlgorithm.Sum6KesFnDsa512, PqKind.Signature)))
    assertEquals(h.kesSignature.size, 2784)
  }

  test("the block: its header, its Leios certificate and no transactions") {
    val b = get(LeiosBlock.decode(PqFixtures.block))
    assertEquals(b.header.hash.hex, PqFixtures.blockHash)
    assertEquals(b.transactionCount, 0)
    assert(b.leiosCertificate.isDefined)
  }

  test("the transaction: an ML-DSA-44 key witness of its body's hash") {
    val tx = get(PqFixtures.transaction)
    assertEquals(tx.id.hex, PqFixtures.txId)
    val checks = PqFixtures.witnessChecks(tx)
    assertEquals(checks.size, 1)
    checks.foreach { c =>
      assertEquals(scheme(c.vkey), Some((PqAlgorithm.MlDsa44, PqKind.PublicKey)))
      assertEquals(scheme(c.signature), Some((PqAlgorithm.MlDsa44, PqKind.Signature)))
      assertEquals(c.message, tx.id)
    }
  }

  // a byte string of `content`, definite, or chunked in one chunk
  private def definite(content: Bytes): Bytes =
    Bytes(Vector(0x59.toByte, (content.size >> 8).toByte, content.size.toByte)) ++ content
  private def chunked(content: Bytes): Bytes =
    Bytes(Vector(0x5f.toByte)) ++ definite(content) ++ Bytes(Vector(0xff.toByte))

  private def keyOr32(item: Bytes): Either[LedgerDecodeError, Bytes] =
    CborRead
      .decode(item)
      .flatMap(
        CborRead.bytesNOrObject(_, 32, DecodeField.Vkey)(PqObject.signaturePublicKey)(using
          ByteStrings.Chunked
        )
      )

  test("a key is 32 bytes or a key object, and nothing else") {
    val h = header
    val classical = Bytes(Vector.fill(32)(7.toByte))
    assertEquals(keyOr32(definite(classical)), Right(classical))
    assertEquals(keyOr32(chunked(classical)), Right(classical))
    assertEquals(keyOr32(definite(h.issuerVkey)), Right(h.issuerVkey))
    // an object comes in a definite string only (`validateFixedOrObjectByteString`)
    assertEquals(
      keyOr32(chunked(h.issuerVkey)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.Vkey))
    )
    val wrongSize = classical ++ Bytes(Vector(7.toByte))
    assertEquals(
      keyOr32(definite(wrongSize)),
      Left(LedgerDecodeError.ByteLength(DecodeField.Vkey, 32, 33))
    )
    // an object of another role: a signature, a LaV key, a truncated key
    List(h.opCert.sigma, h.vrfVkey, h.issuerVkey.take(900)).foreach(other =>
      assertEquals(
        keyOr32(definite(other)),
        Left(LedgerDecodeError.ByteLength(DecodeField.Vkey, 32, other.size))
      )
    )
  }

  test("a header whose KES signature is neither 448 bytes nor a KES object is refused") {
    val h = header
    val at = PqFixtures.block.value.indexOfSlice(h.kesSignature.value)
    assert(at > 0)
    // the object's version byte changed: no object, and not 448 bytes
    val changed = PqFixtures.block.take(at) ++ Bytes(Vector(2.toByte)) ++
      PqFixtures.block.drop(at + 1)
    assertEquals(
      LeiosBlock.dijkstraHeader(changed).left.map(_.toString),
      Left(
        ChainError
          .Decode(
            DecodeField.Header,
            LedgerDecodeError.ByteLength(DecodeField.Header, 448, 2784)
          )
          .toString
      )
    )
    assert(Cbor.decode(changed, Cbor.Limits.Unbounded).isRight)
  }
