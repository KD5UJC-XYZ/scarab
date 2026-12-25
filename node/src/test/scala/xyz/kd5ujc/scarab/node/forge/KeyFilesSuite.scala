// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.syntax.all.*
import java.nio.file.Files
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.secret.KeyText
import xyz.kd5ujc.scarab.ledger.json.{JsonKind, NativeJson}
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.ledger.{
  EnvelopeField,
  ForgeError,
  ForgeKeyProblem,
  KeyCborProblem,
  KeyEnvelopeType,
  KeyFieldProblem,
  KeyHexProblem,
  KeyJsonFault,
  KeyJsonProblem,
  KeyShape
}
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover

class KeyFilesSuite extends munit.FunSuite:
  private def envelope(typ: String, cbor: String) =
    s"""{"type": "$typ", "description": "", "cborHex": "$cbor"}"""
  private def hex(s: String) = Bytes.fromHex(s).toOption.get
  private def bstr(b: Bytes) =
    val n = b.size
    val head = if n < 24 then f"${0x40 + n}%02x" else if n < 256 then f"58$n%02x" else f"59${n}%04x"
    head + b.hex

  // The operational certificate `cardano-cli` wrote for pool 1 of a cardano-testnet sandbox (public).
  private val realOpCert =
    "828458204eddc30873000b596da9c7a6653bc8329548fe4b59b5e59f1c179bcde1de67f000005840dec25fe39031b55d4d4f7a9af824abfda1af877d5630ec96c9b928170a8d091663f83fdb42300230dfccc3c2c10eae20ce95a482e5b129912858bfecd32f66065820cddbd57340c9bb8e2e20e892420f55b4e7a0745c3fac3c46d30eb4312ba5340a"

  test("a cardano-cli operational certificate loads and its signature verifies") {
    val (oc, cold) =
      KeyFiles.opCert("opcert.cert", envelope(KeyFiles.OpCertType, realOpCert)).toOption.get
    assertEquals(oc.hotVkey.hex, "4eddc30873000b596da9c7a6653bc8329548fe4b59b5e59f1c179bcde1de67f0")
    assertEquals(oc.sequence, BigInt(0))
    assertEquals(oc.kesPeriod, BigInt(0))
    assertEquals(cold.hex, "cddbd57340c9bb8e2e20e892420f55b4e7a0745c3fac3c46d30eb4312ba5340a")
    assertEquals(
      OperationalCertificate.verify(cold, oc.hotVkey, oc.sequence, oc.kesPeriod, oc.sigma),
      Right(OperationalCertificate.Result.OperationalCertificateSignatureVerified)
    )
  }

  test("VRF and KES signing keys round-trip through the cardano-cli envelope layout") {
    val vrf = Draft03Prover.SigningKey.fromSeed(hex("01" * 32)).toOption.get
    val vrfText = envelope(KeyFiles.VrfSigningKeyType, bstr(vrf.toBytes))
    assertEquals(vrf.toBytes.size, 64)
    assert(bstr(vrf.toBytes).startsWith("5840"))
    assertEquals(
      KeyFiles.vrfSigningKey("vrf.skey", vrfText).toOption.get.publicKey,
      vrf.publicKey
    )
    val kes = Sum6KesSigning.generate(hex("02" * 32)).toOption.get
    assert(bstr(kes.toBytes).startsWith("590260"))
    val kesText = envelope(KeyFiles.KesSigningKeyType, bstr(kes.toBytes))
    assertEquals(
      KeyFiles.kesSigningKey("kes.skey", kesText).toOption.get.verificationKey,
      kes.verificationKey
    )
  }

  test("wrong types and bad JSON are typed KeyFile errors") {
    def isKeyFile(e: Either[ForgeError, ?]) = e.left.exists(_.isInstanceOf[ForgeError.KeyFile])
    val kes = Sum6KesSigning.generate(hex("02" * 32)).toOption.get
    assert(
      isKeyFile(
        KeyFiles.vrfSigningKey("f", envelope(KeyFiles.KesSigningKeyType, bstr(kes.toBytes)))
      )
    )
    assert(isKeyFile(KeyFiles.vrfSigningKey("f", "not json")))
    assert(
      isKeyFile(
        KeyFiles.vrfSigningKey("f", envelope(KeyFiles.VrfSigningKeyType, "5840" + "00" * 64))
      )
    )
    assert(isKeyFile(KeyFiles.opCert("f", envelope(KeyFiles.OpCertType, "8200"))))
  }

  test("malformed key envelopes retain shape without retaining payload bytes") {
    val payload = hex("ab" * 32)
    val result = KeyFiles.vrfSigningKey(
      "synthetic.skey",
      envelope(KeyFiles.VrfSigningKeyType, "81" + bstr(payload))
    )
    assertEquals(
      result,
      Left(
        ForgeError.KeyFile(
          "synthetic.skey",
          xyz.kd5ujc.scarab.ledger.ForgeKeyProblem.ExpectedByteString(
            xyz.kd5ujc.scarab.ledger.KeyShape.Array(1)
          )
        )
      )
    )
    assert(!result.toString.contains(payload.hex))
  }

  test("KES key-file errors preserve the crypto cause until presentation") {
    val cases = Vector(
      Bytes.empty -> Sum6KesSigning.Failure.InvalidKeyLength(0),
      hex("00" * 608) -> Sum6KesSigning.Failure.VerificationKeyMismatch(Sum6KesSigning.Depth)
    )
    cases.foreach { case (bytes, cause) =>
      val result =
        KeyFiles.kesSigningKey("kes.skey", envelope(KeyFiles.KesSigningKeyType, bstr(bytes)))
      val expected = ForgeError.KesKey("kes.skey", cause)
      assertEquals(result, Left(expected))
      assertEquals(expected.message, s"key file kes.skey: ${cause.message}")
    }
  }

  test("credentials whose certificate names another KES key are refused") {
    val (oc, cold) =
      KeyFiles.opCert("opcert.cert", envelope(KeyFiles.OpCertType, realOpCert)).toOption.get
    val credentials = PoolCredentials(
      Draft03Prover.SigningKey.fromSeed(hex("01" * 32)).toOption.get,
      Sum6KesSigning.generate(hex("02" * 32)).toOption.get,
      oc,
      cold
    )
    assertEquals(
      PoolCredentials.check(credentials),
      Left(ForgeError.KesKeyNotCertified(oc.hotVkey, credentials.kes.verificationKey))
    )
  }

  test(
    "credential checks retain malformed certificate causes and distinguish signature rejection"
  ) {
    val kes = Sum6KesSigning.generate(hex("02" * 32)).fold(e => fail(e.message), identity)
    val c = PoolCredentials(
      Draft03Prover.SigningKey.fromSeed(hex("01" * 32)).fold(e => fail(e.toString), identity),
      kes,
      xyz.kd5ujc.scarab.ledger.Header.OpCert(kes.verificationKey, 0, 0, Bytes.empty),
      hex("03" * 32)
    )
    assertEquals(
      PoolCredentials.check(c),
      Left(
        ForgeError.CertificateFailure(
          OperationalCertificate.Failure.Signature(
            xyz.kd5ujc.scarab.crypto.witness.WitnessInputError.MalformedSignatureLength(0)
          )
        )
      )
    )
    assertEquals(
      PoolCredentials.check(c.copy(opCert = c.opCert.copy(sequence = -1))),
      Left(
        ForgeError.CertificateFailure(
          OperationalCertificate.Failure.InvalidCounter(
            OperationalCertificate.UInt64.Error.OutOfRange(-1)
          )
        )
      )
    )
    assertEquals(
      PoolCredentials.check(c.copy(opCert = c.opCert.copy(sigma = hex("00" * 64)))),
      Left(ForgeError.CertificateSignatureRejected)
    )
  }

  // `--shelley-bls-key` (cardano-node b004fe0c `Cardano/Node/Protocol/Shelley.hs:324-339`): throwaway
  // scalars made here, in the envelope `cardano-cli dijkstra node key-gen-BLS` writes

  private def blsKey(n: Int) =
    xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
      xyz.kd5ujc.scarab.crypto.bls.SecretKey
        .generate(xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.seed(n))
    )
  private def blsEnvelope(n: Int) = envelope(KeyFiles.BlsSigningKeyType, bstr(blsKey(n).toBytes))
  private def utf8(text: String) = Bytes.fromArray(text.getBytes("UTF-8"))
  private def scalars(text: String) =
    KeyFiles.blsSigningKeys("bls.skey", utf8(text)).map(_.map(_.toBytes))

  test("a BLS key file holds one text envelope, or a JSON array of them, or an empty array") {
    assert(bstr(blsKey(1).toBytes).startsWith("5820"))
    assertEquals(scalars(blsEnvelope(1)), Right(Vector(blsKey(1).toBytes)))
    assertEquals(
      scalars(s"[${blsEnvelope(1)}, ${blsEnvelope(2)}]"),
      Right(Vector(blsKey(1).toBytes, blsKey(2).toBytes))
    )
    assertEquals(scalars("[]"), Right(Vector.empty))
  }

  // aeson's reading (#1830): the first value of a repeated key, no invalid UTF-8, any nesting. The
  // keys are throwaway ones made here, and still no clue or message shows an envelope's text

  /** An envelope with a second `type` and a second `cborHex` after the first ones. */
  private def repeated(typ: String, first: String, second: String): String =
    s"""{"type": "$typ", "type": "other", "description": "", "cborHex": "$first", "cborHex": "$second"}"""

  test("of a repeated key in a key file the first value is read") {
    val vrf = Vector("01", "02")
      .map(b =>
        Draft03Prover.SigningKey.fromSeed(hex(b * 32)).fold(e => fail(e.toString), identity)
      )
    assertEquals(
      KeyFiles
        .vrfSigningKey(
          "vrf.skey",
          repeated(KeyFiles.VrfSigningKeyType, bstr(vrf(0).toBytes), bstr(vrf(1).toBytes))
        )
        .map(_.publicKey),
      Right(vrf(0).publicKey)
    )
    val kes = Vector("03", "04")
      .map(b => Sum6KesSigning.generate(hex(b * 32)).fold(e => fail(e.message), identity))
    val kesText =
      repeated(KeyFiles.KesSigningKeyType, bstr(kes(0).toBytes), bstr(kes(1).toBytes))
    // by the file's reader too, whose in-place read does not take a repeated member
    val source: KeyText.Source = _.adopt(kesText.getBytes("UTF-8"))
    assertEquals(
      KeyFiles.kesSigningKeyRead("kes.skey", source).map(_.map(_.verificationKey)),
      Right(Right(kes(0).verificationKey))
    )
    assertEquals(
      KeyFiles.opCert("opcert.cert", repeated(KeyFiles.OpCertType, realOpCert, "80")),
      KeyFiles.opCert("opcert.cert", envelope(KeyFiles.OpCertType, realOpCert))
    )
    val bls =
      repeated(KeyFiles.BlsSigningKeyType, bstr(blsKey(1).toBytes), bstr(blsKey(2).toBytes))
    assert(scalars(bls) == Right(Vector(blsKey(1).toBytes)), "one envelope")
    assert(scalars(s"[$bls]") == Right(Vector(blsKey(1).toBytes)), "an array")
  }

  test("a key file with invalid UTF-8 is refused, in a member that is not read too") {
    val text = s"""{"description": "\u00e9", ${blsEnvelope(1).trim.drop(1)}"""
    assert(scalars(text).isRight, "the envelope in UTF-8")
    val latin1 = Bytes.fromArray(text.getBytes("ISO-8859-1"))
    KeyFiles.blsSigningKeys("bls.skey", latin1) match
      case Left(ForgeError.KeyFile(_, ForgeKeyProblem.Json(cause))) =>
        // at the opening quote of the string
        assertEquals(cause, KeyJsonProblem.Syntax(KeyJsonFault.InvalidUtf8, 16))
      case Left(_)  => fail("refused for another reason")
      case Right(_) => fail("invalid UTF-8 was read")
    // the VRF and KES keys and the certificate are found not to be UTF-8 before they are parsed
    val file = Files.createTempFile("key-files", ".skey")
    try
      Files.write(file, latin1.toArray)
      List(
        KeyFiles.vrfSigningKey(file).void,
        KeyFiles.kesSigningKey(file).void,
        KeyFiles.read(file).flatMap(KeyFiles.opCert(file.toString, _)).void
      ).foreach {
        case Left(ForgeError.KeyFile(_, ForgeKeyProblem.NotUtf8(_))) => ()
        case _ => fail("expected bytes that are not UTF-8")
      }
    finally Files.delete(file)
  }

  test("input after an envelope is refused once its fields are read, before its type") {
    val trailing =
      Left(ForgeError.KeyFile("f", ForgeKeyProblem.Json(KeyJsonProblem.TrailingInput)))
    assertEquals(
      KeyFiles.opCert("f", envelope(KeyFiles.VrfSigningKeyType, "80") + " x"),
      trailing
    )
    assertEquals(
      KeyFiles.opCert("f", "{} x"),
      Left(
        ForgeError.KeyFile("f", ForgeKeyProblem.Field(EnvelopeField.Type, KeyFieldProblem.Missing))
      )
    )
    // a BLS key file is JSON to its end before an envelope of it is read
    assertEquals(KeyFiles.blsSigningKeys("f", utf8("[{}] x")).void, trailing)
  }

  /** `body` on a thread with a stack of 256 KiB. */
  private def onSmallStack[A](body: => A): A =
    var result = Option.empty[Either[Throwable, A]]
    val thread = new Thread(
      null,
      () => result = Some(scala.util.control.Exception.allCatch.either(body)),
      "small-stack",
      256L * 1024
    )
    thread.start()
    thread.join()
    result.getOrElse(fail("the thread gave no result")).fold(throw _, identity)

  /** What each reader of a key gives on `text` of its own `type`: the in-place reader of a VRF and
    * a KES key file, and the BLS reader on one envelope and on an array whose second element it is.
    */
  private def refusals(
      text: String => String
  ): List[(String, KeyEnvelopeType, Either[ForgeError, Unit])] =
    def source(typ: String): KeyText.Source = _.adopt(text(typ).getBytes("UTF-8"))
    def read[A](got: Either[Throwable, Either[ForgeError, A]]): Either[ForgeError, Unit] =
      got.fold(e => fail(e.getClass.getName), _.void)
    List(
      (
        "vrf",
        KeyEnvelopeType.VrfSigningKey,
        read(KeyFiles.vrfSigningKeyRead("f", source(KeyFiles.VrfSigningKeyType)))
      ),
      (
        "kes",
        KeyEnvelopeType.KesSigningKey,
        read(KeyFiles.kesSigningKeyRead("f", source(KeyFiles.KesSigningKeyType)))
      ),
      (
        "bls",
        KeyEnvelopeType.BlsSigningKey,
        KeyFiles.blsSigningKeys("f", utf8(text(KeyFiles.BlsSigningKeyType))).void
      ),
      (
        "bls array",
        KeyEnvelopeType.BlsSigningKey,
        KeyFiles
          .blsSigningKeys("f", utf8(s"[${blsEnvelope(1)}, ${text(KeyFiles.BlsSigningKeyType)}]"))
          .void
      )
    )

  test("a refusal of a key file's fields, hex, type or CBOR is a value with none of the file") {
    val secret = bstr(blsKey(1).toBytes)
    val key = blsKey(1).toBytes.hex
    val cases: List[(String, String => String, KeyEnvelopeType => ForgeKeyProblem)] = List(
      (
        "a key as the type",
        _ => envelope(key, secret),
        typ => ForgeKeyProblem.EnvelopeType(typ, None)
      ),
      (
        "a key in the type",
        typ => envelope(s"$typ $key", secret),
        typ => ForgeKeyProblem.EnvelopeType(typ, None)
      ),
      (
        "a character that is not hex",
        typ => envelope(typ, "5820" + "zq" + key.drop(2)),
        _ => ForgeKeyProblem.Hex(KeyHexProblem.InvalidCharacter(4))
      ),
      (
        "an odd length",
        typ => envelope(typ, secret.drop(1)),
        _ => ForgeKeyProblem.Hex(KeyHexProblem.OddLength(67))
      ),
      (
        "a tag whose number is key bytes",
        typ => envelope(typ, "db" + key.take(16) + "00"),
        _ => ForgeKeyProblem.ExpectedByteString(KeyShape.Tag)
      ),
      (
        "a simple value",
        typ => envelope(typ, "f8ea"),
        _ => ForgeKeyProblem.Cbor(KeyCborProblem.SimpleValue)
      ),
      (
        "a reserved head",
        typ => envelope(typ, "5c" + key),
        _ => ForgeKeyProblem.Cbor(KeyCborProblem.ReservedInformation)
      ),
      (
        "a key in an array",
        typ => s"""{"type": "$typ", "description": "", "cborHex": ["$secret"]}""",
        _ => ForgeKeyProblem.Field(EnvelopeField.CborHex, KeyFieldProblem.NotString(JsonKind.Array))
      ),
      (
        "a key as a number",
        typ => s"""{"type": "$typ", "description": "", "cborHex": 5820}""",
        _ =>
          ForgeKeyProblem.Field(EnvelopeField.CborHex, KeyFieldProblem.NotString(JsonKind.Number))
      ),
      (
        "a key under another name",
        typ => s"""{"type": "$typ", "description": "", "$key": "$secret"}""",
        _ => ForgeKeyProblem.Field(EnvelopeField.CborHex, KeyFieldProblem.Missing)
      )
    )
    for
      (name, text, expected) <- cases
      (reader, typ, got) <- refusals(text)
    do
      // not `assertEquals`: its failure would show what the refusal holds
      assert(got == Left(ForgeError.KeyFile("f", expected(typ))), s"$name, $reader")
  }

  test("a refusal of a key file's JSON names the fault and its place, and shows none of the file") {
    val secret = bstr(blsKey(1).toBytes)
    val head = """{"type": "t", "cborHex": """
    val deep = "[" * 200000 + "\"" + secret + "\"" + "]" * 200000
    def syntax(fault: KeyJsonFault, at: Int) =
      ForgeKeyProblem.Json(KeyJsonProblem.Syntax(fault, at))
    val expecting = KeyJsonFault.Unexpected(NativeJson.Expected.ObjectSeparator)
    // the first case: an exponent takes no `a`, a character aeson's message shows
    // the last three: the fault is where the member's name should be, not at the comma before it
    val cases: List[(String, String, ForgeKeyProblem)] = List(
      ("unquoted hex", head + "5820ea" + secret + "}", syntax(KeyJsonFault.NumberCharacter, 25)),
      ("a sign without a number", head + "-ea}", syntax(KeyJsonFault.NumberCharacter, 25)),
      ("a leading zero", head + "05820}", syntax(KeyJsonFault.LeadingZero, 25)),
      (
        "bare text",
        head + "x" + secret + "}",
        syntax(KeyJsonFault.Unexpected(NativeJson.Expected.Value), 25)
      ),
      (
        "two values",
        s"""$head"$secret"  "$secret"}""",
        syntax(expecting, 25 + secret.length + 4)
      ),
      ("no end quote", s"""$head"$secret""", syntax(KeyJsonFault.StringEnd, 25)),
      (
        "no end",
        s"""$head"$secret"""" + "\n",
        syntax(
          KeyJsonFault.EndOfInput(NativeJson.Expected.ObjectSeparator),
          25 + secret.length + 3
        )
      ),
      (
        "input after it",
        s"""$head"$secret"} $secret""",
        ForgeKeyProblem.Json(KeyJsonProblem.TrailingInput)
      ),
      (
        "a deep value",
        head + deep + "}",
        ForgeKeyProblem.Field(EnvelopeField.CborHex, KeyFieldProblem.NotString(JsonKind.Array))
      ),
      (
        "no member after the comma",
        """{"type":"t",   """,
        syntax(KeyJsonFault.EndOfInput(NativeJson.Expected.KeyLiteral), 15)
      ),
      (
        "no name after the comma",
        s"""{"type":"t",  $secret}""",
        syntax(KeyJsonFault.Unexpected(NativeJson.Expected.KeyLiteral), 14)
      ),
      (
        "a name without an end quote",
        s"""{"type":"t",  "$secret""",
        syntax(KeyJsonFault.StringEnd, 14)
      )
    )
    val got = onSmallStack(
      cases.map((name, text, expected) =>
        (
          name,
          expected,
          List(
            KeyFiles.vrfSigningKeyRead("f", _.adopt(text.getBytes("UTF-8"))).map(_.void),
            KeyFiles.kesSigningKeyRead("f", _.adopt(text.getBytes("UTF-8"))).map(_.void),
            Right(KeyFiles.blsSigningKeys("f", utf8(text)).void)
          )
        )
      )
    )
    got.foreach { (name, expected, results) =>
      assert(results.forall(_ == Right(Left(ForgeError.KeyFile("f", expected)))), name)
    }
    // a value that is no envelope: a BLS key file may hold an array of them too
    val text = s""""$secret""""
    val found = JsonKind.String
    def refused(problem: KeyJsonProblem) =
      Left(ForgeError.KeyFile("f", ForgeKeyProblem.Json(problem)))
    assert(
      KeyFiles.vrfSigningKey("f", text).void == refused(KeyJsonProblem.NotAnEnvelope(found)),
      "a string for the VRF key's envelope"
    )
    assert(
      KeyFiles.blsSigningKeys("f", utf8(text)).void == refused(KeyJsonProblem.NotEnvelopes(found)),
      "a string for the BLS keys"
    )
  }

  test("a refusal's text says what is wrong, where, and which type was expected") {
    val shown = List(
      ForgeKeyProblem.Json(KeyJsonProblem.Syntax(KeyJsonFault.NumberCharacter, 25)) ->
        "not JSON: an unexpected character in a number, at byte 25",
      ForgeKeyProblem.Json(KeyJsonProblem.NotAnEnvelope(JsonKind.Array)) ->
        "expected a text envelope, a JSON object, found Array",
      ForgeKeyProblem.Json(KeyJsonProblem.NotEnvelopes(JsonKind.Number)) ->
        "expected a text envelope, a JSON object, or an array of them, found Number",
      ForgeKeyProblem.Field(EnvelopeField.CborHex, KeyFieldProblem.Missing) -> "cborHex: missing",
      ForgeKeyProblem.Hex(KeyHexProblem.InvalidCharacter(4)) ->
        "cborHex: not hex at character 4",
      ForgeKeyProblem.EnvelopeType(KeyEnvelopeType.KesSigningKey, None) ->
        "expected an envelope of type KesSigningKey_ed25519_kes_2^6, found another type",
      ForgeKeyProblem.EnvelopeType(
        KeyEnvelopeType.VrfSigningKey,
        Some(KeyEnvelopeType.VrfVerificationKey)
      ) ->
        "expected an envelope of type VrfSigningKey_PraosVRF, found VrfVerificationKey_PraosVRF",
      ForgeKeyProblem.Cbor(KeyCborProblem.TrailingBytes) ->
        "cborHex is not one CBOR item: trailing bytes after the item"
    )
    shown.foreach { (problem, text) =>
      assertEquals(ForgeError.KeyFile("f", problem).message, s"key file f: $text")
    }
  }

  test("an envelope with a deeply nested member that is not read loads, on a small stack") {
    val vrf =
      Draft03Prover.SigningKey.fromSeed(hex("01" * 32)).fold(e => fail(e.toString), identity)
    def deep(typ: String, cbor: String) =
      s"""{"x": ${"[" * 200000}${"]" * 200000}, ${envelope(typ, cbor).drop(1)}"""
    val read = onSmallStack(
      (
        KeyFiles
          .vrfSigningKeyRead(
            "f",
            _.adopt(deep(KeyFiles.VrfSigningKeyType, bstr(vrf.toBytes)).getBytes("UTF-8"))
          )
          .map(_.map(_.publicKey)),
        scalars(deep(KeyFiles.BlsSigningKeyType, bstr(blsKey(1).toBytes)))
      )
    )
    assert(read == (Right(Right(vrf.publicKey)), Right(Vector(blsKey(1).toBytes))))
  }

  test("a BLS key file of another envelope type, not a scalar, or not envelopes is refused") {
    assertEquals(
      scalars(envelope(KeyFiles.VrfSigningKeyType, bstr(blsKey(1).toBytes))),
      Left(
        ForgeError.KeyFile(
          "bls.skey",
          ForgeKeyProblem.EnvelopeType(
            KeyEnvelopeType.BlsSigningKey,
            Some(KeyEnvelopeType.VrfSigningKey)
          )
        )
      )
    )
    assert(
      scalars(envelope(KeyFiles.BlsSigningKeyType, bstr(hex("00" * 32)))).left.exists {
        case ForgeError.KeyFile(_, ForgeKeyProblem.Bls(_)) => true
        case _                                             => false
      }
    )
    // the stable releases' spelling is named and not read
    assertEquals(
      scalars(blsEnvelope(1).replace("Minimal", "Mininimal")),
      Left(
        ForgeError.KeyFile(
          "bls.skey",
          ForgeKeyProblem.EnvelopeType(
            KeyEnvelopeType.BlsSigningKey,
            Some(KeyEnvelopeType.BlsSigningKeyMisspelt)
          )
        )
      )
    )
  }

  test("the first element of a BLS key array that is no envelope is refused for its own fault") {
    def refused(problem: ForgeKeyProblem) = Left(ForgeError.KeyFile("bls.skey", problem))
    val good = blsEnvelope(1)
    assertEquals(
      scalars(s"[$good, 5, {}]"),
      refused(ForgeKeyProblem.Json(KeyJsonProblem.NotAnEnvelope(JsonKind.Number)))
    )
    assertEquals(
      scalars(s"[$good, {}, 5]"),
      refused(ForgeKeyProblem.Field(EnvelopeField.Type, KeyFieldProblem.Missing))
    )
    // every envelope is read before the type of one is checked
    assertEquals(
      scalars(
        s"""[${envelope("other", "80")}, {"type": "x", "description": "", "cborHex": "8"}]"""
      ),
      refused(ForgeKeyProblem.Hex(KeyHexProblem.OddLength(1)))
    )
    assertEquals(
      scalars("5"),
      refused(ForgeKeyProblem.Json(KeyJsonProblem.NotEnvelopes(JsonKind.Number)))
    )
  }

  test("a VRF key read for credentials that are not taken is erased; one that is taken is kept") {
    def key() = Draft03Prover.SigningKey.fromSeed(hex("07" * 32)).toOption.get
    val alpha = hex("01")
    val failure: Either[ForgeError, Int] =
      Left(ForgeError.KeyFile("kes.skey", ForgeKeyProblem.OtherPermissions(0x1ff)))
    val refused = key()
    assertEquals(KeyFiles.erasedUnless(refused, failure)(_ => true), failure)
    assertEquals(refused.prove(alpha), Left(Draft03Prover.Failure.MissingSigningKey))
    assertEquals(refused.toBytes.take(32), hex("00" * 32), "the seed after a failure")
    val notKept = key()
    assertEquals(KeyFiles.erasedUnless(notKept, Right(2))(_ == 1), Right(2))
    assertEquals(notKept.output(alpha), Left(Draft03Prover.Failure.MissingSigningKey))
    val kept = key()
    assertEquals(KeyFiles.erasedUnless(kept, Right(1))(_ == 1), Right(1))
    assert(kept.prove(alpha).isRight, "the key the credentials keep was erased")
  }

  test("a VRF key read for credentials whose read throws is erased, and the throw passes on") {
    def key() = Draft03Prover.SigningKey.fromSeed(hex("07" * 32)).toOption.get
    val alpha = hex("01")
    val thrown = key()
    def failing: Either[ForgeError, Int] = throw new IllegalStateException("the read failed")
    intercept[IllegalStateException](KeyFiles.erasedUnless(thrown, failing)(_ => true))
    assertEquals(thrown.prove(alpha), Left(Draft03Prover.Failure.MissingSigningKey))
    val fatal = key()
    def overflowing: Either[ForgeError, Int] = throw new StackOverflowError()
    // munit's intercept does not catch a fatal error, so the suite catches it here
    val caught =
      try
        KeyFiles.erasedUnless(fatal, overflowing)(_ => true)
        None
      catch case e: StackOverflowError => Some(e)
    assert(caught.isDefined, "the fatal error did not pass through")
    assertEquals(fatal.prove(alpha), Left(Draft03Prover.Failure.MissingSigningKey))
  }
