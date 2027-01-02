// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.ledger

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqPlutusBuiltins
import xyz.kd5ujc.scarab.uplc.{
  Availability,
  Constant,
  DefaultFun,
  DefaultUni,
  PlutusData,
  PlutusLanguage,
  PlutusRelease,
  Program,
  ProgramVersion,
  ProtocolMajor,
  SemanticsVariant,
  SmallStack,
  Term,
  Value,
  Word64
}
import xyz.kd5ujc.scarab.uplc.cek.{BudgetMode, CekError, CekFailure}
import xyz.kd5ujc.scarab.uplc.cek.Terms.*
import xyz.kd5ujc.scarab.uplc.cost.{DefaultCostModels, ExBudget}
import xyz.kd5ujc.scarab.uplc.builtin.extended.{ValueFailure, Values}
import xyz.kd5ujc.scarab.uplc.flat.{FlatError, FlatWriter, ScriptDecodeError}

/** What plutus 1.72.0.0 (`152220ae`), the release the Leios build rc-2026w49 links, changes against
  * 1.71.0.0 (`261766ad`) in the ledger's admission and evaluation of a script, release by release:
  * the scope check of `mkTermToEvaluate` enters `constr` and `case` from protocol 12
  * (`PlutusLedgerApi/Common/Eval.hs:130-134`, `UntypedPlutusCore/Check/Scope.hs:62-69`, plutus
  * #7968), and the decoder's bounds hold at every protocol (`Common/Versions.hs:391-395`, plutus
  * #7973). Everything else is the same in both, which the other suites check under 1.71.0.0.
  */
final class PlutusReleaseSuite extends munit.FunSuite:
  private given PqPlutusBuiltins = PqPlutusBuiltins.Closed
  private val V3 = PlutusLanguage.V3
  private val pv10 = ProtocolMajor.Plomin
  private val pv11 = ProtocolMajor.VanRossem
  private val pv12 = ProtocolMajor.Dijkstra
  private val one = PlutusData.I(1)
  private val Limit = ExBudget.of(10000000000L, 14000000L)

  private def free(i: Long) = Left(FreeVariableError.FreeIndex(Word64.fromBits(i)))

  private def context(using PlutusRelease): LedgerContext =
    LedgerContext
      .make(V3, DefaultCostModels.list(V3, SemanticsVariant.of(V3, pv11)))
      ._2
      .fold(e => fail(e.toString), identity)

  private def v110(term: Term): Program = Program(ProgramVersion.V1_1_0, term)

  private def restricting(script: Program, protocol: ProtocolMajor)(using
      PlutusRelease
  ): ScriptResult =
    LedgerEval.evaluateScriptRestricting(
      V3,
      protocol,
      VerboseMode.Quiet,
      context,
      Limit,
      script,
      Vector(one)
    )

  private val Batch7 = Vector(
    DefaultFun.MultiIndexArray,
    DefaultFun.Policies,
    DefaultFun.AssetCount,
    DefaultFun.KeepPolicies,
    DefaultFun.DropPolicies
  )

  // `builtinsIntroducedIn` (`Common/Versions.hs:322-349`, plutus 1.73.0.0 `88917934`, #8006)
  test(
    "batch 7: from protocol 12 in every language under 1.73.0.0, never under 1.71.0.0 or 1.72.0.0"
  ) {
    PlutusLanguage.values.foreach { language =>
      Batch7.foreach { fun =>
        Vector(PlutusRelease.Plutus1_71, PlutusRelease.Plutus1_72).foreach { release =>
          Vector(11, 12, 13).map(ProtocolMajor(_)).foreach { protocol =>
            assert(
              !Availability.allows(language, protocol, fun)(using release),
              s"$release $language $fun"
            )
          }
        }
        assert(
          !Availability.allows(language, pv11, fun)(using PlutusRelease.Plutus1_73),
          s"$language $fun at 11"
        )
        Vector(12, 13).map(ProtocolMajor(_)).foreach { protocol =>
          assert(
            Availability.allows(language, protocol, fun)(using PlutusRelease.Plutus1_73),
            s"$language $fun at $protocol"
          )
        }
      }
    }
    // a script that names keepPolicies is admitted at protocol 12 under 1.73.0.0 only
    val script = FlatWriter.script(v110(lam(app(builtin(DefaultFun.KeepPolicies), v(1)))))
    assertEquals(
      LedgerEval.deserialiseScript(V3, pv12, script)(using PlutusRelease.Plutus1_72),
      Left(
        LedgerOutcome.Refused(
          ScriptDecodeError.Flat(
            FlatError.Refused(
              Availability.Refusal.BuiltinNotAvailable(DefaultFun.KeepPolicies, V3, pv12)
            )
          )
        )
      )
    )
    assert(LedgerEval.deserialiseScript(V3, pv12, script)(using PlutusRelease.Plutus1_73).isRight)
  }

  private def bytes(n: Int, size: Int): Bytes =
    Bytes.wrap(Array.tabulate(size)(i => (n >>> (8 * (size - 1 - i))).toByte))

  /** A value of `n` currencies, one token each. */
  private def valueOf(n: Int): Value =
    val token = Value.Key(Bytes.empty).getOrElse(fail("token"))
    val one = Value.Quantity(BigInt(1)).getOrElse(fail("quantity"))
    Value.pack(
      SortedMap.from((0 until n).map { i =>
        Value.Key(bytes(i, 4)).getOrElse(fail("key")) -> SortedMap(token -> one)
      })
    )

  // `keepPolicies` and `dropPolicies` (`PlutusCore/Value.hs:466-508`, plutus 1.73.0.0, #8013;
  // `:466-503` at 1.71.0.0)
  test(
    "the policy filters refuse a list of 257 ids under 1.73.0.0, a value of 8,192 currencies before"
  ) {
    val ids = (0 until 256).map(bytes(_, 4)).toVector
    val small = valueOf(3)
    val large = valueOf(8192)
    val overlong = bytes(0, 33)
    {
      given PlutusRelease = PlutusRelease.Plutus1_73
      assert(Values.keepPolicies(ids, small).isRight)
      assert(Values.dropPolicies(ids, small).isRight)
      assertEquals(
        Values.keepPolicies(ids :+ ids.head, small),
        Left(ValueFailure.TooManyPolicyIds(DefaultFun.KeepPolicies))
      )
      assertEquals(
        Values.dropPolicies(ids :+ overlong, small),
        Left(ValueFailure.TooManyPolicyIds(DefaultFun.DropPolicies))
      )
      assert(Values.keepPolicies(Vector(ids.head), large).isRight, "a value of any size")
      assertEquals(
        ValueFailure.TooManyPolicyIds(DefaultFun.KeepPolicies).lines,
        Vector("keepPolicies: maximum number of policy ids (256) exceeded")
      )
    }
    Vector(PlutusRelease.Plutus1_71, PlutusRelease.Plutus1_72).foreach { release =>
      given PlutusRelease = release
      assert(Values.keepPolicies(ids :+ ids.head :+ overlong, small).isRight, s"$release")
      assertEquals(
        Values.dropPolicies(Vector(ids.head), large),
        Left(ValueFailure.TooManyPolicies(DefaultFun.DropPolicies)),
        s"$release"
      )
    }
  }

  test("the scope mode: 1.71.0.0 never enters constr and case; 1.72.0.0 does from protocol 12") {
    Vector(5, 9, 10, 11, 12, 13, Int.MaxValue).map(ProtocolMajor(_)).foreach { protocol =>
      assertEquals(
        LedgerEval.scopeMode(protocol)(using PlutusRelease.Plutus1_71),
        ScopeCheckMode.NoCaseConstr
      )
    }
    Vector(5, 9, 10, 11).map(ProtocolMajor(_)).foreach { protocol =>
      assertEquals(
        LedgerEval.scopeMode(protocol)(using PlutusRelease.Plutus1_72),
        ScopeCheckMode.NoCaseConstr
      )
    }
    Vector(12, 13, Int.MaxValue).map(ProtocolMajor(_)).foreach { protocol =>
      Vector(PlutusRelease.Plutus1_72, PlutusRelease.Plutus1_73).foreach { release =>
        assertEquals(LedgerEval.scopeMode(protocol)(using release), ScopeCheckMode.Full)
      }
    }
  }

  // `testlib/DeBruijn/Scope.hs:26-46` and `testlib/UntypedPlutusCore/Test/DeBruijn/Bad.hs:145-153`,
  // plutus 1.72.0.0: `freeConstr` and `freeCase` fail `checkScope Full`
  test("the full check refuses a free variable in a constr field and in a case branch") {
    val freeConstr = constr(0, v(42))
    val freeCase = caseOf(unit, v(0))
    assertEquals(Scope.check(ScopeCheckMode.Full, freeConstr), free(42))
    assertEquals(Scope.check(ScopeCheckMode.Full, freeCase), free(0))
    assertEquals(Scope.check(ScopeCheckMode.NoCaseConstr, freeConstr), Right(()))
    assertEquals(Scope.check(ScopeCheckMode.NoCaseConstr, freeCase), Right(()))
  }

  // `Scope.hs:62-69`, plutus 1.72.0.0: `mapM_ (go lvl) ts`; `go lvl t >> mapM_ (go lvl) ts`
  test("the full check: fields and branches in order, the scrutinee first, at the level around") {
    val mode = ScopeCheckMode.Full
    assertEquals(Scope.check(mode, constr(0, v(1), v(2))), free(1))
    assertEquals(Scope.check(mode, lam(constr(0, v(1), v(2)))), free(2))
    assertEquals(Scope.check(mode, lam(lam(constr(0, v(1), v(2))))), Right(()))
    assertEquals(Scope.check(mode, lam(caseOf(v(2), v(3)))), free(2))
    assertEquals(Scope.check(mode, lam(caseOf(v(1), v(3), v(4)))), free(3))
    assertEquals(Scope.check(mode, lam(caseOf(constr(0), unit, v(9)))), free(9))
    assertEquals(Scope.check(mode, lam(caseOf(v(1), lam(v(2)), constr(0, v(5))))), free(5))
    assertEquals(Scope.check(mode, lam(caseOf(v(1), lam(v(2)), constr(0, v(1))))), Right(()))
    // the function before the argument, a constr inside either
    assertEquals(Scope.check(mode, app(constr(0, v(4)), v(3))), free(4))
    // index 0 names no binder, inside a constr too
    assertEquals(Scope.check(mode, lam(constr(0, v(0)))), free(0))
  }

  test("the full check is as deep as the term: constr and case nested 100,000 times") {
    val depth = 100000
    val constrs = nest(depth, v(1))(t => constr(0, unit, t))
    val cases = nest(depth, v(1))(t => caseOf(unit, t))
    SmallStack.run {
      assertEquals(Scope.check(ScopeCheckMode.Full, constrs), free(1))
      assertEquals(Scope.check(ScopeCheckMode.Full, lam(constrs)), Right(()))
      assertEquals(Scope.check(ScopeCheckMode.Full, cases), free(1))
      assertEquals(Scope.check(ScopeCheckMode.Full, lam(cases)), Right(()))
    }
  }

  test(
    "a free variable in a branch never taken: refused before the machine only under 1.72.0.0 " +
      "from protocol 12"
  ) {
    // `\ctx -> case (constr 0 []) [(), x9]`: the machine takes the first branch and never meets x9
    val script = v110(lam(caseOf(constr(0), unit, v(9))))
    def succeeds(result: ScriptResult) = result match
      case ScriptResult.Success(_, _) => ()
      case other                      => fail(s"expected a success, got $other")
    Vector(pv11, pv12).foreach(p =>
      succeeds(restricting(script, p)(using PlutusRelease.Plutus1_71))
    )
    succeeds(restricting(script, pv11)(using PlutusRelease.Plutus1_72))
    assertEquals(
      restricting(script, pv12)(using PlutusRelease.Plutus1_72),
      ScriptResult.Failure(
        EvaluationError.DeBruijn(FreeVariableError.FreeIndex(Word64.fromBits(9))),
        ExBudget.zero,
        Vector.empty
      )
    )
    // a free variable under a constr in a delay never forced: the same
    val delayed = v110(lam(app(lam(unit), delay(constr(0, v(7))))))
    succeeds(restricting(delayed, pv12)(using PlutusRelease.Plutus1_71))
    assertEquals(
      restricting(delayed, pv12)(using PlutusRelease.Plutus1_72),
      ScriptResult.Failure(
        EvaluationError.DeBruijn(FreeVariableError.FreeIndex(Word64.fromBits(7))),
        ExBudget.zero,
        Vector.empty
      )
    )
  }

  test("the decoder's bounds: from protocol 11 under 1.71.0.0, at every protocol under 1.72.0.0") {
    val deep = (1 to 16).foldLeft(DefaultUni.Integer: DefaultUni)((t, _) => DefaultUni.List(t))
    assertEquals(deep.size, 33)
    Vector(5, 9, 10).map(ProtocolMajor(_)).foreach { protocol =>
      assertEquals(
        Availability.maxBounds(protocol)(using PlutusRelease.Plutus1_71),
        Availability.MaxBounds(None, None)
      )
      assertEquals(
        Availability.maxBounds(protocol)(using PlutusRelease.Plutus1_72),
        Availability.MaxBounds(Some(32), Some(1024))
      )
      assertEquals(
        Availability.checkConstrFields(protocol, 1025)(using PlutusRelease.Plutus1_72),
        Left(Availability.Refusal.ConstrTooManyFields(1025, 1024, protocol))
      )
      assertEquals(
        Availability.checkConstantType(protocol, deep)(using PlutusRelease.Plutus1_72),
        Left(Availability.Refusal.ConstantTypeTooLarge(33, 32, protocol))
      )
    }
    Vector(11, 12, 13).map(ProtocolMajor(_)).foreach { protocol =>
      PlutusRelease.values.foreach { release =>
        assertEquals(
          Availability.maxBounds(protocol)(using release),
          Availability.MaxBounds(Some(32), Some(1024))
        )
      }
    }
    // through the ledger's decoder: a constr of 1,025 fields in a V1 script at protocol 10
    val wide = FlatWriter.script(v110(lam(lam(lam(constr(0, Vector.fill(1025)(unit)*))))))
    assert(
      LedgerEval
        .deserialiseScript(PlutusLanguage.V1, pv10, wide)(using PlutusRelease.Plutus1_71)
        .isRight
    )
    assertEquals(
      LedgerEval.deserialiseScript(PlutusLanguage.V1, pv10, wide)(using PlutusRelease.Plutus1_72),
      Left(
        LedgerOutcome.Refused(
          ScriptDecodeError.Flat(
            FlatError.Refused(Availability.Refusal.ConstrTooManyFields(1025, 1024, pv10))
          )
        )
      )
    )
  }

  test(
    "an evaluation context made for another release gives no verdict, before and after admission"
  ) {
    // `\ctx -> ()`, which succeeds under every release with a context of its own
    val script = v110(lam(unit))
    val mismatch = ScriptResult.Unavailable(
      Unavailability.ReleaseMismatch(PlutusRelease.Plutus1_71, PlutusRelease.Plutus1_73)
    )
    val old = context(using PlutusRelease.Plutus1_71)
    assertEquals(
      LedgerEval.evaluateScriptRestricting(
        V3,
        pv12,
        VerboseMode.Quiet,
        old,
        Limit,
        script,
        Vector(one)
      )(using
        PlutusRelease.Plutus1_73
      ),
      mismatch
    )
    assertEquals(
      LedgerEval.evaluateSerialised(
        V3,
        pv12,
        VerboseMode.Quiet,
        old,
        BudgetMode.Restricting(Limit),
        FlatWriter.script(script),
        Vector(one)
      )(using PlutusRelease.Plutus1_73),
      mismatch
    )
    PlutusRelease.values.foreach { release =>
      restricting(script, pv12)(using release) match
        case ScriptResult.Success(_, _) => ()
        case other                      => fail(s"$release: $other")
    }
  }

  // `tagWithParamNames` (`Common/ParamName.hs:96-112`, plutus 1.73.0.0): a missing parameter costs
  // `maxBound`, so batch 7 in a cost model that stops before its parameters cannot be afforded
  test(
    "batch 7 at protocol 12 under 1.73.0.0: run with a full cost model, out of budget with 251 parameters"
  ) {
    given PlutusRelease = PlutusRelease.Plutus1_73
    // `\ctx -> (\_ -> ()) (assetCount v)`: the builtin runs, the script returns ()
    val script = FlatWriter.script(
      v110(
        lam(app(lam(unit), app(builtin(DefaultFun.AssetCount), con(Constant.Value(valueOf(2))))))
      )
    )
    val full = DefaultCostModels.Plutus173.list(V3, SemanticsVariant.G)
    assertEquals(full.size, 369)
    def run(costModel: Vector[Long]): LedgerOutcome =
      val context = LedgerContext.make(V3, costModel)._2.fold(e => fail(e.toString), identity)
      LedgerEval.evaluateSerialised(
        V3,
        pv12,
        VerboseMode.Quiet,
        context,
        BudgetMode.Restricting(Limit),
        script,
        Vector(one)
      )
    run(full) match
      case ScriptResult.Success(_, _) => ()
      case other                      => fail(s"full: $other")
    run(full.take(251)) match
      case ScriptResult.Failure(
            EvaluationError.Cek(CekFailure(CekError.OutOfBudget(_), _)),
            _,
            _
          ) =>
        ()
      case other => fail(s"251 parameters: $other")
  }
