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
    assertEquals(
      scheme(h.opCert.signature.getOrElse(Bytes.empty)),
      Some((PqAlgorithm.FnDsa512, PqKind.Signature))
    )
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
    List(h.opCert.signature.getOrElse(Bytes.empty), h.vrfVkey, h.issuerVkey.take(900)).foreach(
      other =>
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

  /** The fixture's header with `issuer` in the issuer position and `auth` in the certificate. */
  private def reuseForm(issuer: Bytes, auth: Header.OpCert.Auth): Bytes =
    val h = header
    LeiosHeader.signed(
      h.body.copy(issuerVkey = issuer, opCert = h.opCert.copy(auth = auth)).encode,
      h.kesSignature
    )

  private val poolHash = Bytes(Vector.fill(28)(7.toByte))

  test("the forms of operational certificate reuse read, and are written as they were read") {
    val h = header
    val sigma = h.opCert.signature.getOrElse(fail("the fixture's certificate is signed"))
    List(
      Header.OpCert.Auth.Introduced(h.issuerVkey, sigma),
      Header.OpCert.Auth.Reused
    ).foreach { auth =>
      val raw = reuseForm(poolHash, auth)
      val read = get(LeiosHeader.decode(raw))
      assertEquals(read.opCert.auth, auth)
      assertEquals(read.issuerVkey, poolHash)
      assertEquals(read.issuerHash, poolHash)
      assertEquals(read.dijkstraView.issuerHash, poolHash)
      assertEquals(read.body.encode, read.signable)
      assertEquals(LeiosHeader.chunkedStrings(raw), Vector.empty)
    }
    // the signed form names the pool by its cold key
    assertEquals(h.issuerHash, xyz.kd5ujc.scarab.crypto.Blake2b.hash224.hash(h.issuerVkey))
    // a header that reuses is smaller by the cold key and the signature
    assert(reuseForm(poolHash, Header.OpCert.Auth.Reused).size < h.raw.size - 1500)
  }

  test("the issuer's form and the certificate's go together, and the auth is [] or one pair") {
    val h = header
    val sigma = h.opCert.signature.getOrElse(fail("the fixture's certificate is signed"))
    def refused(raw: Bytes): Boolean = LeiosHeader.decode(raw).isLeft
    // a key hash with a signed certificate, and a key with the auth of reuse
    assert(refused(reuseForm(poolHash, Header.OpCert.Auth.Signed(sigma))))
    assert(refused(reuseForm(h.issuerVkey, Header.OpCert.Auth.Reused)))
    assert(refused(reuseForm(h.issuerVkey, Header.OpCert.Auth.Introduced(h.issuerVkey, sigma))))
    assert(refused(reuseForm(poolHash.take(27), Header.OpCert.Auth.Reused)))
    // a cold_auth whose items are not the key object and the signature object
    assert(refused(reuseForm(poolHash, Header.OpCert.Auth.Introduced(sigma, h.issuerVkey))))
    assert(
      refused(
        reuseForm(poolHash, Header.OpCert.Auth.Introduced(Bytes(Vector.fill(32)(1.toByte)), sigma))
      )
    )
    // two pairs: the certificate's fourth item `[[k, s], [k, s]]`, made from the one-pair form
    val one = reuseForm(poolHash, Header.OpCert.Auth.Introduced(h.issuerVkey, sigma))
    val pair = Bytes(Vector(0x82.toByte)) ++ bstr(h.issuerVkey) ++ bstr(sigma)
    val at = one.toArray.toSeq.indexOfSlice((Bytes(Vector(0x81.toByte)) ++ pair).toArray.toSeq)
    assert(at > 0)
    val two = one.take(at) ++ Bytes(Vector(0x82.toByte)) ++ pair ++ pair ++
      one.drop(at + 1 + pair.size.toInt)
    assert(refused(two))
    assertEquals(
      LeiosHeader.decode(two).left.toOption,
      Some(ChainError.Decode(DecodeField.Header, LedgerDecodeError.HeaderOpCertAuth))
    )
  }

  private def uint(n: BigInt): Bytes =
    if n < 24 then Bytes(Vector(n.toByte))
    else if n < 0x100 then Bytes(Vector(0x18.toByte, n.toByte))
    else if n < 0x10000 then Bytes(Vector(0x19.toByte, (n >> 8).toByte, n.toByte))
    else fail(s"a number of the fixture above two bytes: $n")

  private def tagged(tag: Int, item: Bytes): Bytes =
    (if tag < 24 then Bytes(Vector((0xc0 | tag).toByte))
     else if tag < 0x100 then Bytes(Vector(0xd8.toByte, tag.toByte))
     else Bytes(Vector(0xd9.toByte, (tag >> 8).toByte, tag.toByte))) ++ item

  private def one(byte: Int): Bytes = Bytes(Vector(byte.toByte))

  /** The reusing header of the fixture with its certificate, a definite list of four, replaced by
    * `certificate(hot key, sequence number and start period as written)`.
    */
  private def withCertificate(certificate: Bytes => Bytes): Bytes =
    val raw = reuseForm(poolHash, Header.OpCert.Auth.Reused)
    val h = get(LeiosHeader.decode(raw))
    val fields = bstr(h.opCert.hotVkey) ++ uint(h.opCert.sequence) ++ uint(h.opCert.kesPeriod)
    val written = one(0x84) ++ fields ++ one(0x80)
    val at = raw.toArray.toSeq.indexOfSlice(written.toArray.toSeq)
    assert(at > 0)
    raw.take(at) ++ certificate(fields) ++ raw.drop(at + written.size.toInt)

  private def withAuth(auth: Bytes): Bytes = withCertificate(one(0x84) ++ _ ++ auth)

  // What the pinned decoder does with each encoding below was run, not read: a probe of
  // `DijkstraBlockHeaderBody.UnmarshalCBOR` at gouroboros 21e6ecb575 with these forms.
  test("the lists of a certificate's auth read in either form, and its pair under tags") {
    val h = header
    val sigma = h.opCert.signature.getOrElse(fail("the fixture's certificate is signed"))
    val pair = one(0x82) ++ bstr(h.issuerVkey) ++ bstr(sigma)
    val open = one(0x9f) ++ bstr(h.issuerVkey) ++ bstr(sigma) ++ one(0xff)
    val introduced = Header.OpCert.Auth.Introduced(h.issuerVkey, sigma)
    List(
      "[] of indefinite length" -> (withAuth(one(0x9f) ++ one(0xff)), Header.OpCert.Auth.Reused),
      "a certificate of indefinite length" ->
        (withCertificate(one(0x9f) ++ _ ++ one(0x80) ++ one(0xff)), Header.OpCert.Auth.Reused),
      "an auth of indefinite length" -> (withAuth(one(0x9f) ++ pair ++ one(0xff)), introduced),
      "a pair of indefinite length" -> (withAuth(one(0x81) ++ open), introduced),
      "both of indefinite length" -> (withAuth(one(0x9f) ++ open ++ one(0xff)), introduced),
      "a tagged pair" -> (withAuth(one(0x81) ++ tagged(1000, pair)), introduced),
      "a pair under two tags" ->
        (withAuth(one(0x81) ++ tagged(1000, tagged(1001, open))), introduced),
      "a pair under tag 24" -> (withAuth(one(0x81) ++ tagged(24, pair)), introduced),
      "a pair under tag 258" -> (withAuth(one(0x81) ++ tagged(258, pair)), introduced)
    ).foreach { case (clue, (raw, auth)) =>
      val read = LeiosHeader.decode(raw).fold(e => fail(s"$clue: $e"), identity)
      assertEquals(read.opCert.auth, auth, clue)
      assertEquals(read.issuerHash, poolHash, clue)
      assertEquals(LeiosHeader.chunkedStrings(raw), Vector.empty, clue)
      // signed and hashed as received, not as this reader would write it
      assertEquals(read.raw, raw, clue)
      assert(raw.toArray.toSeq.containsSlice(read.signable.toArray.toSeq), clue)
      assertNotEquals(read.signable, read.body.encode, clue)
    }
  }

  test("an auth the pinned decoder refuses is refused: the tags 0 to 3, a tagged auth or object") {
    val h = header
    val sigma = h.opCert.signature.getOrElse(fail("the fixture's certificate is signed"))
    val pair = one(0x82) ++ bstr(h.issuerVkey) ++ bstr(sigma)
    List(
      "tag 0" -> withAuth(one(0x81) ++ tagged(0, pair)),
      "tag 1" -> withAuth(one(0x81) ++ tagged(1, pair)),
      "tag 2" -> withAuth(one(0x81) ++ tagged(2, pair)),
      "tag 3 under another" -> withAuth(one(0x81) ++ tagged(1000, tagged(3, pair))),
      "a tagged []" -> withAuth(tagged(1000, one(0x80))),
      "a tagged auth" -> withAuth(tagged(1000, one(0x81) ++ pair)),
      "a tagged key" ->
        withAuth(one(0x81) ++ one(0x82) ++ tagged(1000, bstr(h.issuerVkey)) ++ bstr(sigma)),
      "a pair of three" ->
        withAuth(one(0x81) ++ one(0x83) ++ bstr(h.issuerVkey) ++ bstr(sigma) ++ one(0x00)),
      "a map for the pair" -> withAuth(one(0x81) ++ one(0xa0)),
      "a chunked key" -> withAuth(
        one(0x81) ++ one(0x82) ++ one(0x5f) ++ bstr(h.issuerVkey) ++ one(0xff) ++ bstr(sigma)
      )
    ).foreach((clue, raw) => assert(LeiosHeader.decode(raw).isLeft, clue))
  }

  // Run, not read: the same probe at gouroboros 21e6ecb575.
  test("a certificate under tags reads under a post-quantum KES signature, and under no other") {
    val reused = (fields: Bytes) => one(0x84) ++ fields ++ one(0x80)
    List(
      "one tag" -> withCertificate(f => tagged(1000, reused(f))),
      "two tags" -> withCertificate(f => tagged(1000, tagged(1001, reused(f)))),
      "tag 24" -> withCertificate(f => tagged(24, reused(f))),
      "a tagged list of indefinite length" ->
        withCertificate(f => tagged(1000, one(0x9f) ++ f ++ one(0x80) ++ one(0xff)))
    ).foreach { (clue, raw) =>
      val read = LeiosHeader.decode(raw).fold(e => fail(s"$clue: $e"), identity)
      assertEquals(read.opCert.auth, Header.OpCert.Auth.Reused, clue)
      assertEquals(read.issuerHash, poolHash, clue)
      assertEquals(read.raw, raw, clue)
      assert(raw.toArray.toSeq.containsSlice(read.signable.toArray.toSeq), clue)
    }
    List(
      "tag 0" -> withCertificate(f => tagged(0, reused(f))),
      "tag 2" -> withCertificate(f => tagged(2, reused(f))),
      "tag 3 under another" -> withCertificate(f => tagged(1000, tagged(3, reused(f)))),
      "a tagged hot key" -> withCertificate(f => one(0x84) ++ tagged(1000, f) ++ one(0x80)),
      "five items" -> withCertificate(f => tagged(1000, one(0x85) ++ f ++ one(0x80) ++ one(0x00)))
    ).foreach((clue, raw) => assert(LeiosHeader.decode(raw).isLeft, clue))
    // the same body under a KES signature of the classical size, its certificate signed
    val h = header
    val classicalHeader = LeiosHeader.signed(
      h.body
        .copy(
          issuerVkey = Bytes(Vector.fill(32)(7.toByte)),
          opCert = h.opCert.copy(auth = Header.OpCert.Auth.Signed(Bytes(Vector.fill(64)(7.toByte))))
        )
        .encode,
      Bytes(Vector.fill(448)(7.toByte))
    )
    assert(LeiosHeader.decode(classicalHeader).isRight)
    val written = one(0x84) ++ bstr(h.opCert.hotVkey)
    val at = classicalHeader.toArray.toSeq.indexOfSlice(written.toArray.toSeq)
    assert(at > 0)
    val underTag =
      classicalHeader.take(at) ++ Bytes(Vector(0xd9.toByte, 0x03.toByte, 0xe8.toByte)) ++
        classicalHeader.drop(at)
    assert(LeiosHeader.decode(underTag).isLeft)
  }

  private def bstr(b: Bytes): Bytes =
    val n = b.size.toInt
    val head =
      if n < 24 then Vector((0x40 | n).toByte)
      else if n < 0x100 then Vector(0x58.toByte, n.toByte)
      else Vector(0x59.toByte, (n >> 8).toByte, n.toByte)
    Bytes(head) ++ b
