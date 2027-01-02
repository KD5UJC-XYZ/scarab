// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.{Files, Path}
import cats.effect.IO
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.crypto.pq.{
  PqCrypto,
  PqKesScheme,
  PqOpCerts,
  PqShimLibrary,
  VrfParamsSeed,
  PqPlutusBuiltins
}
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** Blocks of the public devnet of Dingo's post-quantum prototype (`fixtures/pq/quantum-dingo`,
  * provenance in `fixtures/pq/README.md`), whose headers have the ten fields of Praos
  * ([[LeiosExtension.Absent]]): how they read, and that their signatures verify over the bytes as
  * they came. The hashes are those of the index of the Dingo node the blocks were read from. The
  * tests that verify are skipped where the library of `native/pqshim` is not built.
  */
class PqPublicChainSuite extends CatsEffectSuite:
  private def get[E, A](e: Either[E, A]): A = e.fold(why => fail(why.toString), identity)
  private def hex(s: String): Bytes = get(Bytes.fromHex(s))

  private def stored(name: String): Bytes =
    Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/pq/quantum-dingo", name)))
  private def block(name: String): LeiosBlock =
    get(LeiosBlock.decode(stored(name)))

  private val hash0 = "479af20cb581d75e30dd6baa9650a95826ba7014cade198a51f85ee58f3ed2b3"
  private val hash1 = "bf513982a16c1ffeacd8b2db21338fbac60f99bfd04aa54eacee02442f24e12c"
  private val hash642 = "94f908b88adbc8e1f055f4a7eea77639250957d8ffd32d0808e6e1760843a03b"

  /** The network's Shelley genesis: its hash, the nonce of epoch 0, and its settings. */
  private val genesisHash = "d69415addecb53226d4d27cd0d205b069dfc0cefafe6206dc0fc6776fc157947"
  private val slotsPerKesPeriod: BigInt = 129600
  private val maxKesEvolutions: BigInt = 62
  private val setting = new PqCrypto.Enabled(
    VrfParamsSeed
      .fromBytes(hex("d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed"))
      .getOrElse(fail("the seed is not 32 bytes")),
    PqKesScheme.HashedCompactSum6FnDsa512,
    PqOpCerts.Reused,
    PqPlutusBuiltins.Closed
  )

  test("a header of ten fields: no Leios fields, the hash and the size of the whole header") {
    List("block-0.cbor" -> hash0, "block-1.cbor" -> hash1, "block-642.cbor" -> hash642).foreach {
      (name, hash) =>
        val h = block(name).header
        assertEquals(h.leios.extension, LeiosExtension.Absent, name)
        assertEquals(h.leios.blockBodyContainsLeiosCert, false, name)
        assertEquals(h.leios.announcement, None, name)
        assertEquals(h.hash.hex, hash, name)
        assertEquals(h.hash, Blake2b.hash256.hash(h.raw), name)
        assertEquals(h.size, h.raw.size, name)
        assertEquals(h.dijkstraView.hash, h.hash, name)
        // the body is signed as it came, and is the encoding of what was read
        assert(h.raw.value.containsSlice(h.signable.value), name)
        assertEquals(h.body.encode, h.signable, name)
        assertEquals(LeiosHeader.decode(h.raw).map(_.hash), Right(h.hash), name)
        assertEquals(h.issuerVkey.size, 28, name)
        assertEquals(h.kesSignature.size, 1759, name)
    }
    val first = block("block-0.cbor").header
    val second = block("block-1.cbor").header
    assertEquals(first.prevHash, None)
    assertEquals(second.prevHash, Some(first.hash))
    assertEquals(first.size, 23734)
    assert(first.opCert.auth match
      case Header.OpCert.Auth.Introduced(_, _) => true
      case _                                   => false)
    assertEquals(second.opCert.auth, Header.OpCert.Auth.Reused)
  }

  test("the blocks: a body of three items without certificates, which matches its header") {
    List("block-0.cbor" -> 0, "block-1.cbor" -> 0, "block-642.cbor" -> 1).foreach { (name, txs) =>
      val b = block(name)
      assertEquals(b.faults, Vector.empty, name)
      assertEquals(b.transactionCount, txs, name)
      assertEquals(b.transactions.size, txs, name)
      assertEquals(b.leiosCertificate, None, name)
      assertEquals(b.perasCertificate, None, name)
    }
  }

  test("a header body of nine, eleven or thirteen fields is refused as one that is not twelve") {
    val h = block("block-1.cbor").header
    val at = h.raw.value.indexOfSlice(h.signable.value)
    assertEquals(h.signable.lift(0), Some(0x8a.toByte))
    List(9, 11, 13).foreach { n =>
      val raw = h.raw.take(at) ++ Bytes(Vector((0x80 | n).toByte)) ++ h.raw.drop(at + 1)
      assert(LeiosHeader.decode(raw).isLeft, n.toString)
    }
    val eleven = LeiosHeader.signed(
      Bytes(Vector(0x8b.toByte)) ++ h.signable.drop(1) ++ Bytes(Vector(0xf4.toByte)),
      h.kesSignature
    )
    assertEquals(
      LeiosHeader.decode(eleven).left.map(_.toString),
      Left(refusedAs(11))
    )
  }

  private def refusedAs(fields: Int): String =
    ChainError
      .Decode(DecodeField.Header, LedgerDecodeError.ArrayLength(DecodeField.Header, 12, fields))
      .toString

  test("the two forms differ only in the two fields, and each has its own hash rule") {
    val ten = block("block-1.cbor").header
    val twelve = get(
      LeiosHeader.decode(
        LeiosHeader.signed(
          ten.body
            .copy(leios = ten.leios.copy(extension = LeiosExtension.Present(false, None)))
            .encode,
          ten.kesSignature
        )
      )
    )
    assertEquals(twelve.leios.extension, LeiosExtension.Present(false, None))
    assertEquals(twelve.signable, Bytes(Vector(0x8c.toByte)) ++ ten.signable.drop(1) ++ hex("f4f6"))
    assertEquals(twelve.hash, Blake2b.hash256.hash(twelve.signable ++ twelve.kesSignature))
    assertEquals(twelve.size, (twelve.signable ++ twelve.kesSignature).size)
    assertNotEquals(twelve.hash, Blake2b.hash256.hash(twelve.raw))
  }

  test("ten fields under a classical KES signature are refused, as before the prototype") {
    val h = block("block-1.cbor").header
    val classical = LeiosHeader.signed(h.signable, Bytes(Vector.fill(448)(7.toByte)))
    assertEquals(LeiosHeader.decode(classical).left.map(_.toString), Left(refusedAs(10)))
    assertEquals(
      Header.fromRaw(Era.Dijkstra, classical).left.map(_.toString),
      Left(refusedAs(10))
    )
    // the same body with the two fields reads under either signature
    val twelve = Bytes(Vector(0x8c.toByte)) ++ h.signable.drop(1) ++ hex("f4f6")
    assert(
      LeiosHeader.decode(LeiosHeader.signed(twelve, Bytes(Vector.fill(448)(7.toByte)))).isRight
    )
    assert(LeiosHeader.decode(LeiosHeader.signed(twelve, h.kesSignature)).isRight)
  }

  test("the gate off: a header of ten fields reads and its signatures are refused") {
    List("block-0.cbor", "block-1.cbor", "block-642.cbor").foreach { name =>
      val h = block(name).header
      assert(
        Verdicts.Direct.opCert(h.dijkstraView, slotsPerKesPeriod, maxKesEvolutions).isLeft,
        name
      )
    }
    // whatever the certificate, the KES signature is not one of 448 bytes: with the certificate's
    // signature taken as valid, the classical KES check refuses the header
    val h = block("block-1.cbor").header.dijkstraView
    val certified = h.copy(opCert =
      h.opCert.copy(auth = Header.OpCert.Auth.Signed(Bytes(Vector.fill(64)(2.toByte))))
    )
    OCertRules.verifySignaturesWith(
      certified,
      slotsPerKesPeriod,
      maxKesEvolutions,
      Sum6Kes.verify,
      (_, _, _, _, _) =>
        Right(OperationalCertificate.Result.OperationalCertificateSignatureVerified)
    ) match
      case Left(OCertError.KesFailure(_)) | Left(OCertError.KesSignatureRejected) => ()
      case other => fail(s"expected the KES signature refused, got $other")
  }

  test("every reader of blocks and headers reads the ten fields") {
    List("block-0.cbor", "block-1.cbor", "block-642.cbor").foreach { name =>
      val raw = stored(name)
      val h = block(name).header
      assertEquals(Header.fromRaw(Era.Dijkstra, h.raw), Right(h.dijkstraView), name)
      assertEquals(
        LeiosBlock.dijkstraHeader(raw).map(_.map(_.hash)),
        Right(Some(h.hash)),
        name
      )
      assertEquals(Block.decode(raw, BigInt(100)).map(_.header.hash), Right(h.hash), name)
      assertEquals(
        Block.decode(raw, BigInt(100), ReferenceBuild.Leios).map(_.header.hash),
        Right(h.hash),
        name
      )
      assertEquals(Block.decodeHeader(raw, BigInt(100)).map(_.hash), Right(h.hash), name)
    }
  }

  test("the gate on: the certificates, KES signatures and VRF certificates verify") {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    PqShimLibrary
      .network(setting.vrfParamsSeed)
      .map(_.fold(why => fail(why.toString), identity))
      .use { network =>
        IO {
          val gate = new Verdicts.PostQuantum(network, setting)
          List("block-0.cbor", "block-1.cbor", "block-642.cbor").foreach { name =>
            val h = block(name).header
            assertEquals(
              gate.opCert(h.dijkstraView, slotsPerKesPeriod, maxKesEvolutions),
              Right(()),
              name
            )
            val input = get(
              for
                nonce <- Vrf.Hash32.fromBytes(hex(genesisHash))
                at <- Vrf.Slot.fromBigInt(h.slot)
                made <- Vrf.Input.create(at, nonce)
              yield made
            )
            assertEquals(
              gate.praosVrf(input, h.vrfVkey, h.vrf.proof, h.vrf.output),
              Vrf.Result.VerifiedCertificate(h.vrf.output),
              name
            )
            // one byte of the signed body changed: the KES signature no longer verifies
            val view = h.dijkstraView
            val changed = view.copy(signable =
              view.signable.take(3) ++ Bytes(
                Vector((view.signable.lift(3).fold(0)(_ ^ 1)).toByte)
              ) ++
                view.signable.drop(4)
            )
            assert(gate.opCert(changed, slotsPerKesPeriod, maxKesEvolutions).isLeft, name)
          }
        }
      }
  }
