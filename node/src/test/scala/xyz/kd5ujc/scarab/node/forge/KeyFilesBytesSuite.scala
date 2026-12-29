// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import xyz.kd5ujc.scarab.codec.Bytes
import java.nio.ByteBuffer
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.consensus.leios.VotingKey
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, BlsFixtures, SecretKey as BlsSecret}
import xyz.kd5ujc.scarab.crypto.kes.{LegacySum6KesSigning, Sum6KesSigning}
import xyz.kd5ujc.scarab.crypto.secret.KeyText
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover
import xyz.kd5ujc.scarab.ledger.{
  ForgeError,
  ForgeKeyProblem,
  Header,
  KesFileFailureCause,
  KesFileOperation,
  KeyCborProblem,
  KeyEnvelopeType
}

/** The key files read and written as bytes against the readers and the writer they replaced. A VRF,
  * KES or BLS key file read by its bytes gives what the text readers give on the file's text, read
  * with `Files.readString`: the same key, or the same failure, rendered alike, on generated
  * envelopes (layouts, member orders and extra members, escapes, duplicates, case and parity of the
  * hex, CBOR heads and sizes, types, trailing text) and on bytes that are not UTF-8. A KES key file
  * the node writes, staged or in place, holds the bytes the previous writer wrote
  * ([[LegacyKeyFiles]]), at every period, so the format of `kes.skey` is unchanged.
  */
class KeyFilesBytesSuite extends munit.ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(400)

  private def hex(s: String) = Bytes.fromHex(s).toOption.get

  private val kesKeys: Vector[Sum6KesSigning.SigningKey] =
    Vector(0, 1, 17, 32, 63).map { p =>
      val k = Sum6KesSigning.generate(Bytes.fromArray(Array.fill(32)((p + 1).toByte))).toOption.get
      k.evolveTo(p)
      k
    }
  private val vrfKeys: Vector[Draft03Prover.SigningKey] =
    Vector("01", "7f", "c3").map(b => Draft03Prover.SigningKey.fromSeed(hex(b * 32)).toOption.get)

  private val blsKeys: Vector[BlsSecret] = Vector(1, 2, 3).map(BlsFixtures.key(_)._1)

  private def head(n: Int): String =
    if n < 24 then f"${0x40 + n}%02x" else if n < 256 then f"58$n%02x" else f"59$n%04x"

  /** A string in JSON, with some of its characters, or none, escaped. */
  private def quoted(s: String, escape: Boolean): String =
    if !escape || s.isEmpty then "\"" + s + "\""
    else "\"" + f"\\u${s.head.toInt}%04x" + s.tail + "\""

  private val whitespace: Gen[String] = Gen.oneOf("", " ", "\n    ", "\t", "\r\n", "  \n  ")

  /** Envelopes: half as the tools write them (any layout and order, the type right or not), half
    * with any of the variations below.
    */
  private def envelope(typ: String, payload: Bytes): Gen[String] =
    Gen.frequency(1 -> plain(typ, payload), 1 -> varied(typ, payload))

  private def plain(typ: String, payload: Bytes): Gen[String] =
    for
      ws <- whitespace
      found <- Gen.frequency(5 -> Gen.const(typ), 1 -> Gen.const(KeyFiles.OpCertType))
      upper <- Gen.oneOf(true, false)
      reversed <- Gen.oneOf(true, false)
    yield
      val cbor = head(payload.size) + payload.hex
      val members = List(
        "type" -> quoted(found, escape = false),
        "description" -> "\"\"",
        "cborHex" -> quoted(if upper then cbor.toUpperCase else cbor, escape = false)
      )
      val body = (if reversed then members.reverse else members)
        .map((name, value) => s"$ws\"$name\"$ws:$ws$value")
        .mkString(",")
      "{" + body + ws + "}"

  private def varied(typ: String, payload: Bytes): Gen[String] =
    for
      ws <- whitespace
      typeValue <- Gen.frequency(
        8 -> Gen.const(quoted(typ, escape = false)),
        1 -> Gen.const(quoted(typ, escape = true)),
        1 -> Gen.oneOf(
          quoted("NodeOperationalCertificate", escape = false),
          quoted(KeyFiles.VrfSigningKeyType, escape = false),
          quoted(KeyFiles.KesSigningKeyType, escape = false),
          "5",
          "null",
          "[]"
        )
      )
      cbor <- Gen.frequency(
        10 -> Gen.const(head(payload.size) + payload.hex),
        2 -> Gen.const((head(payload.size) + payload.hex).toUpperCase),
        1 -> Gen.const(head(payload.size) + payload.hex + "0"),
        1 -> Gen.const(head(payload.size) + payload.hex.updated(9, 'x')),
        1 -> Gen.const(f"5a${payload.size}%08x" + payload.hex),
        1 -> Gen.const(head(payload.size - 1) + payload.hex.dropRight(2)),
        1 -> Gen.const(head(payload.size + 1) + payload.hex),
        1 -> Gen.const(head(payload.size) + payload.hex + "00"),
        1 -> Gen.const("81" + head(payload.size) + payload.hex),
        1 -> Gen.const("5f" + head(payload.size) + payload.hex + "ff"),
        1 -> Gen.const(head(payload.size) + payload.hex.take(64) + "00" * (payload.size - 32)),
        1 -> Gen.const("")
      )
      cborValue <- Gen.frequency(
        9 -> Gen.const(quoted(cbor, escape = false)),
        1 -> Gen.const(quoted(cbor, escape = true)),
        1 -> Gen.oneOf("7", "{}")
      )
      description <- Gen.oneOf(
        "\"\"",
        "\"KES Signing Key\"",
        "\"caf\u00e9 \\u00e9\"",
        "1.5e3",
        "{\"a\": [1, \"b\", null]}"
      )
      members <- Gen.pick(
        3,
        List("type" -> typeValue, "description" -> description, "cborHex" -> cborValue)
      )
      order <- Gen.oneOf(true, false)
      // the fourth and fifth alternatives are duplicates that conflict: another type, another key's bytes
      extra <- Gen.frequency(
        6 -> Gen.const(Nil),
        1 -> Gen.const(List("type" -> quoted(typ, escape = false))),
        1 -> Gen.const(List("cborHex" -> cborValue)),
        1 -> Gen
          .oneOf(KeyFiles.OpCertType, KeyFiles.VrfSigningKeyType, KeyFiles.KesSigningKeyType)
          .map(other => List("type" -> quoted(other, escape = false))),
        1 -> Gen.const(
          List("cborHex" -> quoted(head(payload.size) + payload.hex.reverse, escape = false))
        ),
        1 -> Gen.const(List("x" -> "\"y\"")),
        1 -> Gen.const(List("x" -> "true"))
      )
      drop <- Gen.frequency(8 -> Gen.const(None), 1 -> Gen.oneOf("type", "cborHex").map(Some(_)))
      around <- Gen.frequency(
        10 -> Gen.const(("", "")),
        1 -> Gen.oneOf(("\ufeff", ""), ("", "x"), ("[", "]"), ("", ","), ("", "\n\n"))
      )
    yield
      val chosen = (if order then members.toList else members.toList.reverse) ++ extra
      val kept = chosen.filterNot((name, _) => drop.contains(name))
      val body = kept.map((name, value) => s"$ws\"$name\"$ws:$ws$value").mkString(",")
      around._1 + "{" + body + ws + "}" + around._2

  /** A failure as it can be compared across two reads: the typed error, its I/O causes by their own
    * fields (an exception is a new object each time), and as it is rendered.
    */
  private def typed(e: ForgeError): (Any, String) =
    val cause: Any = e match
      case ForgeError.KeyFile(f, ForgeKeyProblem.Io(t))      => ("io", f, t.getClass, t.getMessage)
      case ForgeError.KeyFile(f, ForgeKeyProblem.NotUtf8(t)) => ("not UTF-8", f, t.getInputLength)
      case ForgeError.KeyFile(f, ForgeKeyProblem.Vrf(Draft03Prover.Failure.InternalFailure(t))) =>
        ("vrf", f, t.getClass)
      case other => other
    (cause, e.toString)

  /** What a read gave, as it can be compared: the key's period, verification key and bytes, or the
    * failure, typed and rendered.
    */
  private def kesSeen(
      r: Either[ForgeError, Sum6KesSigning.SigningKey]
  ): Either[(Any, String), (Int, Bytes, Bytes)] =
    r.left.map(typed).map(k => (k.period, k.verificationKey, k.toBytes))
  private def vrfSeen(
      r: Either[ForgeError, Draft03Prover.SigningKey]
  ): Either[(Any, String), (Bytes, Bytes)] =
    r.left.map(typed).map(k => (k.publicKey, k.toBytes))

  private def temp[A](body: Path => A): A =
    val file = Files.createTempFile("key-bytes", ".skey")
    try body(file)
    finally Files.deleteIfExists(file)

  property("a KES key file read by its bytes gives what the text reader gives on its text") {
    temp { file =>
      forAllNoShrink(
        Gen.oneOf(kesKeys).flatMap(k => envelope(KeyFiles.KesSigningKeyType, k.toBytes))
      ) { text =>
        Files.writeString(file, text)
        assertEquals(
          kesSeen(KeyFiles.kesSigningKey(file)),
          kesSeen(KeyFiles.read(file).flatMap(KeyFiles.kesSigningKey(file.toString, _))),
          text
        )
      }
    }
  }

  property("a VRF key file read by its bytes gives what the text reader gives on its text") {
    temp { file =>
      forAllNoShrink(
        Gen.oneOf(vrfKeys).flatMap(k => envelope(KeyFiles.VrfSigningKeyType, k.toBytes))
      ) { text =>
        Files.writeString(file, text)
        assertEquals(
          vrfSeen(KeyFiles.vrfSigningKey(file)),
          vrfSeen(KeyFiles.read(file).flatMap(KeyFiles.vrfSigningKey(file.toString, _))),
          text
        )
      }
    }
  }

  /** Files of BLS keys: an envelope, or an array of up to three, some with a scalar that is none.
    */
  private val blsFile: Gen[String] =
    val one = Gen
      .frequency(
        12 -> Gen.oneOf(blsKeys).map(_.toBytes),
        1 -> Gen.const(hex("00" * 32)),
        1 -> Gen.const(hex("ff" * 32)),
        1 -> Gen.const(hex("01" * 33))
      )
      .flatMap(k =>
        Gen.frequency(
          4 -> plain(KeyFiles.BlsSigningKeyType, k),
          1 -> varied(KeyFiles.BlsSigningKeyType, k)
        )
      )
    val array =
      for
        ws <- whitespace
        n <- Gen.choose(0, 3)
        each <- Gen.listOfN(n, one)
        close <- Gen.frequency(8 -> Gen.const("]"), 1 -> Gen.oneOf(",]", "", "] x", ", 5]"))
      yield s"$ws[$ws" + each.mkString(s"$ws,$ws") + ws + close + ws
    Gen.frequency(1 -> one, 2 -> array)

  property("a BLS key file read by its bytes gives what the reader of its JSON gives") {
    temp { file =>
      forAllNoShrink(blsFile) { text =>
        Files.writeString(file, text)
        def seen(r: Either[ForgeError, Vector[Bytes]]) = r.left.map(typed)
        assertEquals(
          seen(KeyFiles.loadBlsSigningKeys(file).map(_.map(_.secret.toBytes))),
          seen(
            KeyFiles
              .blsSigningKeys(file.toString, Bytes.wrap(Files.readAllBytes(file)))
              .map(_.map(_.toBytes))
          ),
          text
        )
      }
    }
  }

  test("the generated BLS key files are read in place, and by their JSON, each often") {
    val inPlace = (1 to 400).flatMap { i =>
      blsFile(Gen.Parameters.default, org.scalacheck.rng.Seed(i.toLong)).map { text =>
        KeyText.readSeveral(
          s => s.adopt(text.getBytes(StandardCharsets.UTF_8)),
          KeyFiles.BlsSigningKeyType
        )(BlsSecret.fromPayload, _.forget()) match
          case KeyText.Several.Each(_)           => true
          case KeyText.Several.Other(_)          => false
          case KeyText.Several.Unreadable(cause) => fail("unreadable", cause)
      }
    }
    assert(inPlace.count(identity) >= 100, s"${inPlace.count(identity)} in place")
    assert(inPlace.count(!_) >= 100, s"${inPlace.count(!_)} by their JSON")
  }

  test("the generated envelopes are read in place, by their type, and as text, each often") {
    val outcomes = (1 to 400).flatMap { i =>
      Gen
        .oneOf(kesKeys)
        .flatMap(k => envelope(KeyFiles.KesSigningKeyType, k.toBytes))
        .apply(Gen.Parameters.default, org.scalacheck.rng.Seed(i.toLong))
        .map { text =>
          KeyText.read(
            s => s.adopt(text.getBytes(StandardCharsets.UTF_8)),
            KeyFiles.KesSigningKeyType
          )(Sum6KesSigning.fromEvolvedPayload) match
            case KeyText.Read.Payload(_)    => "in place"
            case KeyText.Read.WrongType(_)  => "by type"
            case KeyText.Read.Other(_)      => "as text"
            case KeyText.Read.Unreadable(_) => "unreadable"
            case KeyText.Read.NotUtf8(_)    => "not UTF-8"
        }
    }
    val counts = outcomes.groupBy(identity).view.mapValues(_.size).toMap
    assert(counts.getOrElse("in place", 0) >= 60, s"$counts")
    assert(counts.getOrElse("by type", 0) >= 10, s"$counts")
    assert(counts.getOrElse("as text", 0) >= 100, s"$counts")
  }

  test("a key file that is not UTF-8, or not there, fails as Files.readString fails") {
    val good = s"""{"type": "${KeyFiles.KesSigningKeyType}", "description": "", "cborHex": "${head(
        608
      ) + kesKeys(0).toBytes.hex}"}""".getBytes(StandardCharsets.UTF_8)
    val bad = Vector(
      Array(0x80),
      Array(0xc3),
      Array(0xe2, 0x82),
      Array(0xed, 0xa0, 0x80),
      Array(0xf4, 0x90, 0x80, 0x80)
    )
      .map(_.map(_.toByte))
    temp { file =>
      bad.foreach { b =>
        List(10, 40, good.length - 3, good.length).foreach { at =>
          val bytes = good.take(at) ++ b ++ good.drop(at)
          Files.write(file, bytes)
          assertEquals(
            kesSeen(KeyFiles.kesSigningKey(file)),
            kesSeen(KeyFiles.read(file).flatMap(KeyFiles.kesSigningKey(file.toString, _))),
            Bytes.fromArray(bytes).hex
          )
        }
      }
      Files.delete(file)
      val missing = KeyFiles.kesSigningKey(file)
      assertEquals(
        kesSeen(missing),
        kesSeen(KeyFiles.read(file).flatMap(KeyFiles.kesSigningKey(file.toString, _)))
      )
      assert(missing match
        case Left(
              ForgeError.KeyFile(
                _,
                xyz.kd5ujc.scarab.ledger.ForgeKeyProblem.Io(_: java.nio.file.NoSuchFileException)
              )
            ) =>
          true
        case _ => false)
    }
  }

  test(
    "the KES key file the node writes is the previous writer's, byte for byte, at every period"
  ) {
    // the expected bytes are the previous writer's, of the payload of the key implementation it
    // wrote for, evolved alongside the node's key from the same seed
    val key = Sum6KesSigning.generate(hex("5e" * 32)).toOption.get
    val legacy = LegacySum6KesSigning.generate(hex("5e" * 32)).toOption.get
    (0 until Sum6KesSigning.Periods).foreach { p =>
      key.evolveTo(p)
      legacy.evolveTo(p)
      val written = KeyFiles.kesEnvelope(key) { buffer =>
        val out = new Array[Byte](buffer.remaining())
        buffer.duplicate().get(out)
        out
      }
      val expected = LegacyKeyFiles
        .kesEnvelope("kes.skey", legacy.toBytes)
        .toOption
        .get
        .getBytes(StandardCharsets.UTF_8)
      assertEquals(Bytes.fromArray(written), Bytes.fromArray(expected), s"period $p")
    }
    key.forget()
    val forgotten =
      KeyFiles.kesEnvelope(key)(b => Bytes.fromArray(Array.tabulate(b.remaining())(b.get(_))))
    assertEquals(
      forgotten,
      Bytes.fromArray(
        LegacyKeyFiles.kesEnvelope("kes.skey", key).toOption.get.getBytes(StandardCharsets.UTF_8)
      )
    )
  }

  test("a staged and a persisted KES key file are the previous writer's bytes") {
    val dir = Files.createTempDirectory("kes-bytes")
    try
      val file = dir.resolve("kes.skey")
      val key = Sum6KesSigning.generate(hex("6f" * 32)).toOption.get
      Files.writeString(file, LegacyKeyFiles.kesEnvelope(file.toString, key).toOption.get)
      key.evolveTo(5)
      assertEquals(KesFiles.stage(file, key), Right(()))
      val staged = dir.resolve("kes.skey.next")
      assertEquals(
        Bytes.fromArray(Files.readAllBytes(staged)),
        Bytes.fromArray(
          LegacyKeyFiles
            .kesEnvelope(file.toString, key)
            .toOption
            .get
            .getBytes(StandardCharsets.UTF_8)
        )
      )
      Files.delete(staged)
      key.evolveTo(9)
      assert(KesFiles.persist(file, key).isInstanceOf[Persisted.Written], "persisted")
      assertEquals(
        Bytes.fromArray(Files.readAllBytes(file)),
        Bytes.fromArray(
          LegacyKeyFiles
            .kesEnvelope(file.toString, key)
            .toOption
            .get
            .getBytes(StandardCharsets.UTF_8)
        )
      )
      assertEquals(KeyFiles.kesSigningKey(file).map(_.period), Right(9))
    finally
      Files.list(dir).forEach(Files.delete(_))
      Files.delete(dir)
  }

  test("the byte reader and the text reader read the stage of a write alike") {
    val key = Sum6KesSigning.generate(hex("71" * 32)).toOption.get
    key.evolveTo(12)
    val text = LegacyKeyFiles.kesEnvelope("k", key).toOption.get
    val source: KeyText.Source = s => s.adopt(text.getBytes(StandardCharsets.UTF_8))
    assertEquals(
      KeyFiles.kesSigningKeyRead("k", source).map(kesSeen),
      Right(kesSeen(KeyFiles.kesSigningKey("k", text)))
    )
  }

  private final class Injected extends RuntimeException("a failure injected for the suite")

  /** Whether this process holds a descriptor open on `path`. */
  private def openOn(path: Path): Boolean =
    val fds = Files.list(Path.of("/proc/self/fd"))
    try
      fds.iterator.asScala.exists(fd =>
        scala.util.Try(Files.readSymbolicLink(fd)).toOption.contains(path.toAbsolutePath)
      )
    finally fds.close()

  private def withKeyDir[A](body: (Path, Sum6KesSigning.SigningKey) => A): A =
    val dir = Files.createTempDirectory("kes-stage")
    try
      val file = dir.resolve("kes.skey")
      val key = Sum6KesSigning.generate(hex("7a" * 32)).toOption.get
      Files.writeString(file, LegacyKeyFiles.kesEnvelope(file.toString, key).toOption.get)
      key.evolveTo(5)
      body(file, key)
    finally
      Files.list(dir).forEach(Files.delete(_))
      Files.delete(dir)

  test(
    "a stage whose envelope cannot be made fails typed, makes no stage and holds no descriptor"
  ) {
    withKeyDir { (file, key) =>
      val before = Files.readAllBytes(file).toVector
      val failing = new KesFiles.FileOps:
        override def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
          throw new Injected
      val next = file.resolveSibling("kes.skey.next")
      KesFiles.persistWith(file, key, failing) match
        case Persisted.Failed(
              ForgeError.KesFileFailure(
                _,
                KesFileOperation.StageWrite,
                KesFileFailureCause.FileSystem(_: Injected)
              )
            ) =>
          ()
        case other => fail(s"expected the stage write's typed failure, found $other")
      assert(!Files.exists(next), "a stage was made for an envelope that was never made")
      assert(!openOn(next), "a descriptor on the stage is left open")
      assertEquals(Files.readAllBytes(file).toVector, before, "the key file changed")
    }
  }

  test("a stage whose envelope fails after it is written fails typed, with its channel closed") {
    withKeyDir { (file, key) =>
      val failing = new KesFiles.FileOps:
        override def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
          KeyFiles.kesEnvelope(key)(use)
          throw new Injected
      val next = file.resolveSibling("kes.skey.next")
      KesFiles.persistWith(file, key, failing) match
        case Persisted.Failed(
              ForgeError.KesFileFailure(
                _,
                KesFileOperation.StageWrite,
                KesFileFailureCause.FileSystem(_: Injected)
              )
            ) =>
          ()
        case other => fail(s"expected the stage write's typed failure, found $other")
      assert(!openOn(next), "a descriptor on the stage is left open")
    }
  }

  test("voting keys read for credentials that are not taken are erased, and those taken kept") {
    def voting = Vector(4, 5).map(n => BlsFixtures.right(VotingKey.of(BlsFixtures.key(n)._1)))
    val refusal = ForgeError.KeyFile(
      "f",
      ForgeKeyProblem.Bls(
        BlsFixtures.right(
          BlsSecret.fromBytes(hex("00" * 32)).swap
        )
      )
    )
    val refused = voting
    assertEquals(KeyFiles.erasedUnless(refused, Left(refusal))((_: Unit) => true), Left(refusal))
    assert(refused.forall(_.secret.isForgotten))
    val unused = voting
    assertEquals(KeyFiles.erasedUnless(unused, Right(()))(_ => false), Right(()))
    assert(unused.forall(_.secret.isForgotten))
    val taken = voting
    assertEquals(KeyFiles.erasedUnless(taken, Right(()))(_ => true), Right(()))
    assert(!taken.exists(_.secret.isForgotten))
  }

  private def blsEnvelope(description: String, cbor: String): String =
    s"""{"type": "${KeyFiles.BlsSigningKeyType}", "description": "$description", "cborHex": "$cbor"}"""

  test("a BLS file read by its JSON leaves no key of it when a later envelope is refused") {
    // the escape in the first description sends the file to the reader of its JSON
    val scalar = blsKeys(0).toBytes
    val text = "[" + blsEnvelope("\\u00e9", head(32) + scalar.hex) + ", " +
      blsEnvelope("", head(32) + "00" * 32) + "]"
    val bytes = Bytes.wrap(text.getBytes(StandardCharsets.UTF_8))
    val made = scala.collection.mutable.ArrayBuffer.empty[BlsSecret]
    val read = KeyFiles.blsSigningKeysWith("f", bytes)(payload =>
      BlsSecret.fromBytes(payload).map { key =>
        made += key
        key
      }
    )
    assert(read.isLeft, "the zero scalar is refused")
    assertEquals(made.map(_.isForgotten).toVector, Vector(true))
    assertEquals(made.map(_.toBytes).toVector, Vector(hex("00" * 32)))
  }

  test("a BLS key in a byte string of indefinite length is refused, read either way") {
    val chunked = "5f" + head(32) + blsKeys(0).toBytes.hex + "ff"
    temp { file =>
      List("", "\\u00e9").foreach { description =>
        Files.writeString(file, blsEnvelope(description, chunked))
        assertEquals(
          KeyFiles.loadBlsSigningKeys(file).map(_ => ()),
          Left(
            ForgeError.KeyFile(
              file.toString,
              ForgeKeyProblem.Cbor(KeyCborProblem.IndefiniteString)
            )
          )
        )
      }
    }
  }

  test("a BLS bundle with a key of indefinite length is refused with no text of the others") {
    def definite(n: Int) = head(32) + blsKeys(n).toBytes.hex
    val chunked = "5f" + definite(1) + "ff"
    def element(typ: String, cbor: String) =
      s"""{"type": "$typ", "description": "", "cborHex": "$cbor"}"""
    val ours = KeyFiles.BlsSigningKeyType
    def cborRefused(file: Path) =
      ForgeError.KeyFile(file.toString, ForgeKeyProblem.Cbor(KeyCborProblem.IndefiniteString))
    val made = scala.collection.mutable.ArrayBuffer.empty[BlsSecret]
    val text =
      s"[${element(ours, definite(0))}, ${element(ours, chunked)}, ${element("other", chunked)}]"
    KeyText.readSeveral(s => s.adopt(text.getBytes(StandardCharsets.UTF_8)), ours)(
      bytes =>
        BlsSecret.fromPayload(bytes).map { key =>
          made += key
          key
        },
      _.forget()
    ) match
      // read in place: the scratch held the bundle, and no copy of it is handed on
      case KeyText.Several.Each(
            Vector(
              KeyText.Envelope.Payload(Right(_)),
              KeyText.Envelope.IndefiniteString,
              KeyText.Envelope.WrongType("other")
            )
          ) =>
        ()
      case other => fail(s"expected the bundle read in place, found $other")
    assertEquals(made.size, 1)
    // the first element at fault is the one named, a type before the length, read either way
    temp { file =>
      Files.writeString(file, text)
      assertEquals(KeyFiles.loadBlsSigningKeys(file).map(_ => ()), Left(cborRefused(file)))
      Files.writeString(file, s"[${element("other", chunked)}, ${element(ours, chunked)}]")
      val byType = KeyFiles.loadBlsSigningKeys(file).map(_ => ())
      assertEquals(
        byType,
        Left(
          ForgeError.KeyFile(
            file.toString,
            ForgeKeyProblem.EnvelopeType(KeyEnvelopeType.BlsSigningKey, None)
          )
        )
      )
      assertEquals(
        KeyFiles
          .blsSigningKeys(file.toString, Bytes.wrap(Files.readAllBytes(file)))
          .map(_ => ()),
        byType
      )
    }
  }

  test("a BLS key made before a construction that throws is erased, read either way") {
    val text = "[" + blsEnvelope("", head(32) + blsKeys(0).toBytes.hex) + ", " +
      blsEnvelope("", head(32) + blsKeys(1).toBytes.hex) + "]"
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    final class Defect extends RuntimeException("injected")
    val made = scala.collection.mutable.ArrayBuffer.empty[BlsSecret]
    def second(key: => Either[BlsError, BlsSecret]): Either[BlsError, BlsSecret] =
      if made.nonEmpty then throw new Defect
      else
        key.map { k =>
          made += k
          k
        }
    val _ = intercept[Defect](
      KeyFiles.blsSigningKeysWith("f", Bytes.fromArray(bytes))(b => second(BlsSecret.fromBytes(b)))
    )
    assertEquals(made.map(_.isForgotten).toVector, Vector(true))
    made.clear()
    val _ = intercept[Defect](
      KeyText.readSeveral(s => s.adopt(bytes.clone()), KeyFiles.BlsSigningKeyType)(
        b => second(BlsSecret.fromPayload(b)),
        _.forget()
      )
    )
    assertEquals(made.map(_.isForgotten).toVector, Vector(true))
  }

  test("voting keys whose verification key's derivation throws a linkage error are erased") {
    temp { file =>
      Files.writeString(
        file,
        "[" + blsKeys
          .take(2)
          .map(k => blsEnvelope("", head(32) + k.toBytes.hex))
          .mkString(", ") + "]"
      )
      val secrets = scala.collection.mutable.ArrayBuffer.empty[BlsSecret]
      var derived = Option.empty[xyz.kd5ujc.scarab.consensus.leios.VotingKey]
      // munit's `intercept` passes a linkage error on
      val ended = scala.util.control.Exception.allCatch.either(
        KeyFiles.loadBlsSigningKeysWith(
          file,
          key =>
            secrets += key
            if secrets.size == 2 then throw new UnsatisfiedLinkError("injected")
            else
              val made = xyz.kd5ujc.scarab.consensus.leios.VotingKey.of(key)
              derived = made.toOption
              made
        )
      )
      assert(ended.left.exists(_.isInstanceOf[UnsatisfiedLinkError]), s"$ended")
      assert(derived.isDefined)
      assertEquals(secrets.map(_.isForgotten).toVector, Vector(true, true))
    }
  }

  test("the KES and voting keys read for credentials that are not taken are erased") {
    val dir = Files.createTempDirectory("kes-erased")
    try
      val kesFile = dir.resolve("kes.skey")
      val certificate = dir.resolve("node.cert")
      Files.writeString(certificate, "not a certificate")
      // the certificate cannot be read: the KES key, read after it, is not read at all
      val unread = KesFiles.readHotWith(
        kesFile,
        certificate,
        (_, _) => fail("the KES key was read before its certificate")
      )
      assert(unread.isLeft, s"$unread")
      // the credentials do not belong together: the KES key is erased with the VRF key
      val vrf = dir.resolve("vrf.skey")
      val vrfKey = Draft03Prover.SigningKey.fromSeed(hex("7c" * 32)).toOption.get
      Files.writeString(
        vrf,
        s"""{"type": "${KeyFiles.VrfSigningKeyType}", "description": "", "cborHex": "${head(
            64
          )}${vrfKey.toBytes.hex}"}"""
      )
      val held = Sum6KesSigning.generate(hex("7d" * 32)).toOption.get
      val other = Sum6KesSigning.generate(hex("7e" * 32)).toOption.get
      val mismatched = KeyFiles.loadWith(
        vrf,
        kesFile,
        certificate,
        None,
        (_, _) =>
          Right(
            HotCredentials(
              held,
              Header.OpCert(other.verificationKey, 0, 0, Bytes.empty),
              hex("03" * 32)
            )
          )
      )
      assert(
        mismatched.left.exists(_.isInstanceOf[ForgeError.KesKeyNotCertified]),
        s"$mismatched"
      )
      assert(held.isForgotten, "the KES key of credentials that were refused was kept")
      // so are the voting keys, at a start and at a reload
      def voting = Vector(6, 7).map(n => BlsFixtures.right(VotingKey.of(BlsFixtures.key(n)._1)))
      def erased(keys: Vector[VotingKey]) = keys.map(_.secret.isForgotten)
      val bls = dir.resolve("bls.skey")
      val atStart = voting
      val refused =
        KeyFiles.loadWith(
          vrf,
          kesFile,
          certificate,
          Some(bls),
          KesFiles.readHot,
          _ => Right(atStart)
        )
      assert(refused.isLeft, s"$refused")
      assertEquals(erased(atStart), Vector(true, true))
      val reread = (keys: Vector[VotingKey]) =>
        KesFiles.rereadWith(vrf, kesFile, certificate, Some(bls), _ => Right(keys))
      val damaged = voting
      assert(reread(damaged).isLeft)
      assertEquals(erased(damaged), Vector(true, true))
      Files.delete(certificate)
      val absent = voting
      assertEquals(reread(absent), Right(KesFiles.Reread.Absent(certificate)))
      assertEquals(erased(absent), Vector(true, true))
      // credentials that are taken keep their KES key
      assert(!other.isForgotten)
    finally
      Files.list(dir).forEach(Files.delete(_))
      Files.delete(dir)
  }
