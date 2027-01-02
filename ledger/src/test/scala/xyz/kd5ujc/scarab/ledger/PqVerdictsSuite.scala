// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.effect.IO
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqOpCerts,
  PqCrypto,
  PqKesScheme,
  PqRefused,
  PqShim,
  PqShimLibrary,
  PqVerifier,
  VrfParamsSeed,
  PqPlutusBuiltins
}
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.era.TxLevel
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx

/** [[Verdicts.PostQuantum]] and [[Verdicts.Direct]] on the header and the transaction of
  * [[PqFixtures]], which Dingo's nodes made and accepted: what a network with the post-quantum
  * setting on takes and refuses, and what one with it off refuses. The tests that verify are
  * skipped where the library of `native/pqshim` is not built ([[PqShimLibrary]]).
  */
class PqVerdictsSuite extends CatsEffectSuite:
  private def get[E, A](e: Either[E, A]): A = e.fold(why => fail(why.toString), identity)

  private val seed: VrfParamsSeed =
    VrfParamsSeed
      .fromBytes(get(Bytes.fromHex(PqFixtures.vrfParamsSeed)))
      .getOrElse(fail("the seed is not 32 bytes"))

  private val sum6 = new PqCrypto.Enabled(
    seed,
    PqKesScheme.Sum6FnDsa512,
    PqOpCerts.InEveryHeader,
    PqPlutusBuiltins.Closed
  )
  private val compact =
    new PqCrypto.Enabled(
      seed,
      PqKesScheme.HashedCompactSum6FnDsa512,
      PqOpCerts.InEveryHeader,
      PqPlutusBuiltins.Closed
    )

  private def leios: LeiosHeader = PqFixtures.header.getOrElse(fail("the header does not read"))
  private def header: Header.Shelley = leios.dijkstraView
  private def tx: DijkstraTx[TxLevel.Top] = get(PqFixtures.transaction)
  private def witness: WitnessCheck =
    PqFixtures.witnessChecks(tx).headOption.getOrElse(fail("no witness"))

  /** The VRF input of the header's slot in epoch 0, whose nonce is the genesis hash. */
  private def input(slot: BigInt): Vrf.Input =
    get(
      for
        nonce <- Vrf.Hash32.fromBytes(get(Bytes.fromHex(PqFixtures.genesisHash)))
        at <- Vrf.Slot.fromBigInt(slot)
        made <- Vrf.Input.create(at, nonce)
      yield made
    )

  private def opCert(verdicts: Verdicts, h: Header.Shelley) =
    verdicts.opCert(h, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)

  private def vrf(verdicts: Verdicts, h: LeiosHeader, slot: BigInt): Vrf.Result =
    verdicts.praosVrf(input(slot), h.vrfVkey, h.vrf.proof, h.vrf.output)

  // the byte at `at` changed
  private def changed(bytes: Bytes, at: Int): Bytes =
    bytes.take(at) ++ Bytes(Vector((bytes.lift(at).fold(0)(_ ^ 1)).toByte)) ++ bytes.drop(at + 1)

  private def withGate(name: String)(body: Verdicts => Unit)(using munit.Location): Unit =
    test(name) {
      assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
      PqShimLibrary
        .network(sum6.vrfParamsSeed)
        .use(found =>
          IO(
            found.fold(
              why => fail(why.toString),
              network => body(new Verdicts.PostQuantum(network, sum6))
            )
          )
        )
    }

  /** A verifier that must not be asked. */
  private val unasked: PqVerifier = new PqVerifier:
    private def no = Left(PqShim.Failure.UnexpectedResult(-99))
    def verifyObject(key: Bytes, message: Bytes, signature: Bytes) = no
    def kesVerifyObject(root: Bytes, period: Long, message: Bytes, signature: Bytes) = no
    def vrfVerify(key: Bytes, message: Bytes, output: Bytes, proof: Bytes) = no
  private val gateUnasked: Verdicts = new Verdicts.PostQuantum(unasked, sum6)

  private val classicalKey = Bytes(Vector.fill(32)(1.toByte))
  private val classicalSignature = Bytes(Vector.fill(64)(2.toByte))

  withGate("the gate on: the header's certificate and KES signature verify") { gate =>
    assertEquals(opCert(gate, header), Right(()))
  }

  withGate("the gate on: the header's VRF certificate verifies, with its 128-byte output") { gate =>
    assertEquals(vrf(gate, leios, leios.slot), Vrf.Result.VerifiedCertificate(leios.vrf.output))
    assertEquals(leios.vrf.output.size, 128)
  }

  withGate("the gate on: the transaction's witness verifies") { gate =>
    assertEquals(gate.witness(witness.vkey, witness.signature, witness.message), Right(true))
  }

  test("the gate on: the KES signature is of the network's scheme and of no other") {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    PqShimLibrary.network(sum6.vrfParamsSeed).map(_.fold(why => fail(why.toString), identity)).use {
      shim =>
        IO {
          // the certificate's signature is taken as valid, so that the header's hot key can be one
          // whose seed the test holds
          val certified = new PqVerifier:
            def verifyObject(key: Bytes, message: Bytes, signature: Bytes) = Right(true)
            export shim.{kesVerifyObject, vrfVerify}
          val h = header
          val evolution = (h.slot / PqFixtures.slotsPerKesPeriod - h.opCert.kesPeriod).toLong
          def signed(scheme: PqKesScheme): Header.Shelley =
            val (root, signature) =
              get(
                shim.shim.kesSignAt(scheme, Bytes(Vector.fill(32)(5.toByte)), evolution, h.signable)
              )
            h.copy(opCert = h.opCert.copy(hotVkey = root), kesSignature = signature)
          val refused = Left(OCertError.KesPostQuantum(PqRefused.NotTheObject))
          val bySum6 = signed(PqKesScheme.Sum6FnDsa512)
          val byCompact = signed(PqKesScheme.HashedCompactSum6FnDsa512)
          assertEquals(byCompact.kesSignature.size.toInt, 1759)
          assertEquals(opCert(new Verdicts.PostQuantum(certified, compact), byCompact), Right(()))
          assertEquals(opCert(new Verdicts.PostQuantum(certified, sum6), bySum6), Right(()))
          assertEquals(opCert(new Verdicts.PostQuantum(certified, sum6), byCompact), refused)
          assertEquals(opCert(new Verdicts.PostQuantum(certified, compact), bySum6), refused)
          // the same root key does not make one scheme's signature the other's
          val changed = byCompact.copy(signable = byCompact.signable ++ Bytes(Vector(0.toByte)))
          assertEquals(
            opCert(new Verdicts.PostQuantum(certified, compact), changed),
            Left(OCertError.KesPostQuantum(PqRefused.Rejected))
          )
        }
    }
  }

  withGate("the gate on: a changed KES signature, body or period is refused") { gate =>
    val h = header
    val signature = h.copy(kesSignature = changed(h.kesSignature, h.kesSignature.size - 1))
    assertEquals(opCert(gate, signature), Left(OCertError.KesPostQuantum(PqRefused.Rejected)))
    val body = h.copy(signable = changed(h.signable, 3))
    assertEquals(opCert(gate, body), Left(OCertError.KesPostQuantum(PqRefused.Rejected)))
    // the next KES period: the signature is of evolution 0
    val later = h.copy(slot = h.slot + PqFixtures.slotsPerKesPeriod)
    assertEquals(opCert(gate, later), Left(OCertError.KesPostQuantum(PqRefused.Rejected)))
  }

  withGate("the gate on: a changed certificate or another cold key is refused") { gate =>
    val h = header
    val counter = h.copy(opCert = h.opCert.copy(sequence = h.opCert.sequence + 1))
    assertEquals(opCert(gate, counter), Left(OCertError.OpCertPostQuantum(PqRefused.Rejected)))
    val sigma = h.copy(opCert =
      h.opCert.copy(auth =
        Header.OpCert.Auth.Signed(changed(h.opCert.signature.getOrElse(Bytes.empty), 40))
      )
    )
    assert(
      Set[Either[OCertError | ProviderDefect, Unit]](
        Left(OCertError.OpCertPostQuantum(PqRefused.Rejected)),
        Left(OCertError.OpCertPostQuantum(PqRefused.Malformed))
      ).contains(opCert(gate, sigma)),
      opCert(gate, sigma).toString
    )
    // a key of another scheme than the signature's: the transaction's ML-DSA-44 key
    val otherScheme = h.copy(issuerVkey = witness.vkey)
    assertEquals(
      opCert(gate, otherScheme),
      Left(OCertError.OpCertPostQuantum(PqRefused.Malformed))
    )
  }

  withGate("the gate on: a VRF certificate for another slot or under another setup is refused") {
    gate =>
      assertEquals(
        vrf(gate, leios, leios.slot + 1),
        Vrf.Result.PostQuantumRefused(PqRefused.Rejected)
      )
      val output = leios.copy(vrf = leios.vrf.copy(output = changed(leios.vrf.output, 0)))
      assertEquals(vrf(gate, output, leios.slot), Vrf.Result.PostQuantumRefused(PqRefused.Rejected))
  }

  withGate("the gate on: a witness of another message or with a changed signature is refused") {
    gate =>
      val w = witness
      assertEquals(gate.witness(w.vkey, w.signature, changed(w.message, 0)), Right(false))
      assertEquals(
        gate.witness(w.vkey, changed(w.signature, w.signature.size - 1), w.message),
        Right(false)
      )
      // a key of another scheme than the signature's: the header's FN-DSA-512 key
      assertEquals(gate.witness(leios.issuerVkey, w.signature, w.message), Right(false))
  }

  test("the gate on: classical values are refused without asking the verifier") {
    val h = header
    assertEquals(
      opCert(gateUnasked, h.copy(issuerVkey = classicalKey)),
      Left(OCertError.OpCertPostQuantum(PqRefused.NotTheObject))
    )
    assertEquals(
      opCert(
        gateUnasked,
        h.copy(opCert = h.opCert.copy(auth = Header.OpCert.Auth.Signed(classicalSignature)))
      ),
      Left(OCertError.OpCertPostQuantum(PqRefused.NotTheObject))
    )
    assertEquals(
      opCert(gateUnasked, h.copy(opCert = h.opCert.copy(hotVkey = h.issuerVkey))),
      Left(OCertError.HotKeyLength(901))
    )
    assertEquals(
      gateUnasked.witness(classicalKey, classicalSignature, witness.message),
      Right(false)
    )
    assertEquals(
      gateUnasked.witness(classicalKey, witness.signature, witness.message),
      Right(false)
    )
    val refused = Vrf.Result.PostQuantumRefused(PqRefused.NotTheObject)
    val in = input(leios.slot)
    val v = leios.vrf
    assertEquals(gateUnasked.praosVrf(in, classicalKey, v.proof, v.output), refused)
    assertEquals(
      gateUnasked.praosVrf(in, leios.vrfVkey, Bytes(Vector.fill(80)(3)), v.output),
      refused
    )
    assertEquals(gateUnasked.praosVrf(in, leios.vrfVkey, v.proof, v.output.take(64)), refused)
    assertEquals(gateUnasked.tpraosVrf(Bytes.empty, leios.vrfVkey, v.proof, v.output), refused)
  }

  // The header with the 32-byte string `field` written as one chunk of an indefinite string. Its
  // body is then not the bytes the pool signed, so what is tested is the refusal's place, before
  // any verifier is asked.
  private def chunked(field: Bytes): LeiosHeader =
    val raw = leios.raw.toArray.toVector
    val definite = (Vector(0x58, 0x20).map(_.toByte) ++ field.toArray.toVector)
    val at = raw.indexOfSlice(definite)
    assert(at >= 0 && raw.indexOfSlice(definite, at + 1) < 0, "the field is not found once")
    val written = raw.take(at) ++ (0x5f.toByte +: definite :+ 0xff.toByte) ++ raw.drop(at + 34)
    get(LeiosHeader.decode(Bytes(written)))

  test("the gate on: a chunked hot key, body hash or previous hash is refused, as Dingo refuses") {
    import LeiosHeader.DefiniteString
    assertEquals(LeiosHeader.chunkedStrings(leios.raw), Vector.empty)
    val cases = Vector(
      leios.opCert.hotVkey -> DefiniteString.HotKey,
      leios.bodyHash -> DefiniteString.BodyHash,
      leios.prevHash.getOrElse(fail("the header has a previous hash")) -> DefiniteString.PrevHash
    )
    cases.foreach { (field, name) =>
      val h = chunked(field)
      assertEquals(h.copy(raw = leios.raw, signable = leios.signable, hash = leios.hash), leios)
      assertEquals(LeiosHeader.chunkedStrings(h.raw), Vector(name))
      assertEquals(opCert(gateUnasked, h.dijkstraView), Left(OCertError.ChunkedString(name)))
    }
  }

  // The header with the string `field` replaced by `short` written as one chunk of an indefinite
  // string: a string of the classical size where the network's object stood.
  private def shortened(field: Bytes, short: Bytes): LeiosHeader =
    def head(size: Int): Vector[Byte] =
      (if size < 24 then Vector(0x40 + size)
       else if size < 256 then Vector(0x58, size)
       else Vector(0x59, size >> 8, size & 0xff)) .map(_.toByte)
    val raw = leios.raw.toArray.toVector
    val definite = head(field.size.toInt) ++ field.toArray.toVector
    val at = raw.indexOfSlice(definite)
    assert(at >= 0 && raw.indexOfSlice(definite, at + 1) < 0, "the field is not found once")
    val chunk = head(short.size.toInt) ++ short.toArray.toVector
    get(
      LeiosHeader.decode(
        Bytes(raw.take(at) ++ (0x5f.toByte +: chunk :+ 0xff.toByte) ++ raw.drop(at + definite.size))
      )
    )

  test("the gate on: a chunked hot key is refused in a certificate under a tag too") {
    import LeiosHeader.DefiniteString
    // the certificate's list, `84` and then the hot key written in chunks, with tag 6 in front
    val raw = chunked(leios.opCert.hotVkey).raw.toArray.toVector
    val list = Vector(0x84, 0x5f, 0x58, 0x20).map(_.toByte) ++ leios.opCert.hotVkey.toArray.toVector
    val at = raw.indexOfSlice(list)
    assert(at >= 0 && raw.indexOfSlice(list, at + 1) < 0, "the certificate is not found once")
    val h = get(LeiosHeader.decode(Bytes(raw.take(at) ++ (0xc6.toByte +: raw.drop(at)))))
    assertEquals(h.opCert.hotVkey, leios.opCert.hotVkey)
    assertEquals(LeiosHeader.chunkedStrings(h.raw), Vector(DefiniteString.HotKey))
    assertEquals(
      opCert(gateUnasked, h.dijkstraView),
      Left(OCertError.ChunkedString(DefiniteString.HotKey))
    )
  }

  test("the gate on: a chunked string of the classical size where an object stood is refused") {
    import LeiosHeader.DefiniteString
    def zeros(n: Int) = Bytes(Vector.fill(n)(0.toByte))
    // the four bytes a proof object begins with, then zeros (80 bytes, the classical size)
    val shortProof = leios.vrf.proof.take(4) ++ zeros(76)
    val cases = Vector(
      (leios.issuerVkey, zeros(32), DefiniteString.IssuerKey),
      (leios.vrfVkey, zeros(32), DefiniteString.VrfKey),
      (leios.vrf.proof, shortProof, DefiniteString.VrfProof),
      (leios.opCert.signature.getOrElse(Bytes.empty), zeros(64), DefiniteString.OpCertSignature),
      (leios.kesSignature, zeros(448), DefiniteString.KesSignature)
    )
    cases.foreach { (field, short, name) =>
      val h = shortened(field, short)
      assertEquals(LeiosHeader.chunkedStrings(h.raw), Vector(name))
      assertEquals(opCert(gateUnasked, h.dijkstraView), Left(OCertError.ChunkedString(name)))
    }
  }

  test("the gate off: a chunked hot key is read and reaches the signature checks") {
    val h = chunked(leios.opCert.hotVkey).dijkstraView
    assertEquals(
      opCert(Verdicts.Direct, h),
      opCert(Verdicts.Direct, header.copy(signable = h.signable))
    )
  }

  test("the gate on: the verifier's failure is a defect, never a refusal") {
    val defect = ProviderDefect.PostQuantum(PqShim.Failure.UnexpectedResult(-99))
    assertEquals(opCert(gateUnasked, header), Left(defect))
    assertEquals(
      gateUnasked.witness(witness.vkey, witness.signature, witness.message),
      Left(defect)
    )
    val result = vrf(gateUnasked, leios, leios.slot)
    assertEquals(
      result,
      Vrf.Result.PostQuantumDefect(PqShim.Failure.UnexpectedResult(-99))
    )
    assertEquals(ProviderDefect.ofVrf(result), Some(ProviderDefect.VrfVerifier(result)))
    val panicking = new Verdicts.PostQuantum(
      new PqVerifier:
        private def no = Left(PqShim.Failure.Panicked)
        def verifyObject(key: Bytes, message: Bytes, signature: Bytes) = no
        def kesVerifyObject(root: Bytes, period: Long, message: Bytes, signature: Bytes) = no
        def vrfVerify(key: Bytes, message: Bytes, output: Bytes, proof: Bytes) =
          no
      ,
      sum6
    )
    val panicked = ProviderDefect.PostQuantum(PqShim.Failure.Panicked)
    assertEquals(opCert(panicking, header), Left(panicked))
    assertEquals(
      panicking.witness(witness.vkey, witness.signature, witness.message),
      Left(panicked)
    )
    assertEquals(
      vrf(panicking, leios, leios.slot),
      Vrf.Result.PostQuantumDefect(PqShim.Failure.Panicked)
    )
    assertEquals(
      ProviderDefect.ofVrf(Vrf.Result.PostQuantumRefused(PqRefused.Rejected)),
      None
    )
  }

  test("the gate off: objects are refused as values of the wrong size, with no defect") {
    val direct = Verdicts.Direct
    opCert(direct, header) match
      case Left(_: OCertError.OpCertFailure) => ()
      case other => fail(s"expected the certificate refused, got $other")
    val result = vrf(direct, leios, leios.slot)
    result match
      case Vrf.Result.Malformed(_) => assertEquals(ProviderDefect.ofVrf(result), None)
      case other                   => fail(s"expected Malformed, got $other")
    assertEquals(direct.witness(witness.vkey, witness.signature, witness.message), Right(false))
  }
