// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqCrypto,
  PqKesScheme,
  PqOpCerts,
  PqRefused,
  VrfParamsSeed,
  PqPlutusBuiltins
}
import xyz.kd5ujc.scarab.crypto.pq.jvm.JvmVerifier
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf

/** [[Verdicts.PostQuantum]] over the JVM's verifications ([[JvmVerifier]]), without the library:
  * the headers Dingo's nodes made and accepted verify, as `PqVerdictsSuite` and
  * `PqPublicChainSuite` show them to through the library, and a changed byte is refused. The local
  * devnet's block has a Sum6KES signature and an FN-DSA-512 cold key, the public devnet's blocks
  * hashed compact Sum6KES signatures; every header has a LaV certificate, of epoch 0, whose nonce
  * is the genesis hash; the transaction has an ML-DSA-44 witness.
  */
class PqJvmVerdictsSuite extends munit.FunSuite:
  private def get[E, A](e: Either[E, A]): A = e.fold(why => fail(why.toString), identity)
  private def hex(s: String): Bytes = get(Bytes.fromHex(s))

  private def changed(bytes: Bytes, at: Int): Bytes =
    bytes.take(at) ++ Bytes(Vector((bytes.lift(at).fold(0)(_ ^ 1)).toByte)) ++ bytes.drop(at + 1)

  private def setup(s: String): VrfParamsSeed =
    VrfParamsSeed.fromBytes(hex(s)).getOrElse(fail("not 32 bytes"))

  private val local = new Verdicts.PostQuantum(
    JvmVerifier(setup(PqFixtures.vrfParamsSeed)),
    new PqCrypto.Enabled(
      setup(PqFixtures.vrfParamsSeed),
      PqKesScheme.Sum6FnDsa512,
      PqOpCerts.InEveryHeader,
      PqPlutusBuiltins.Closed
    )
  )

  /** The VRF input of `slot` in epoch 0, whose nonce is the genesis hash `genesis`. */
  private def input(genesis: String, slot: BigInt): Vrf.Input =
    get(
      for
        nonce <- Vrf.Hash32.fromBytes(hex(genesis))
        at <- Vrf.Slot.fromBigInt(slot)
        made <- Vrf.Input.create(at, nonce)
      yield made
    )

  /** The header's LaV certificate with the given changes, and what the verdicts make of it. */
  private def vrfChecks(
      gate: Verdicts,
      genesis: String,
      h: LeiosHeader,
      name: String
  )(using munit.Location): Unit =
    def vrf(slot: BigInt, key: Bytes, proof: Bytes, output: Bytes) =
      gate.praosVrf(input(genesis, slot), key, proof, output)
    val (key, proof, output) = (h.vrfVkey, h.vrf.proof, h.vrf.output)
    assertEquals(vrf(h.slot, key, proof, output), Vrf.Result.VerifiedCertificate(output), name)
    val rejected = Vrf.Result.PostQuantumRefused(PqRefused.Rejected)
    // another slot, a coefficient of the key and of the output, the proof's seed and its last byte
    assertEquals(vrf(h.slot + 1, key, proof, output), rejected, name)
    assertEquals(vrf(h.slot, changed(key, 4 + 1000), proof, output), rejected, name)
    assertEquals(vrf(h.slot, key, proof, changed(output, 0)), rejected, name)
    assertEquals(vrf(h.slot, key, changed(proof, 4 + 5 + 3), output), rejected, name)
    assertEquals(
      vrf(h.slot, key, changed(proof, proof.size - 1), output),
      Vrf.Result.PostQuantumRefused(PqRefused.Malformed),
      name
    )

  private def localHeader: Header.Shelley =
    PqFixtures.header.getOrElse(fail("the header does not read")).dijkstraView

  private def localOpCert(h: Header.Shelley) =
    local.opCert(h, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)

  test("the local devnet's header: its FN-DSA-512 certificate and Sum6KES signature verify") {
    assertEquals(localOpCert(localHeader), Right(()))
  }

  test("the local devnet's header: its LaV certificate verifies, and not when changed") {
    val h = PqFixtures.header.getOrElse(fail("the header does not read"))
    vrfChecks(local, PqFixtures.genesisHash, h, "local")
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

  private val publicSetup = setup(
    "d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed"
  )
  private val public = new Verdicts.PostQuantum(
    JvmVerifier(publicSetup),
    new PqCrypto.Enabled(
      publicSetup,
      PqKesScheme.HashedCompactSum6FnDsa512,
      PqOpCerts.Reused,
      PqPlutusBuiltins.Closed
    )
  )

  private def publicLeiosHeader(name: String): LeiosHeader =
    get(
      LeiosBlock.decode(
        Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/pq/quantum-dingo", name)))
      )
    ).header

  private def publicHeader(name: String): Header.Shelley = publicLeiosHeader(name).dijkstraView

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

  test("the public devnet's headers: their LaV certificates verify, and not when changed") {
    // the public devnet's genesis hash (`PqPublicChainSuite`)
    val genesis = "d69415addecb53226d4d27cd0d205b069dfc0cefafe6206dc0fc6776fc157947"
    List("block-0.cbor", "block-1.cbor", "block-642.cbor").foreach(name =>
      vrfChecks(public, genesis, publicLeiosHeader(name), name)
    )
  }
