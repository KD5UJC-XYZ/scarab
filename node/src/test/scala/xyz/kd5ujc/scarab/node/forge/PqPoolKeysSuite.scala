// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Applicative
import cats.effect.{IO, Ref}
import cats.mtl.{Handle, Tell}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import munit.CatsEffectSuite
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.crypto.pq.{
  GouroborosMlDsaKesVectors,
  PqOpCerts,
  PqAlgorithm,
  PqCrypto,
  PqKesKey,
  PqKesScheme,
  PqKind,
  PqObject,
  PqRefused,
  PqShim,
  PqShimLibrary,
  PqVrfKey,
  VrfParamsSeed,
  PqPlutusBuiltins
}
import xyz.kd5ujc.scarab.crypto.pq.jvm.{
  FnDsaLeafSigner,
  JvmKesKey,
  JvmOperation,
  JvmVerifier,
  JvmVrfKey
}
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, PraosVrfCertificate as Vrf}
import xyz.kd5ujc.scarab.ledger.{
  ForgeError,
  ForgeKeyProblem,
  Header,
  NativeLibraryError,
  NativeLibraryProblem,
  NodeError,
  Nonce,
  OCertError,
  OCertRules,
  PqFixtures,
  Verdicts
}
import xyz.kd5ujc.scarab.node.{Main, PqBackend}
import xyz.kd5ujc.scarab.node.log.{Line, Log, NodeEvent, Traced}

/** A pool's key files as bursa 8421712 writes them for Dingo's post-quantum prototype, read, used
  * and written back by [[PoolKeys.PostQuantum]], and what they sign checked by the verdicts of the
  * same network ([[Verdicts.PostQuantum]]), the VRF key proved by the library or by the JVM. The
  * keys are made here from fixed seeds through the library; skipped where the library of
  * `native/pqshim` is not built. The keys of the KES schemes over ML-DSA-44, which the library does
  * not compute, are made on the JVM and checked against gouroboros v0.227.4's vectors
  * ([[GouroborosMlDsaKesVectors]]), with no library.
  */
class PqPoolKeysSuite extends CatsEffectSuite:
  // The JVM-prover test below runs both provers over sixty slots, and the JVM's VRF proving is slow
  // by nature: 15 to 24 seconds a run on a loaded machine, close to munit's 30-second default. The
  // longer bound is a deliberate choice for that slowness; it hides no failure, which every test
  // here reports by its assertions, never by its time.
  override def munitIOTimeout: FiniteDuration = 2.minutes

  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))
  private val setup: VrfParamsSeed = VrfParamsSeed.fromBytes(bytes(32, 0x42)).get
  private def gate(scheme: PqKesScheme): PqCrypto.Enabled =
    new PqCrypto.Enabled(setup, scheme, PqOpCerts.InEveryHeader, PqPlutusBuiltins.Closed)

  private def get[A](e: Either[PqShim.Failure, A]): A = e.fold(f => fail(f.toString), identity)
  private def loaded[A](e: Either[ForgeError, A]): A = e.fold(f => fail(f.message), identity)

  /** A key written back by either protocol: the atomic exchange, or the rename where the kernel or
    * the file system has no exchange (as [[KesFiles.persist]] falls back to it).
    */
  private def assertWritten(persisted: Persisted, clue: String)(using munit.Location): Unit =
    persisted match
      case Persisted.Written(WriteProtocol.Exchanged | WriteProtocol.Renamed(_)) => ()
      case other => fail(s"$clue: not written back: $other")

  private def head(major: Int, n: Int): Bytes =
    val m = major << 5
    if n < 24 then Bytes(Vector((m | n).toByte))
    else if n < 0x100 then Bytes(Vector((m | 24).toByte, n.toByte))
    else Bytes(Vector((m | 25).toByte, (n >> 8).toByte, n.toByte))
  private def bstr(b: Bytes): Bytes = head(2, b.size.toInt) ++ b

  private def envelope(typ: String, cbor: Bytes): String =
    s"""{"type":"$typ","description":"","cborHex":"${cbor.hex}"}"""

  private final case class Files3(vrf: Path, kes: Path, opCert: Path, cold: Bytes, root: Bytes)

  private def mode(file: Path, permissions: String): Unit =
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions)): Unit

  /** The three files of a pool whose certificate starts at `start`, in `dir`. */
  private def written(
      network: PqShim.Network,
      scheme: PqKesScheme,
      dir: Path,
      start: Int,
      certified: Bytes => Bytes = identity
  ): Files3 =
    val coldSeed = bytes(32, 1)
    val cold = get(network.shim.publicKeyObject(PqAlgorithm.FnDsa512, coldSeed))
    val data = get(network.shim.kesKeyGenerate(scheme, bytes(32, 2)))
    val root =
      PqKesKey.stored(network, scheme, 0, data.toArray).fold(f => fail(f.toString), identity)
    val cert = Header.OpCert(root.verificationKey, 0, start, Bytes.empty)
    val sigma = get(
      network.shim
        .signObject(PqAlgorithm.FnDsa512, coldSeed, certified(OCertRules.postQuantumSignable(cert)))
    )
    val files = Files3(
      dir.resolve("vrf.skey"),
      dir.resolve("kes.skey"),
      dir.resolve("opcert.cert"),
      cold,
      root.verificationKey
    )
    Files.writeString(files.vrf, envelope(PqVrfKey.EnvelopeType, bstr(bytes(32, 3))))
    mode(files.vrf, "rw-------")
    Files.writeString(
      files.kes,
      envelope(PqKesKey.EnvelopeType, head(4, 2) ++ head(0, 0) ++ bstr(data))
    )
    mode(files.kes, "rw-------")
    Files.writeString(
      files.opCert,
      envelope(
        PoolKeys.PostQuantumOpCertType,
        head(4, 2) ++ head(4, 4) ++ bstr(root.verificationKey) ++ head(0, 0) ++ head(0, start) ++
          bstr(sigma) ++ bstr(cold)
      )
    )
    files

  private def withNetwork(name: String)(body: (PqShim.Network, Path) => Unit)(using
      munit.Location
  ): Unit =
    test(name) {
      assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
      PqShimLibrary.network(setup).use { found =>
        IO.blocking {
          val dir = Files.createTempDirectory("pq-pool-keys")
          body(found.fold(why => fail(why.toString), identity), dir)
        }
      }
    }

  private val schemes = List(PqKesScheme.Sum6FnDsa512, PqKesScheme.HashedCompactSum6FnDsa512)

  withNetwork("the three files load, belong together and name the pool") { (network, dir) =>
    schemes.foreach { scheme =>
      val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), 0)
      given PoolKeys = new PoolKeys.PostQuantum(network, gate(scheme))
      val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
      assertEquals(c.coldVkey, files.cold)
      assertEquals(c.opCert.hotVkey, files.root)
      assertEquals(c.kes.period, 0)
      assertEquals(c.kes.verificationKey, files.root)
      assertEquals(c.poolId, xyz.kd5ujc.scarab.crypto.Blake2b.hash224.hash(files.cold))
      assertEquals(c.vrf.publicKey, get(network.vrfPublicKeyObject(bytes(32, 3).toArray)))
    }
  }

  withNetwork("a signing key file its group or others can reach is refused, at each read") {
    (network, dir) =>
      val scheme = PqKesScheme.HashedCompactSum6FnDsa512
      given PoolKeys = new PoolKeys.PostQuantum(network, gate(scheme))
      val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), 0)
      def refusal(file: Path, bits: Int): Either[ForgeError, Unit] =
        Left(ForgeError.KeyFile(file.toString, ForgeKeyProblem.GroupOrOtherPermissions(bits)))
      def read: Either[ForgeError, Unit] =
        KeyFiles.load(files.vrf, files.kes, files.opCert).map(_ => ())
      assertEquals(read, Right(()))
      // Dingo's loader refuses `mode & 0o077 != 0` (`keystore/keyfile_unix.go:26-40`)
      List("rw-r-----" -> 0x1a0, "rw----r--" -> 0x184, "rw--w----" -> 0x190, "rw------x" -> 0x181)
        .foreach { (permissions, bits) =>
          mode(files.kes, permissions)
          assertEquals(read, refusal(files.kes, bits), permissions)
          // the read a reload makes, which leaves the file as it is
          assertEquals(
            KesFiles.recover(files.kes).map(_ => ()),
            refusal(files.kes, bits),
            permissions
          )
          mode(files.kes, "rw-------")
          mode(files.vrf, permissions)
          assertEquals(read, refusal(files.vrf, bits), permissions)
          mode(files.vrf, "rw-------")
        }
      mode(files.kes, "r--------")
      assertEquals(read, Right(()))
      // the certificate is no secret: Dingo reads it as any file
      mode(files.opCert, "rw-r--r--")
      assertEquals(read, Right(()))
  }

  withNetwork("a reload admits the files by the network's cryptography, and refuses another's") {
    (network, dir) =>
      val scheme = PqKesScheme.HashedCompactSum6FnDsa512
      val keys = new PoolKeys.PostQuantum(network, gate(scheme))
      given PoolKeys = keys
      def candidate(files: Files3): HotCredentials =
        val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
        HotCredentials(c.kes, c.opCert, c.coldVkey)
      val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), 0)
      val pool = xyz.kd5ujc.scarab.crypto.Blake2b.hash224.hash(files.cold)
      val found = candidate(files)
      def decide(c: HotCredentials, by: PoolKeys): Either[ReloadRefusal, Unit] =
        HotKeys.validate(pool, None, c, 0, Some(0), ForgedChain.config, by)
      assertEquals(decide(found, keys), Right(()))
      // the classical check, which a reload ran whatever the network, cannot read the certificate
      assert(decide(found, PoolKeys.Classical).isLeft)
      // a certificate the cold key signed for another counter
      val other = get(
        network.shim.signObject(
          PqAlgorithm.FnDsa512,
          bytes(32, 1),
          OCertRules.postQuantumSignable(found.opCert.copy(sequence = 1))
        )
      )
      assertEquals(
        decide(
          found.copy(opCert = found.opCert.copy(auth = Header.OpCert.Auth.Signed(other))),
          keys
        ),
        Left(ReloadRefusal.BadCertificateSignature)
      )
  }

  withNetwork("what the keys sign, the network's verdicts accept: a header's three checks") {
    (network, dir) =>
      schemes.foreach { scheme =>
        val start = 0
        val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), start)
        given PoolKeys = new PoolKeys.PostQuantum(network, gate(scheme))
        val verdicts = new Verdicts.PostQuantum(network, gate(scheme))
        val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
        // the fixture's header with this pool's issuer, certificate and VRF certificate, signed in
        // the period of its slot with the key evolved there
        val fixture: Header.Shelley =
          PqFixtures.header.map(_.dijkstraView).getOrElse(fail("fixture"))
        val period = (fixture.slot / PqFixtures.slotsPerKesPeriod).toInt
        assertEquals(c.kes.evolveTo(period - start), Right(()))
        val nonce = Nonce.Hash(bytes(32, 9))
        val cert = loaded(
          Leadership.decide(
            fixture.slot,
            nonce,
            Leadership.Evaluator.of(c.vrf),
            1,
            1,
            Leader.Fraction.checked(1, 1).toOption.get
          )
        )
        assertEquals(cert.output.size.toInt, 128)
        val input = Vrf.Input
          .create(
            Vrf.Slot.fromBigInt(fixture.slot).toOption.get,
            Vrf.Hash32.fromBytes(bytes(32, 9)).toOption.get
          )
          .toOption
          .get
        assertEquals(
          verdicts.praosVrf(input, c.vrf.publicKey, cert.proof, cert.output),
          Vrf.Result.VerifiedCertificate(cert.output)
        )
        val signature = c.kes.sign(fixture.signable).fold(f => fail(f.toString), identity)
        val forged = fixture.copy(
          issuerVkey = c.coldVkey,
          vrfVkey = c.vrf.publicKey,
          opCert = c.opCert,
          kesSignature = signature
        )
        assertEquals(
          verdicts.opCert(forged, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions),
          Right(())
        )
        // the classical verdicts refuse the same header, and another scheme's network its signature
        assert(
          Verdicts.Direct
            .opCert(forged, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)
            .isLeft
        )
        val other = schemes.filterNot(_ == scheme).head
        assert(
          new Verdicts.PostQuantum(network, gate(other))
            .opCert(forged, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)
            .isLeft
        )
      }
  }

  withNetwork("the evolved key is written back in bursa's layout and read again where it was") {
    (network, dir) =>
      schemes.foreach { scheme =>
        val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), 0)
        given PoolKeys = new PoolKeys.PostQuantum(network, gate(scheme))
        val key = loaded(summon[PoolKeys].kesSigningKey(files.kes))
        assertEquals(key.evolveTo(25), Right(()))
        assertWritten(KesFiles.persist(files.kes, key), s"$scheme")
        val (typ, raw) = loaded(KeyFiles.envelope("kes.skey", Files.readString(files.kes)))
        assertEquals(typ, PqKesKey.EnvelopeType)
        Cbor.decode(raw).map(_.value) match
          case Right(Value.Arr(Vector(period, data))) =>
            assertEquals(period.value, Value.UInt(25))
            assertEquals(data.value, Value.ByteString(key.toBytes))
          case other => fail(s"not [period, data]: $other")
        val again = loaded(KesFiles.recover(files.kes))
        assertEquals(again.period, 25)
        assert(again.sameMaterial(key))
        assertEquals(again.verificationKey, files.root)
        assertEquals(KesFiles.persist(files.kes, again), Persisted.Unchanged)
      }
  }

  /** The keys of a JVM block producer as the node makes them: the certificate checked, the VRF key
    * proved and the KES key computed and signed with on the JVM, over `leaf`.
    */
  private def jvmProducer(jvm: JvmVerifier, leaf: FnDsaLeafSigner, scheme: PqKesScheme): PoolKeys =
    new PoolKeys.PostQuantum(
      gate(scheme),
      jvm,
      PoolKeys.VrfProver.Jvm(jvm),
      PoolKeys.KesSigner.Jvm(jvm, leaf)
    )

  test(
    "a key file read by the library's KES key and by the JVM's is the same hot key, and either reads what the other writes back"
  ) {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    PqShimLibrary.network(setup).use { found =>
      val network = found.fold(why => fail(why.toString), identity)
      for
        jvm <- IO(JvmVerifier(setup))
        leaf <- FnDsaLeafSigner.Jvm.make[IO]
        _ <- IO.blocking(schemes.foreach(sameHotKey(network, jvm, leaf, _)))
        calls <- jvm.calls.stats[IO].map(_.toMap)
      yield
        // per scheme: a key read by the load, by the write-back's read-back and by the recovery;
        // one signature; the evolution to the fixture's period and three more
        assert(calls(JvmOperation.KesKeyRoot) >= 2L * 3L, s"${calls(JvmOperation.KesKeyRoot)}")
        assertEquals(calls(JvmOperation.KesKeySign), 2L)
        assert(calls(JvmOperation.KesKeyUpdate) >= 2L * 3L, s"${calls(JvmOperation.KesKeyUpdate)}")
        // the certificate is checked on the JVM, at the load and by the JVM's verdicts
        assert(calls(JvmOperation.VerifyFnDsa512) >= 2L, s"${calls(JvmOperation.VerifyFnDsa512)}")
    }
  }

  /** A pool's files read with the library's keys and with a JVM block producer's: the same hot key
    * at every step, a header signed by the JVM's that the verdicts of either accept, and the key
    * file each writes back read by the other.
    */
  private def sameHotKey(
      network: PqShim.Network,
      jvm: JvmVerifier,
      leaf: FnDsaLeafSigner,
      scheme: PqKesScheme
  ): Unit =
    val dir = Files.createTempDirectory("pq-pool-keys")
    val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), 0)
    val library = new PoolKeys.PostQuantum(network, gate(scheme))
    val ours = jvmProducer(jvm, leaf, scheme)
    val theirs = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert)(using library))
    val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert)(using ours))
    assert(c.kes.isInstanceOf[JvmKesKey], c.kes.getClass.toString)
    assert(theirs.kes.isInstanceOf[PqKesKey], theirs.kes.getClass.toString)
    assertEquals(c.kes.verificationKey, theirs.kes.verificationKey, s"$scheme")
    assertEquals(c.kes.verificationKey, files.root, s"$scheme")
    assertEquals(c.kes.period, theirs.kes.period, s"$scheme")
    assertEquals(c.kes.toBytes, theirs.kes.toBytes, s"$scheme")
    assertEquals(c.opCert, theirs.opCert, s"$scheme")
    assertEquals(c.coldVkey, theirs.coldVkey, s"$scheme")
    assertEquals(c.poolId, theirs.poolId, s"$scheme")
    // the JVM's key signs in the period of the fixture's slot a header the verdicts of either
    // implementation accept
    val fixture: Header.Shelley =
      PqFixtures.header.map(_.dijkstraView).getOrElse(fail("fixture"))
    val period = (fixture.slot / PqFixtures.slotsPerKesPeriod).toInt
    assert(period + 5 < PqKesKey.Periods, s"the fixture's period $period leaves five more")
    assertEquals(c.kes.evolveTo(period), Right(()))
    assertEquals(theirs.kes.evolveTo(period), Right(()))
    assertEquals(c.kes.toBytes, theirs.kes.toBytes, s"$scheme, period $period")
    val forged = fixture.copy(
      issuerVkey = c.coldVkey,
      vrfVkey = c.vrf.publicKey,
      opCert = c.opCert,
      kesSignature = c.kes.sign(fixture.signable).fold(f => fail(f.toString), identity)
    )
    List[Verdicts](
      new Verdicts.PostQuantum(network, gate(scheme)),
      new Verdicts.PostQuantum(jvm, gate(scheme))
    ).foreach(verdicts =>
      assertEquals(
        verdicts.opCert(forged, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions),
        Right(()),
        s"$scheme"
      )
    )
    // what the JVM's key writes back, the library's reads, and the other way round
    assertEquals(c.kes.evolveTo(period + 3), Right(()))
    assertWritten(KesFiles.persist(files.kes, c.kes)(using ours), "the JVM's key")
    val read = loaded(library.kesSigningKey(files.kes))
    assertEquals(read.period, period + 3)
    assertEquals(read.toBytes, c.kes.toBytes)
    assertEquals(theirs.kes.evolveTo(period + 5), Right(()))
    assertWritten(KesFiles.persist(files.kes, theirs.kes)(using library), "the library's key")
    val again = loaded(KesFiles.recover(files.kes)(using ours))
    assert(again.isInstanceOf[JvmKesKey], again.getClass.toString)
    assertEquals(again.period, period + 5)
    assertEquals(again.toBytes, theirs.kes.toBytes)
    assertEquals(again.verificationKey, files.root)
    assertEquals(KesFiles.persist(files.kes, again)(using ours), Persisted.Unchanged)
    List(read, again, c.kes, theirs.kes).foreach(_.forget())

  test("the log says which signs: the implementation of the KES key's leaf") {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    PqShimLibrary.network(setup).use { found =>
      for
        jvm <- IO(JvmVerifier(setup))
        leaf <- FnDsaLeafSigner.Jvm.make[IO]
      yield
        val network = found.fold(why => fail(why.toString), identity)
        val fnDsa = PqKesScheme.Sum6FnDsa512
        assertEquals(
          PqBackend.signing(fnDsa, PoolKeys.KesSigner.Library(network)),
          PqBackend.Shim
        )
        assertEquals(
          PqBackend.signing(
            fnDsa,
            PoolKeys.KesSigner.Jvm(jvm, FnDsaLeafSigner.Library(network.shim))
          ),
          PqBackend.Shim
        )
        assertEquals(PqBackend.signing(fnDsa, PoolKeys.KesSigner.Jvm(jvm, leaf)), PqBackend.Jvm)
        // over ML-DSA-44 the JVM's own leaf signs, whatever the FN-DSA leaf given
        mlDsaSchemes.foreach(scheme =>
          assertEquals(
            PqBackend.signing(
              scheme,
              PoolKeys.KesSigner.Jvm(jvm, FnDsaLeafSigner.Library(network.shim))
            ),
            PqBackend.Jvm
          )
        )
    }
  }

  withNetwork("keys of another kind, scheme or certificate are refused, each with its reason") {
    (network, dir) =>
      val files = written(network, PqKesScheme.Sum6FnDsa512, Files.createTempDirectory(dir, "a"), 0)
      val sum6: PoolKeys = new PoolKeys.PostQuantum(network, gate(PqKesScheme.Sum6FnDsa512))
      val compact: PoolKeys =
        new PoolKeys.PostQuantum(network, gate(PqKesScheme.HashedCompactSum6FnDsa512))
      // the other scheme's network: the key's data is of another size
      assertEquals(
        compact.kesSigningKey(files.kes).left.toOption,
        Some(ForgeError.KesKey(files.kes.toString, PqKesKey.Failure.KeyLength(2338, 608)))
      )
      // a classical network reads no post-quantum file, and a post-quantum one no classical type
      def wrongType(e: Either[ForgeError, ?]): Boolean = e.left.exists {
        case ForgeError.KeyFile(_, ForgeKeyProblem.EnvelopeType(_, _)) => true
        case _                                                         => false
      }
      assert(wrongType(PoolKeys.Classical.kesSigningKey(files.kes)))
      assert(wrongType(PoolKeys.Classical.vrfSigningKey(files.vrf)))
      assert(wrongType(PoolKeys.Classical.opCert("c", Files.readString(files.opCert))))
      assert(
        wrongType(sum6.opCert("c", envelope(KeyFiles.OpCertType, head(4, 2) ++ head(4, 4))))
      )
      // a certificate its cold key did not sign
      val forgedDir = Files.createTempDirectory(dir, "b")
      val unsigned =
        written(network, PqKesScheme.Sum6FnDsa512, forgedDir, 0, _ ++ Bytes(Vector(0.toByte)))
      assertEquals(
        KeyFiles.load(unsigned.vrf, unsigned.kes, unsigned.opCert)(using sum6).left.toOption,
        Some(ForgeError.CertificateSignatureRejected)
      )
      // a KES key the certificate does not name
      Files.writeString(
        unsigned.kes,
        envelope(
          PqKesKey.EnvelopeType,
          head(4, 2) ++ head(0, 0) ++ bstr(
            get(network.shim.kesKeyGenerate(PqKesScheme.Sum6FnDsa512, bytes(32, 7)))
          )
        )
      )
      assert(
        KeyFiles
          .load(files.vrf, unsigned.kes, files.opCert)(using sum6)
          .left
          .exists {
            case ForgeError.KesKeyNotCertified(_, _) => true
            case _                                   => false
          }
      )
      // a KES file that holds a byte string, the classical layout, under the post-quantum type
      Files.writeString(unsigned.kes, envelope(PqKesKey.EnvelopeType, bstr(bytes(608, 1))))
      assert(sum6.kesSigningKey(unsigned.kes).left.exists {
        case ForgeError.KeyFile(_, ForgeKeyProblem.KesKeyFields(_)) => true
        case _                                                      => false
      })
  }

  withNetwork(
    "under operational certificate reuse a header introduces its certificate with the pool's cold key, or carries no signature"
  ) { (network, dir) =>
    val scheme = PqKesScheme.Sum6FnDsa512
    val files = written(network, scheme, Files.createTempDirectory(dir, "pool"), 0)
    given PoolKeys = new PoolKeys.PostQuantum(network, gate(scheme))
    val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
    val fixture: Header.Shelley =
      PqFixtures.header.map(_.dijkstraView).getOrElse(fail("fixture"))
    assertEquals(
      c.kes.evolveTo((fixture.slot / PqFixtures.slotsPerKesPeriod).toInt),
      Right(())
    )
    val signature = c.kes.sign(fixture.signable).fold(f => fail(f.toString), identity)
    val sigma = c.opCert.signature.getOrElse(fail("a certificate file holds its signature"))
    def header(issuer: Bytes, auth: Header.OpCert.Auth): Header.Shelley =
      fixture.copy(
        issuerVkey = issuer,
        opCert = c.opCert.copy(auth = auth),
        kesSignature = signature
      )
    val reusing =
      new Verdicts.PostQuantum(
        network,
        PqCrypto.Enabled(setup, scheme, PqOpCerts.Reused, PqPlutusBuiltins.Closed)
      )
    val inEveryHeader = new Verdicts.PostQuantum(network, gate(scheme))
    def verdict(verdicts: Verdicts, h: Header.Shelley) =
      verdicts.opCert(h, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)
    val introduced = header(c.poolId, Header.OpCert.Auth.Introduced(c.coldVkey, sigma))
    val reused = header(c.poolId, Header.OpCert.Auth.Reused)
    val signed = header(c.coldVkey, Header.OpCert.Auth.Signed(sigma))
    assertEquals(verdict(reusing, introduced), Right(()))
    // nothing in the header shows the cold key's consent: the chain-dependent state decides
    assertEquals(verdict(reusing, reused), Right(()))
    assertEquals(verdict(inEveryHeader, signed), Right(()))
    // the cold key is not the pool's
    assertEquals(
      verdict(reusing, header(bytes(28, 9), Header.OpCert.Auth.Introduced(c.coldVkey, sigma))),
      Left(OCertError.ColdKeyHash)
    )
    // the cold key signed something else
    val other = get(
      network.shim.signObject(
        PqAlgorithm.FnDsa512,
        bytes(32, 1),
        OCertRules.postQuantumSignable(c.opCert.copy(sequence = 1))
      )
    )
    assertEquals(
      verdict(reusing, header(c.poolId, Header.OpCert.Auth.Introduced(c.coldVkey, other))),
      Left(OCertError.OpCertPostQuantum(PqRefused.Rejected))
    )
    // the form is the one of the network's setting, both ways, and never a classical network's
    assertEquals(verdict(reusing, signed), Left(OCertError.OpCertForm))
    assertEquals(verdict(inEveryHeader, introduced), Left(OCertError.OpCertForm))
    assertEquals(verdict(inEveryHeader, reused), Left(OCertError.OpCertForm))
    assertEquals(verdict(Verdicts.Direct, reused), Left(OCertError.OpCertForm))
    assertEquals(verdict(Verdicts.Direct, introduced), Left(OCertError.OpCertForm))
  }

  test(
    "a pool's key file proved on the JVM leads the slots it leads with the library, proofs only for those"
  ) {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    val scheme = PqKesScheme.Sum6FnDsa512
    val nonce = bytes(32, 0x5e)
    val half = Leader.Fraction.checked(1, 2).toOption.get
    val slots = (1000 until 1060).map(BigInt(_)).toVector
    def alpha(slot: BigInt): Bytes =
      Vrf.Input
        .create(Vrf.Slot.fromBigInt(slot).toOption.get, Vrf.Hash32.fromBytes(nonce).toOption.get)
        .flatMap(Vrf.alpha)
        .toOption
        .get
    def schedule(key: xyz.kd5ujc.scarab.crypto.vrf.VrfSigningKey) =
      slots.map(slot =>
        slot -> (Leadership.check(slot, Nonce.Hash(nonce), key, 1, 1, half) match
          case Right(cert)                   => Some(cert)
          case Left(ForgeError.NotLeader(_)) => None
          case Left(other)                   => fail(s"slot $slot: ${other.message}"))
      )
    PqShimLibrary.network(setup).use { found =>
      val network = found.fold(why => fail(why.toString), identity)
      for
        jvm <- IO(JvmVerifier(setup))
        leaf <- FnDsaLeafSigner.Jvm.make[IO]
        led <- IO.blocking {
          val files = written(network, scheme, Files.createTempDirectory("pq-pool-keys"), 0)
          val library = new PoolKeys.PostQuantum(network, gate(scheme))
          val onJvm = jvmProducer(jvm, leaf, scheme)
          val theirs = loaded(library.vrfSigningKey(files.vrf))
          val ours = loaded(onJvm.vrfSigningKey(files.vrf))
          assertEquals(ours.publicKey, theirs.publicKey)
          // the credentials of a JVM block producer: the JVM's VRF key and KES key
          val c = {
            given PoolKeys = onJvm
            loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
          }
          assert(c.vrf.isInstanceOf[JvmVrfKey], c.vrf.getClass.toString)
          assert(c.kes.isInstanceOf[JvmKesKey], c.kes.getClass.toString)
          val withLibrary = schedule(theirs)
          val withJvm = schedule(ours)
          val led = withLibrary.collect { case (slot, Some(_)) => slot }
          assert(led.nonEmpty && led.sizeIs < slots.size, s"led ${led.size} of ${slots.size}")
          assertEquals(withJvm.collect { case (slot, Some(_)) => slot }, led)
          withLibrary.zip(withJvm).foreach { case ((slot, mine), (_, jvms)) =>
            assertEquals(jvms.map(_.output), mine.map(_.output), s"slot $slot")
            jvms.foreach { cert =>
              assertEquals(
                network.vrfVerify(ours.publicKey, alpha(slot), cert.output, cert.proof),
                Right(true)
              )
              assertEquals(
                jvm.vrfVerify(ours.publicKey, alpha(slot), cert.output, cert.proof),
                Right(true)
              )
            }
          }
          led
        }
        calls <- jvm.calls.stats[IO].map(_.toMap)
      yield
        // every slot's output once, and a proof for each slot led only
        assertEquals(calls(JvmOperation.VrfOutput), slots.size.toLong)
        assertEquals(calls(JvmOperation.VrfProve), led.size.toLong)
    }
  }

  /** A `Log` that keeps every line. */
  private def collecting(lines: Ref[IO, Vector[Line]]): Log[IO] = new Tell[IO, Line]:
    def functor = Applicative[IO]
    def tell(line: Line) = lines.update(_ :+ line)

  test(
    "a JVM block producer loads no library: its keys prove and sign on the JVM, and the log says so"
  ) {
    // the library makes the pool's files and checks the header; the node's cryptography does not
    // load it
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    val scheme = PqKesScheme.HashedCompactSum6FnDsa512
    PqShimLibrary.network(setup).use { found =>
      val network = found.fold(why => fail(why.toString), identity)
      val files = written(network, scheme, Files.createTempDirectory("pq-pool-keys"), 0)
      val forge = Main.ForgeFiles(files.vrf, files.kes, files.opCert)
      for
        lines <- Ref[IO].of(Vector.empty[Line])
        _ <- Handle
          .allow[NodeError] {
            given Log[IO] = collecting(lines)
            Main.cryptography(gate(scheme), PqBackend.Jvm, Some(forge)).use { crypto =>
              IO.blocking {
                assertEquals(crypto.shim, None, "no library is loaded")
                assert(crypto.jvm.isDefined, "the JVM's calls are counted")
                val signing = crypto.signing.getOrElse(fail("a block producer signs"))
                assertEquals(signing.files, forge)
                given PoolKeys = signing.keys
                val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
                assert(c.vrf.isInstanceOf[JvmVrfKey], c.vrf.getClass.toString)
                assert(c.kes.isInstanceOf[JvmKesKey], c.kes.getClass.toString)
                val fixture: Header.Shelley =
                  PqFixtures.header.map(_.dijkstraView).getOrElse(fail("fixture"))
                assertEquals(
                  c.kes.evolveTo((fixture.slot / PqFixtures.slotsPerKesPeriod).toInt),
                  Right(())
                )
                val forged = fixture.copy(
                  issuerVkey = c.coldVkey,
                  vrfVkey = c.vrf.publicKey,
                  opCert = c.opCert,
                  kesSignature = c.kes.sign(fixture.signable).fold(f => fail(f.toString), identity)
                )
                List(crypto.verdicts, new Verdicts.PostQuantum(network, gate(scheme))).foreach(
                  verdicts =>
                    assertEquals(
                      verdicts
                        .opCert(forged, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions),
                      Right(())
                    )
                )
                c.kes.forget()
              }
            }
          }
          .rescue(e => IO(fail(e.message)))
        logged <- lines.get
      yield assertEquals(
        logged,
        Vector(
          Traced[NodeEvent].line(
            NodeEvent.PostQuantumCryptography(
              PqBackend.Jvm,
              Some(PqBackend.Jvm),
              Some(PqBackend.Jvm)
            )
          )
        )
      )
    }
  }

  // ---- the KES schemes over ML-DSA-44 (dingo 8fcc6221c `config/cardano/pq.go:40-57`), which the
  // library does not compute: on the JVM alone

  private val mlDsaSchemes =
    List(PqKesScheme.Sum6MlDsa44, PqKesScheme.HashedCompactSum6MlDsa44)

  private def sha256(b: Bytes): Bytes =
    Bytes.wrap(java.security.MessageDigest.getInstance("SHA-256").digest(b.toArray))

  /** The object `0x01 || algId || kind || body` (gouroboros 21e6ecb575 `pqcrypto/object.go`). */
  private def pqObject(algorithm: PqAlgorithm, kind: PqKind, body: Bytes): Bytes =
    val id = algorithm.id
    Bytes(Vector(PqObject.Version.toByte, (id >>> 8).toByte, id.toByte, kind.tag.toByte)) ++ body

  /** The `cborHex` of the key file at `file`. */
  private def cborOf(file: Path): Bytes =
    val hex = io.circe.parser
      .parse(Files.readString(file))
      .flatMap(_.hcursor.get[String]("cborHex"))
      .fold(e => fail(e.toString), identity)
    Bytes.fromHex(hex).fold(e => fail(e.toString), identity)

  /** The three files of a pool of a network over `scheme`, made on the JVM: the KES key of the
    * first seed of gouroboros v0.227.4's vectors, in the file bursa writes for it, the FN-DSA-512
    * cold key that signs the certificate (the cold key's scheme is the KES leaf's,
    * `pqcrypto/sign.go:199-221`), and a VRF seed.
    */
  private def writtenOnJvm(
      jvm: JvmVerifier,
      leaf: FnDsaLeafSigner,
      scheme: PqKesScheme,
      dir: Path
  ): (Files3, GouroborosMlDsaKesVectors.Key) =
    def made[A](e: Either[PqKesKey.Failure, A]): A = e.fold(f => fail(f.toString), identity)
    val vectors = GouroborosMlDsaKesVectors.schemes.find(_.scheme == scheme).getOrElse(fail("none"))
    val theirs = vectors.keys.head
    val key = made(JvmKesKey.generated(jvm.calls, leaf, scheme, theirs.seed))
    val kesCbor = head(4, 2) ++ head(0, 0) ++ bstr(key.toBytes)
    assertEquals(sha256(kesCbor), theirs.periods.head.keyFile, s"$scheme: bursa's file")
    val coldSeed = bytes(32, 1).toArray
    val cold = pqObject(PqAlgorithm.FnDsa512, PqKind.PublicKey, made(leaf.publicKey(coldSeed)))
    val cert = Header.OpCert(key.verificationKey, 0, 0, Bytes.empty)
    val sigma = pqObject(
      PqAlgorithm.FnDsa512,
      PqKind.Signature,
      made(leaf.expand(coldSeed).flatMap(leaf.sign(_, OCertRules.postQuantumSignable(cert))))
    )
    val files = Files3(
      dir.resolve("vrf.skey"),
      dir.resolve("kes.skey"),
      dir.resolve("opcert.cert"),
      cold,
      key.verificationKey
    )
    key.forget()
    Files.writeString(files.vrf, envelope(PqVrfKey.EnvelopeType, bstr(bytes(32, 3))))
    mode(files.vrf, "rw-------")
    Files.writeString(files.kes, envelope(PqKesKey.EnvelopeType, kesCbor))
    mode(files.kes, "rw-------")
    Files.writeString(
      files.opCert,
      envelope(
        PoolKeys.PostQuantumOpCertType,
        head(4, 2) ++ head(4, 4) ++ bstr(key.verificationKey) ++ head(0, 0) ++ head(0, 0) ++
          bstr(sigma) ++ bstr(cold)
      )
    )
    (files, theirs)

  test(
    "a pool's files over ML-DSA-44 KES load, sign a header the verdicts accept, evolve and are written back as bursa writes them, with no library"
  ) {
    for
      jvm <- IO(JvmVerifier(setup))
      leaf <- FnDsaLeafSigner.Jvm.make[IO]
      _ <- IO.blocking(mlDsaSchemes.foreach { scheme =>
        val (files, theirs) =
          writtenOnJvm(jvm, leaf, scheme, Files.createTempDirectory("pq-pool-keys-ml-dsa"))
        given PoolKeys = jvmProducer(jvm, leaf, scheme)
        val c = loaded(KeyFiles.load(files.vrf, files.kes, files.opCert))
        assert(c.kes.isInstanceOf[JvmKesKey], c.kes.getClass.toString)
        assertEquals(c.kes.verificationKey, theirs.root, s"$scheme: gouroboros's root")
        assertEquals(c.kes.period, 0)
        assertEquals(c.opCert.hotVkey, theirs.root)
        assertEquals(c.coldVkey, files.cold)
        val fixture: Header.Shelley =
          PqFixtures.header.map(_.dijkstraView).getOrElse(fail("fixture"))
        val period = (fixture.slot / PqFixtures.slotsPerKesPeriod).toInt
        assert(period + 3 < PqKesKey.Periods, s"the fixture's period $period leaves three more")
        assertEquals(c.kes.evolveTo(period), Right(()))
        assertEquals(sha256(c.kes.toBytes), theirs.periods(period).data, s"$scheme, $period")
        val signature = c.kes.sign(fixture.signable).fold(f => fail(f.toString), identity)
        assertEquals(
          PqObject.kesSignature(signature).map(_.algorithm),
          Some(scheme.algorithm),
          s"$scheme"
        )
        val forged = fixture.copy(
          issuerVkey = c.coldVkey,
          vrfVkey = c.vrf.publicKey,
          opCert = c.opCert,
          kesSignature = signature
        )
        def verdict(on: PqKesScheme) =
          new Verdicts.PostQuantum(jvm, gate(on))
            .opCert(forged, PqFixtures.slotsPerKesPeriod, PqFixtures.maxKesEvolutions)
        assertEquals(verdict(scheme), Right(()), s"$scheme")
        // a network of another scheme refuses it
        (mlDsaSchemes ++ schemes).filterNot(_ == scheme).foreach { other =>
          assert(verdict(other).isLeft, s"$scheme under $other: ${verdict(other)}")
        }
        // written back three periods on: bursa's file of that period, read back as the same key
        assertEquals(c.kes.evolveTo(period + 3), Right(()))
        assertEquals(KesFiles.persist(files.kes, c.kes), Persisted.Written(WriteProtocol.Exchanged))
        assertEquals(sha256(cborOf(files.kes)), theirs.periods(period + 3).keyFile, s"$scheme")
        val again = loaded(KesFiles.recover(files.kes))
        assert(again.isInstanceOf[JvmKesKey], again.getClass.toString)
        assertEquals(again.period, period + 3)
        assertEquals(again.toBytes, c.kes.toBytes)
        assertEquals(again.verificationKey, theirs.root)
        assertEquals(KesFiles.persist(files.kes, again), Persisted.Unchanged)
        List(again, c.kes).foreach(_.forget())
      })
    yield ()
  }

  test("with the library, a network over ML-DSA-44 KES is refused at the start, before it loads") {
    mlDsaSchemes.traverse_ { scheme =>
      for
        lines <- Ref[IO].of(Vector.empty[Line])
        refusal <- Handle
          .allow[NodeError] {
            given Log[IO] = collecting(lines)
            Main
              .cryptography(gate(scheme), PqBackend.Shim, None)
              .use(_ => IO.pure(Option.empty[NodeError]))
          }
          .rescue(e => IO.pure(Some(e)))
        logged <- lines.get
      yield
        assertEquals(
          refusal,
          Some(NativeLibraryError(NativeLibraryProblem.PostQuantumKesScheme(scheme))),
          s"$scheme"
        )
        assertEquals(logged, Vector.empty, s"$scheme")
    }
  }
