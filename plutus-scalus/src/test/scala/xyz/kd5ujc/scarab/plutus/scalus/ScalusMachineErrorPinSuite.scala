// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.nio.charset.MalformedInputException
import java.util.jar.JarFile
import scala.jdk.CollectionConverters.*
import scala.util.Using
import munit.FunSuite
import scalus.uplc.{Constant, DefaultFun, DefaultUni, NamedDeBruijn, Term}
import scalus.uplc.eval.{
  BuiltinError,
  BuiltinException,
  BuiltinTermArgumentExpectedMachineError,
  CaseBoolBranchMissing,
  CaseDataNonConstrError,
  CaseDataNotSupportedError,
  CaseIndexOutOfBounds,
  CaseListBranchError,
  CasePairBranchError,
  CaseUnitBranchMissing,
  CekValue,
  DeserializationError,
  EvaluationFailure,
  InvalidReturnValue,
  KnownTypeUnliftingError,
  MachineError,
  MissingCaseBranch,
  NonConstrScrutinized,
  NonFunctionalApplicationMachineError,
  NonPolymorphicInstantiationMachineError,
  OpenTermEvaluatedMachineError,
  OutOfExBudgetError,
  UnexpectedBuiltinTermArgumentMachineError,
  UnknownBuiltin
}
import scalus.cardano.ledger.{ExUnits as ScalusExUnits, Word64}
import xyz.kd5ujc.scarab.plutus.{BackendFailure, EvalFailure, ExternalScriptFailure, ScriptFailure}

/** Pins every `Throwable` subclass in `scalus.uplc.eval` of the resolved Scalus JAR and verifies
  * `BuiltinError.cause` unwrapping so provider/JNI defects never masquerade as script verdicts.
  */
final class ScalusMachineErrorPinSuite extends FunSuite:

  private val basePinnedThrowables: Set[String] = Set(
    "scalus.uplc.eval.BuiltinError",
    "scalus.uplc.eval.BuiltinException",
    "scalus.uplc.eval.BuiltinTermArgumentExpectedMachineError",
    "scalus.uplc.eval.CaseBoolBranchMissing",
    "scalus.uplc.eval.CaseDataNonConstrError",
    "scalus.uplc.eval.CaseDataNotSupportedError",
    "scalus.uplc.eval.CaseIndexOutOfBounds",
    "scalus.uplc.eval.CaseListBranchError",
    "scalus.uplc.eval.CaseOnBuiltinError",
    "scalus.uplc.eval.CasePairBranchError",
    "scalus.uplc.eval.CaseUnitBranchMissing",
    "scalus.uplc.eval.DeserializationError",
    "scalus.uplc.eval.EvaluationFailure",
    "scalus.uplc.eval.InvalidReturnValue",
    "scalus.uplc.eval.KnownTypeUnliftingError",
    "scalus.uplc.eval.MachineError",
    "scalus.uplc.eval.MissingCaseBranch",
    "scalus.uplc.eval.NonConstrScrutinized",
    "scalus.uplc.eval.NonFunctionalApplicationMachineError",
    "scalus.uplc.eval.NonPolymorphicInstantiationMachineError",
    "scalus.uplc.eval.OpenTermEvaluatedMachineError",
    "scalus.uplc.eval.OutOfExBudgetError",
    "scalus.uplc.eval.StackTraceMachineError",
    "scalus.uplc.eval.UnexpectedBuiltinTermArgumentMachineError",
    "scalus.uplc.eval.UnknownBuiltin"
  )

  private val snapshotExtraThrowables: Set[String] = Set(
    "scalus.uplc.eval.PlutusCoreVersionNotAvailable"
  )

  test("every Throwable class in scalus.uplc.eval of the resolved JAR is pinned") {
    val loc = classOf[MachineError].getProtectionDomain.getCodeSource.getLocation
    val jarPath = java.nio.file.Paths.get(loc.toURI).toFile
    assert(jarPath.isFile, s"expected scalus_3 JAR, got $jarPath")
    val loader = classOf[MachineError].getClassLoader
    val discovered = Using.resource(new JarFile(jarPath)) { jar =>
      jar
        .entries()
        .asScala
        .map(_.getName)
        .filter(n => n.startsWith("scalus/uplc/eval/") && n.endsWith(".class") && !n.contains("$"))
        .map(n => n.stripSuffix(".class").replace('/', '.'))
        .filter { clsName =>
          val cls = Class.forName(clsName, false, loader)
          classOf[Throwable].isAssignableFrom(cls)
        }
        .toSet
    }
    val expected =
      if ScalusSupport.supportsPlutus1_73 then basePinnedThrowables ++ snapshotExtraThrowables
      else basePinnedThrowables
    assertEquals(
      discovered,
      expected,
      s"unpinned or missing Throwable classes in scalus.uplc.eval: added=${discovered -- expected}, removed=${expected -- discovered}"
    )
  }

  test("every concrete MachineError and InvalidReturnValue maps to its closed EvalFailure class") {
    val unitTerm = Term.Const(Constant.Unit)
    val unitVal = CekValue.VCon(Constant.Unit)
    val env = Seq.empty[(String, CekValue)]
    val v = (1, 1, 0)

    assertEquals(
      ScalusErrorClassification.classifyEvalError(
        new OutOfExBudgetError(ScalusExUnits(1L, 1L), env),
        Vector.empty,
        v
      ),
      EvalFailure.OutOfBudget
    )

    assert(
      ScalusErrorClassification.classifyEvalError(
        new OpenTermEvaluatedMachineError(NamedDeBruijn("x", 1), env),
        Vector.empty,
        v
      ) match
        case EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.MachineFailure, _, _)
            ) =>
          true
        case _ => false
    )

    assert(
      ScalusErrorClassification.classifyEvalError(
        new UnknownBuiltin(DefaultFun.AddInteger, env),
        Vector.empty,
        v
      ) match
        case EvalFailure.Unsupported(BackendFailure.Defect(_)) => true
        case _                                                 => false
    )

    assert(
      ScalusErrorClassification.classifyEvalError(
        new EvaluationFailure(env),
        Vector("t1"),
        v
      ) match
        case EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.ExplicitError, _, Vector("t1"))
            ) =>
          true
        case _ => false
    )

    assert(
      ScalusErrorClassification.classifyEvalError(
        new InvalidReturnValue(unitTerm),
        Vector.empty,
        v
      ) match
        case EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.InvalidReturnValue, _, _)
            ) =>
          true
        case _ => false
    )

    val builtinFailures: List[Throwable] = List(
      new BuiltinException("bad arg"),
      new DeserializationError(DefaultFun.UnIData, unitVal),
      new KnownTypeUnliftingError(DefaultUni.Integer, unitVal)
    )
    for err <- builtinFailures do
      ScalusErrorClassification.classifyEvalError(err, Vector.empty, v) match
        case EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.BuiltinFailure, _, _)
            ) =>
          ()
        case other => fail(s"expected BuiltinFailure for ${err.getClass.getSimpleName}, got $other")

    val machineFailures: List[Throwable] = List(
      new BuiltinTermArgumentExpectedMachineError(unitTerm, env),
      new NonFunctionalApplicationMachineError(unitVal, env),
      new NonPolymorphicInstantiationMachineError(unitVal, env),
      new UnexpectedBuiltinTermArgumentMachineError(unitTerm, env),
      new MissingCaseBranch(Word64.fromUnsignedInt(0), env),
      new NonConstrScrutinized(unitVal, env),
      new CaseBoolBranchMissing(true, 0, env),
      new CaseDataNonConstrError(scalus.uplc.builtin.Data.I(0), env),
      new CaseDataNotSupportedError(env),
      new CaseIndexOutOfBounds(BigInt(0), 0, env),
      new CaseListBranchError(0, env),
      new CasePairBranchError(0, env),
      new CaseUnitBranchMissing(0, env)
    )
    for err <- machineFailures do
      ScalusErrorClassification.classifyEvalError(err, Vector.empty, v) match
        case EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.MachineFailure, _, _)
            ) =>
          ()
        case other => fail(s"expected MachineFailure for ${err.getClass.getSimpleName}, got $other")
  }

  test("BuiltinError unwraps provider/JNI/JVM defects to Unsupported, never ScriptFailure") {
    val unitTerm = Term.Const(Constant.Unit)
    val env = Seq.empty[(String, CekValue)]
    val v = (1, 1, 0)

    def wrap(fun: DefaultFun, cause: Throwable): EvalFailure =
      ScalusErrorClassification.classifyEvalError(
        new BuiltinError(fun, unitTerm, cause, env),
        Vector("log"),
        v
      )

    // Stack overflow inside builtin -> StackExhausted
    assertEquals(
      wrap(DefaultFun.EqualsData, new StackOverflowError("deep")),
      EvalFailure.Unsupported(BackendFailure.StackExhausted)
    )

    // LinkageError on native crypto builtin -> NativeCryptoUnavailable
    assert(
      wrap(DefaultFun.VerifyEd25519Signature, new UnsatisfiedLinkError("libscalus_crypto")) match
        case EvalFailure.Unsupported(BackendFailure.NativeCryptoUnavailable(_)) => true
        case _                                                                  => false
    )

    // LinkageError on non-crypto builtin -> Defect
    assert(
      wrap(DefaultFun.AddInteger, new NoClassDefFoundError("missing")) match
        case EvalFailure.Unsupported(BackendFailure.Defect(_)) => true
        case _                                                 => false
    )

    // Implementation defects (direct, nested Error, unrecognized nested cause, depth > 16, cycle) -> Defect
    val deepChain: Throwable = (1 to 20).foldLeft[Throwable](new IllegalArgumentException("leaf"))(
      (cause, i) => new IllegalArgumentException(s"layer-$i", cause)
    )
    val cyclicA = new IllegalArgumentException("cycle-a")
    val cyclicB = new IllegalArgumentException("cycle-b", cyclicA)
    cyclicA.initCause(cyclicB)
    val defects: List[Throwable] = List(
      new NullPointerException("npe"),
      new ClassCastException("cce"),
      new MatchError("me"),
      new IllegalStateException("ise"),
      new NotImplementedError("todo"),
      new AssertionError("constr must be non-negative"),
      new IllegalArgumentException("wrapper", new NullPointerException("nested npe")),
      new IllegalArgumentException("wrapper", new AssertionError("nested assertion")),
      new IllegalArgumentException("wrapper", new RuntimeException("unrecognized inner")),
      deepChain,
      cyclicA,
      new RuntimeException("unknown runtime exception")
    )
    for defect <- defects do
      wrap(DefaultFun.AddInteger, defect) match
        case EvalFailure.Unsupported(BackendFailure.Defect(_)) => ()
        case other =>
          fail(s"expected Unsupported(Defect) for ${defect.getClass.getName}, got $other")

    // Decode boundary also rejects wrapped defects, over-deep chains, and cyclic chains as BackendFailure.Defect
    assert(
      ScalusErrorClassification.classifyDecodeError(
        new IllegalArgumentException("bad", new AssertionError("decode defect"))
      ) match
        case Left(BackendFailure.Defect(_)) => true
        case _                              => false
    )
    assert(
      ScalusErrorClassification.classifyDecodeError(deepChain) match
        case Left(BackendFailure.Defect(_)) => true
        case _                              => false
    )
    assert(
      ScalusErrorClassification.classifyDecodeError(cyclicA) match
        case Left(BackendFailure.Defect(_)) => true
        case _                              => false
    )

    // Genuine script-caused builtin failures -> ScriptFailure.External(BuiltinFailure)
    val scriptErrors: List[Throwable] = List(
      new BuiltinException("division by zero"),
      new IllegalArgumentException("bad slice"),
      new ArithmeticException("/ by zero"),
      new IndexOutOfBoundsException("empty list"),
      new NoSuchElementException("head of empty"),
      new UnsupportedOperationException("tail of empty list"),
      new MalformedInputException(1)
    )
    for err <- scriptErrors do
      wrap(DefaultFun.DivideInteger, err) match
        case EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.BuiltinFailure, _, Vector("log"))
            ) =>
          ()
        case other =>
          fail(s"expected Script(BuiltinFailure) for ${err.getClass.getName}, got $other")
  }
