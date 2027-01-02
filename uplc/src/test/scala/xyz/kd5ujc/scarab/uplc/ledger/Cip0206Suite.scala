// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.ledger

import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqPlutusBuiltins
import xyz.kd5ujc.scarab.uplc.{
  Availability,
  Constant,
  DefaultFun,
  PlutusData,
  PlutusLanguage,
  PlutusRelease,
  Program,
  ProgramVersion,
  ProtocolMajor,
  SemanticsVariant,
  Term
}
import xyz.kd5ujc.scarab.uplc.builtin.{BuiltinFailure, EvaluationFailure}
import xyz.kd5ujc.scarab.uplc.builtin.extended.{Cip0206Failure, Cip0206Part}
import xyz.kd5ujc.scarab.uplc.cek.{BudgetMode, CekError, CekReport, CekResult}
import xyz.kd5ujc.scarab.uplc.cek.Terms.*
import xyz.kd5ujc.scarab.uplc.cost.{DefaultCostModels, ExBudget}
import xyz.kd5ujc.scarab.uplc.flat.{FlatError, FlatWriter, ScriptDecodeError}

/** The CIP-0206 prototype builtins of Dingo's post-quantum prototype, a Deviation of the
  * pq-prototype branch with no Haskell reference, against plutigo 5a9a468: where a network's
  * genesis opens them a V3 or V4 script decodes with them and nothing else changes
  * (`syn/program_validation .go:157-170`, `builtin/availability.go:335-342`), their verdicts on the
  * CIP-0206 vectors (`fixtures/pq/cip0206/test-vectors.json`, the file plutigo tests with,
  * `cek/testdata/cip0206- test-vectors.json`), the failures on malformed objects in plutigo's order
  * and words (`cek/pq_signature.go:87-141`), and their fixed costs, charged before the objects are
  * read (`cek/cost_model_builtins.go:748-790`, `cek/pq_optin_test.go:77-147`).
  */
final class Cip0206Suite extends munit.FunSuite:
  private given PlutusRelease = PlutusRelease.Plutus1_71

  private val Ml = DefaultFun.VerifyMlDsaSignature
  private val Slh = DefaultFun.VerifySlhDsaSignature
  private val V3 = PlutusLanguage.V3
  private val pv11 = ProtocolMajor.VanRossem
  private val Limit = ExBudget.of(10000000000L, 14000000L)

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(s"$e"), identity)

  private val vectors: Json =
    parser
      .parse(Files.readString(Path.of("fixtures/pq/cip0206/test-vectors.json")))
      .fold(e => fail(e.message), identity)

  private def field[A: Decoder](json: Json, name: String): A =
    json.hcursor.get[A](name).fold(e => fail(s"$name: ${e.message}"), identity)

  private def list(name: String): Vector[Json] = field[Vector[Json]](vectors, name)

  private val message: Bytes = hex(field[String](vectors, "message"))

  /** The genuine key and signature object of the scheme `algId` (the encoding vectors). */
  private def pair(algId: Int): (Bytes, Bytes) =
    def of(kind: Int) = list("encoding")
      .find(e => field[Int](e, "algId") == algId && field[Int](e, "kind") == kind)
      .map(e => hex(field[String](e, "object")))
      .getOrElse(fail(s"no object $algId/$kind"))
    (of(1), of(2))

  private val (mlKey, mlSignature) = pair(1)
  private val (slhKey, slhSignature) = pair(4)

  private def call(function: DefaultFun, key: Bytes, msg: Bytes, signature: Bytes): Term =
    app(
      builtin(function),
      con(Constant.ByteString(key)),
      con(Constant.ByteString(msg)),
      con(Constant.ByteString(signature))
    )

  private def context(language: PlutusLanguage): LedgerContext =
    val list = DefaultCostModels.list(language, SemanticsVariant.of(language, pv11))
    LedgerContext.make(language, list)._2.fold(e => fail(e.toString), identity)

  private lazy val v3Context = context(V3)

  /** The machine on `term` as the ledger runs a script's term at protocol 11. */
  private def run(term: Term, budget: ExBudget = Limit): CekReport =
    LedgerEval
      .evaluateTerm(BudgetMode.Restricting(budget), pv11, ProgramVersion.V1_0_0, v3Context, term)
      .fold(e => fail(s"no verdict: $e"), identity)

  private def verdict(report: CekReport): Either[CekError, Boolean] = report.result match
    case CekResult.SuccessConstant(Constant.Bool(b)) => Right(b)
    case CekResult.Failure(failure)                  => Left(failure.error)
    case other                                       => fail(s"not a boolean: $other")

  private def objectFailure(report: CekReport): (DefaultFun, Cip0206Failure) = verdict(report) match
    case Left(
          CekError.Builtin(
            function,
            BuiltinFailure.Evaluation(EvaluationFailure.Cip0206Object(_, f))
          )
        ) =>
      (function, f)
    case other => fail(s"expected a failure of the objects, got $other")

  /** The budget of the machine around one saturated call on three constants at protocol 11: startup
    * and seven steps of 16000 CPU and 100 memory, as plutigo counts it
    * (`cek/pq_optin_test.go:83-85`).
    */
  private val Machine = ExBudget.of(112100L, 800L)

  private def words(bytes: Bytes): Long = if bytes.size == 0 then 1L else (bytes.size - 1) / 8 + 1L

  private def builtinCost(function: DefaultFun, msg: Bytes): ExBudget = function match
    case DefaultFun.VerifyMlDsaSignature => ExBudget.of(153000000L + 15000L * words(msg), 10L)
    case _                               => ExBudget.of(96000000L + 5000L * words(msg), 10L)

  private def plus(a: ExBudget, b: ExBudget): ExBudget =
    ExBudget.of(a.cpu.toLong + b.cpu.toLong, a.memory.toLong + b.memory.toLong)

  test("the verification vectors: True, False or a failure of the builtin, each as plutigo") {
    val cases = list("verification")
    assertEquals(cases.size, 16)
    cases.foreach { vector =>
      val description = field[String](vector, "description")
      val function = DefaultFun
        .fromName(field[String](vector, "builtin"))
        .getOrElse(fail(s"$description: no builtin"))
      val msg = hex(field[String](vector, "message"))
      val report = run(
        call(
          function,
          hex(field[String](vector, "publicKey")),
          msg,
          hex(field[String](vector, "signature"))
        )
      )
      vector.hcursor.downField("expected").focus.flatMap(_.asBoolean) match
        case Some(expected) =>
          assertEquals(verdict(report), Right(expected), description)
          assertEquals(report.budget.spent, plus(Machine, builtinCost(function, msg)), description)
        case None =>
          assertEquals(objectFailure(report)._1, function, description)
          // the failure is charged the builtin's cost and the startup, not the steps yet to be
          // spent (plutigo reports the same)
          assertEquals(
            report.budget.spent,
            plus(ExBudget.of(100L, 100L), builtinCost(function, msg)),
            description
          )
    }
  }

  test("a failure of the objects in plutigo's order, with its words in the log") {
    def withByte(bytes: Bytes, index: Int, value: Int): Bytes =
      val array = bytes.toArray
      array(index) = value.toByte
      Bytes.wrap(array)
    val cases: Vector[(String, Term, Cip0206Failure, String)] = Vector(
      (
        "empty key",
        call(Ml, Bytes.empty, message, mlSignature),
        Cip0206Failure.ShorterThanHeader(Cip0206Part.PublicKey, 0),
        "public key: object of 0 bytes is shorter than its header"
      ),
      (
        "three-byte signature",
        call(Ml, mlKey, message, mlSignature.take(3)),
        Cip0206Failure.ShorterThanHeader(Cip0206Part.Signature, 3),
        "signature: object of 3 bytes is shorter than its header"
      ),
      (
        "key version 2",
        call(Ml, withByte(mlKey, 0, 2), message, mlSignature),
        Cip0206Failure.UnsupportedVersion(Cip0206Part.PublicKey, 2),
        "public key: unsupported encoding version 0x02"
      ),
      (
        "signature version 0, key checked first",
        call(Ml, withByte(mlKey, 3, 3), message, withByte(mlSignature, 0, 0)),
        Cip0206Failure.OtherKind(Cip0206Part.PublicKey, 3),
        "public key: object kind 0x03, expected 0x01"
      ),
      (
        "signature version 0",
        call(Ml, mlKey, message, withByte(mlSignature, 0, 0)),
        Cip0206Failure.UnsupportedVersion(Cip0206Part.Signature, 0),
        "signature: unsupported encoding version 0x00"
      ),
      (
        "a key where the signature goes",
        call(Slh, slhKey, message, slhKey),
        Cip0206Failure.OtherKind(Cip0206Part.Signature, 1),
        "signature: object kind 0x01, expected 0x02"
      ),
      (
        "ML-DSA-44 key, ML-DSA-65 signature",
        call(Ml, mlKey, message, pair(2)._2),
        Cip0206Failure.AlgorithmMismatch(1, 2),
        "public key algorithm 0x0001 does not match signature algorithm 0x0002"
      ),
      (
        "SLH-DSA objects to the ML-DSA builtin",
        call(Ml, slhKey, message, slhSignature),
        Cip0206Failure.UnsupportedAlgorithm(4),
        "unsupported algorithm 0x0004"
      ),
      (
        "ML-DSA objects to the SLH-DSA builtin",
        call(Slh, mlKey, message, mlSignature),
        Cip0206Failure.UnsupportedAlgorithm(1),
        "unsupported algorithm 0x0001"
      ),
      (
        "unassigned identifier 0x7ffe on both",
        call(
          Slh,
          withByte(withByte(slhKey, 1, 0x7f), 2, 0xfe),
          message, {
            withByte(withByte(slhSignature, 1, 0x7f), 2, 0xfe)
          }
        ),
        Cip0206Failure.UnsupportedAlgorithm(0x7ffe),
        "unsupported algorithm 0x7ffe"
      ),
      (
        "ML-DSA-44 key a byte short",
        call(Ml, mlKey.take(mlKey.size - 1), message, mlSignature),
        Cip0206Failure.BodySize(Cip0206Part.PublicKey, 1311, 1312),
        "public key body of 1311 bytes, expected 1312"
      ),
      (
        "SLH-DSA signature a byte long",
        call(Slh, slhKey, message, slhSignature ++ Bytes.wrap(Array[Byte](0))),
        Cip0206Failure.BodySize(Cip0206Part.Signature, 7857, 7856),
        "signature body of 7857 bytes, expected 7856"
      )
    )
    cases.foreach { (name, term, expected, line) =>
      val report = run(term)
      assertEquals(objectFailure(report)._2, expected, name)
      assertEquals(report.logs, Vector(line), name)
    }
  }

  test("a well-formed pair that does not verify is False, whatever its bodies hold") {
    def body(size: Int, byte: Int) = Bytes.wrap(Array.fill(size)(byte.toByte))
    for
      (function, algId, keySize, signatureSize) <- Vector(
        (Ml, 1, 1312, 2420),
        (Ml, 2, 1952, 3309),
        (Ml, 3, 2592, 4627),
        (Slh, 4, 32, 7856)
      )
      fill <- Vector(0x00, 0xff)
    do
      val (key, signature) = pair(algId)
      val name = s"$function $algId $fill"
      assertEquals(
        verdict(run(call(function, key, message, signature.take(4) ++ body(signatureSize, fill)))),
        Right(false),
        s"$name signature"
      )
      assertEquals(
        verdict(run(call(function, key.take(4) ++ body(keySize, fill), message, signature))),
        Right(false),
        s"$name key"
      )
  }

  test("CPU linear in the words of the message, memory 10, as plutigo's fixed costs") {
    for
      (function, key, signature) <- Vector((Ml, mlKey, mlSignature), (Slh, slhKey, slhSignature))
      size <- Vector(0, 1, 8, 9, 47, 1000, 65536)
    do
      val msg = Bytes.wrap(Array.fill(size)(7.toByte))
      val report = run(call(function, key, msg, signature))
      assertEquals(verdict(report), Right(false), s"$function $size")
      assertEquals(
        report.budget.spent,
        plus(Machine, builtinCost(function, msg)),
        s"$function $size"
      )
    // the figures plutigo gives (RAN at 5a9a468): 153,127,100 for an empty message to ML-DSA and
    // 137,072,100 for 65,536 bytes to SLH-DSA
    assertEquals(
      run(call(Ml, mlKey, Bytes.empty, mlSignature)).budget.spent,
      ExBudget.of(153127100L, 810L)
    )
    assertEquals(
      run(call(Slh, slhKey, Bytes.wrap(Array.fill(65536)(0.toByte)), slhSignature)).budget.spent,
      ExBudget.of(137072100L, 810L)
    )
  }

  test(
    "the cost is charged before the objects are read: a bad key out of budget is out of budget"
  ) {
    val bad = Bytes.wrap(mlKey.toArray.updated(0, 2.toByte))
    val charge = plus(ExBudget.of(100L, 100L), builtinCost(Ml, message))
    val short = ExBudget.of(charge.cpu.toLong - 1, Limit.memory.toLong)
    verdict(run(call(Ml, bad, message, mlSignature), short)) match
      case Left(CekError.OutOfBudget(_)) => ()
      case other                         => fail(s"expected out of budget, got $other")
    assertEquals(
      objectFailure(run(call(Ml, bad, message, mlSignature), charge))._2,
      Cip0206Failure.UnsupportedVersion(Cip0206Part.PublicKey, 2)
    )
  }

  private def script(function: DefaultFun): Bytes =
    val (key, signature) = function match
      case DefaultFun.VerifyMlDsaSignature => (mlKey, mlSignature)
      case _                               => (slhKey, slhSignature)
    FlatWriter.script(Program(ProgramVersion.V1_0_0, call(function, key, message, signature)))

  private def admitted(
      language: PlutusLanguage,
      protocol: ProtocolMajor,
      builtins: PqPlutusBuiltins,
      function: DefaultFun
  ): Either[LedgerEval.NotAdmitted, Program] =
    LedgerEval.deserialiseScript(language, protocol, script(function))(using
      summon[PlutusRelease]
    )(using builtins)

  test("closed, a script naming them is refused in phase 1 as the reference refuses tag 106") {
    for
      language <- PlutusLanguage.values.toVector
      protocol <- Vector(7, 9, 11, 12).map(ProtocolMajor(_))
      function <- Vector(Ml, Slh)
      if Availability.languageIntroducedIn(language).value <= protocol.value
    do
      assertEquals(
        admitted(language, protocol, PqPlutusBuiltins.Closed, function),
        Left(
          LedgerOutcome.Refused(
            ScriptDecodeError.Flat(FlatError.UnknownBuiltinTag(function.flatTag))
          )
        ),
        s"$language $protocol $function"
      )
  }

  test("open, V3 and V4 admit them at every protocol; V1 and V2 refuse them as not available") {
    for
      language <- PlutusLanguage.values.toVector
      protocol <- Vector(7, 9, 10, 11, 12).map(ProtocolMajor(_))
      function <- Vector(Ml, Slh)
      if Availability.languageIntroducedIn(language).value <= protocol.value
    do
      val result = admitted(language, protocol, PqPlutusBuiltins.Cip0206, function)
      language match
        case PlutusLanguage.V3 | PlutusLanguage.V4 =>
          assert(result.isRight, s"$language $protocol $function: $result")
        case PlutusLanguage.V1 | PlutusLanguage.V2 =>
          assertEquals(
            result,
            Left(
              LedgerOutcome.Refused(
                ScriptDecodeError.Flat(
                  FlatError.Refused(
                    Availability.Refusal.BuiltinNotAvailable(function, language, protocol)
                  )
                )
              )
            ),
            s"$language $protocol $function"
          )
  }

  test("a V3 script that checks a vector's signature: open it verifies, closed it is refused") {
    def checking(signature: Bytes) = FlatWriter.script(
      Program(
        ProgramVersion.V1_0_0,
        lam(ifThenElse(call(Ml, mlKey, message, signature), unit, error))
      )
    )
    def evaluated(bytes: Bytes, builtins: PqPlutusBuiltins) =
      LedgerEval.evaluateSerialised(
        V3,
        pv11,
        VerboseMode.Quiet,
        v3Context,
        BudgetMode.Restricting(Limit),
        bytes,
        Vector(PlutusData.I(0))
      )(using summon[PlutusRelease])(using builtins)
    evaluated(checking(mlSignature), PqPlutusBuiltins.Cip0206) match
      case ScriptResult.Success(_, _) => ()
      case other                      => fail(s"expected a success, got $other")
    evaluated(checking(pair(2)._2), PqPlutusBuiltins.Cip0206) match
      case ScriptResult.Failure(EvaluationError.Cek(f), _, _) =>
        assertEquals(
          f.error,
          CekError.Builtin(
            Ml,
            BuiltinFailure.Evaluation(
              EvaluationFailure.Cip0206Object(Ml, Cip0206Failure.AlgorithmMismatch(1, 2))
            )
          )
        )
      case other => fail(s"expected a failure of the builtin, got $other")
    assertEquals(
      evaluated(checking(mlSignature), PqPlutusBuiltins.Closed),
      LedgerOutcome.Refused(ScriptDecodeError.Flat(FlatError.UnknownBuiltinTag(106)))
    )
  }
