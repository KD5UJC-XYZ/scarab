// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqCrypto,
  PqKesScheme,
  PqOpCerts,
  PqRefused,
  PqShim,
  PqVerifier,
  VrfParamsSeed
}
import xyz.kd5ujc.scarab.crypto.pq.jvm.Signatures

/** [[Verdicts.PostQuantum]] over the JVM's signatures and KES ([[Signatures]]), without the
  * library: the headers Dingo's nodes made and accepted verify, as `PqVerdictsSuite` and
  * `PqPublicChainSuite` show them to through the library, and a changed byte is refused. The local
  * devnet's block has a Sum6KES signature and an FN-DSA-512 cold key, the public devnet's blocks
  * hashed compact Sum6KES signatures; the transaction has an ML-DSA-44 witness.
  */
class PqJvmVerdictsSuite extends munit.FunSuite:
  private def get[E, A](e: Either[E, A]): A = e.fold(why => fail(why.toString), identity)
  private def hex(s: String): Bytes = get(Bytes.fromHex(s))

  /** The JVM's verifications; the VRF is not asked here. */
  private val jvm: PqVerifier = new PqVerifier:
    def verifyObject(key: Bytes, message: Bytes, signature: Bytes) =
      Signatures.verifyObject(key, message, signature)
    def kesVerifyObject(root: Bytes, period: Long, message: Bytes, signature: Bytes) =
      Signatures.kesVerifyObject(root, period, message, signature)
    def vrfVerify(key: Bytes, message: Bytes, output: Bytes, proof: Bytes) =
      Left(PqShim.Failure.UnexpectedResult(-99))

  private def changed(bytes: Bytes, at: Int): Bytes =
    bytes.take(at) ++ Bytes(Vector((bytes.lift(at).fold(0)(_ ^ 1)).toByte)) ++ bytes.drop(at + 1)

  private val local = new Verdicts.PostQuantum(
    jvm,
    new PqCrypto.Enabled(
      VrfParamsSeed.fromBytes(hex(PqFixtures.vrfParamsSeed)).getOrElse(fail("not 32 bytes")),
      PqKesScheme.Sum6FnDsa512,
      PqOpCerts.InEveryHeader
    )
  )

  private def localHeader: Header.Shelley =
    PqFixtures.header.getOrElse(fail("the header does not read")).dijkstraView

  private def localOpCert(h: Header.Shelley) =
    local.opCert(h, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)

  test("the local devnet's header: its FN-DSA-512 certificate and Sum6KES signature verify") {
    assertEquals(localOpCert(localHeader), Right(()))
  }

  test("the local devnet's header: a changed KES signature, body, period or counter is refused") {
    val h = localHeader
    val rejected = Left(OCertError.KesPostQuantum(PqRefused.Rejected))
    // the last byte is a sibling key at the top level; byte 100 is in the leaf signature
    assertEquals(
      localOpCert(h.copy(kesSignature = changed(h.kesSignature, h.kesSignature.size - 1))),
      rejected
    )
    assertEquals(localOpCert(h.copy(kesSignature = changed(h.kesSignature, 100))), rejected)
    assertEquals(localOpCert(h.copy(signable = changed(h.signable, 3))), rejected)
    assertEquals(localOpCert(h.copy(slot = h.slot + PqFixtures.slotsPerKesPeriod)), rejected)
    assertEquals(
      localOpCert(h.copy(opCert = h.opCert.copy(sequence = h.opCert.sequence + 1))),
      Left(OCertError.OpCertPostQuantum(PqRefused.Rejected))
    )
  }

  test("the local devnet's transaction: its ML-DSA-44 witness verifies, and not when changed") {
    val tx = get(PqFixtures.transaction)
    val w = PqFixtures.witnessChecks(tx).headOption.getOrElse(fail("no witness"))
    assertEquals(local.witness(w.vkey, w.signature, w.message), Right(true))
    assertEquals(local.witness(w.vkey, w.signature, changed(w.message, 0)), Right(false))
    assertEquals(
      local.witness(w.vkey, changed(w.signature, w.signature.size - 1), w.message),
      Right(false)
    )
  }

  private val public = new Verdicts.PostQuantum(
    jvm,
    new PqCrypto.Enabled(
      VrfParamsSeed
        .fromBytes(hex("d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed"))
        .getOrElse(fail("not 32 bytes")),
      PqKesScheme.HashedCompactSum6FnDsa512,
      PqOpCerts.Reused
    )
  )

  private def publicHeader(name: String): Header.Shelley =
    get(
      LeiosBlock.decode(
        Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/pq/quantum-dingo", name)))
      )
    ).header.dijkstraView

  // the public devnet's genesis (`PqPublicChainSuite`)
  private def publicOpCert(h: Header.Shelley) = public.opCert(h, BigInt(129600), BigInt(62))

  test("the public devnet's headers: certificates and hashed compact KES signatures verify") {
    List("block-0.cbor", "block-1.cbor", "block-642.cbor").foreach { name =>
      val h = publicHeader(name)
      assertEquals(publicOpCert(h), Right(()), name)
      val rejected = Left(OCertError.KesPostQuantum(PqRefused.Rejected))
      assertEquals(publicOpCert(h.copy(signable = changed(h.signable, 3))), rejected, name)
      // a sibling hash, the leaf key and the leaf signature
      List(4 + 1754, 4 + 1000, 4 + 300).foreach(at =>
        assertEquals(
          publicOpCert(h.copy(kesSignature = changed(h.kesSignature, at))),
          rejected,
          s"$name $at"
        )
      )
    }
  }
