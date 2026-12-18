// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.ndc

import io.circe.Json
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.uplc.cost.ExBudget
import xyz.kd5ujc.scarab.uplc.text.UplcParser

/** The harness of the `uplc-turbo` scenario: the README's epochs and names, the measurement of one
  * program and the report's item. Times are not asserted, only that they are measured.
  */
class UplcTurboMainSuite extends FunSuite:
  import UplcTurboMain.*

  test("the protocol of an epoch is the README's table, at each of its boundaries") {
    val table = Vector(290 -> 8, 506 -> 8, 507 -> 9, 536 -> 9, 537 -> 10, 643 -> 10, 644 -> 11)
    table.foreach((epoch, protocol) => assertEquals(protocolOf(epoch), protocol, s"epoch $epoch"))
  }

  test("the language of a program is the one its name gives") {
    assertEquals(languageOf("00AB-0-CD-v1.flat"), Some(PlutusLanguage.V1))
    assertEquals(languageOf("00AB-1-CD-v3.flat"), Some(PlutusLanguage.V3))
    assertEquals(languageOf("00AB-1-CD-v4.flat"), None)
    assertEquals(languageOf("00AB-1-CD-v2.uplc"), None)
  }

  test("a program is run fifty times and measured with the budget it spent") {
    val backend = OwnBackend
    val language = PlutusLanguage.V2
    val context = defaultCostModel(language, 8)
      .fold(e => fail(e.message), backend.context(language, 8, _))
      .fold(e => fail(e.message), identity)
    val program = UplcParser
      .program("(program 1.0.0 [(lam x [(builtin addInteger) x x]) (con integer 21)])")
      .fold(e => fail(e.toString), identity)
    val prepared = backend.text(context, program).fold(r => fail(r.toString), identity)
    val measured =
      measure(prepared, counterOverhead(), Options.Default.limitFor(8))
        .fold(e => fail(e.message), identity)
    assert(measured.cpuMicros > 0, "a time is measured")
    assert(measured.allocated.forall(_ >= 0), "allocation is never negative")
    assert(measured.spent.cpu.toLong > 0 && measured.spent.memory.toLong > 0, "a budget is spent")
    val json = item(Bench("b-0-c-v2.flat", language, 8, Bytes.empty), measured, Memory.Unreported)
    assertEquals(
      json.asObject.map(_.keys.toVector),
      Some(
        Vector(
          "bench",
          "plutus_version",
          "protocol_version",
          "budget_cpu",
          "budget_mem",
          "cpu_us",
          "mem_bytes"
        )
      )
    )
    assertEquals(json.hcursor.get[String]("protocol_version").toOption, Some("8.0"))
    assert(json.hcursor.downField("mem_bytes").focus.exists(_.isNull), "null when not reported")
  }

  test("a program that fails is not measured") {
    val backend = OwnBackend
    val language = PlutusLanguage.V1
    val context = defaultCostModel(language, 9)
      .fold(e => fail(e.message), backend.context(language, 9, _))
      .fold(e => fail(e.message), identity)
    val program =
      UplcParser.program("(program 1.0.0 (error))").fold(e => fail(e.toString), identity)
    val prepared = backend.text(context, program).fold(r => fail(r.toString), identity)
    assert(measure(prepared, Some(0L), Options.Default.limitFor(9)) match {
      case Left(UplcTurboMain.Unmeasured.NotEvaluated(_)) => true
      case _                                              => false
    })
  }

  test("the README's budget is the restricting limit, and the default of the options") {
    assertEquals(options(Nil), Some(Options(Memory.Allocated, 1, None)))
    List(8, 9, protocolOf(643)).foreach(p =>
      assertEquals(Options.Default.limitFor(p), ExBudget.of(10_000_000_000L, 14_000_000L))
    )
    assertEquals(
      Options.Default.limitFor(protocolOf(644)),
      ExBudget.of(10_000_000_000L, 16_500_000L)
    )
  }

  test("a measurement without allocation readings reports no mem_bytes, never zero") {
    val measured = Measured(ExBudget.of(1L, 1L), 1.0, None)
    val json =
      item(Bench("b-0-c-v2.flat", PlutusLanguage.V2, 8, Bytes.empty), measured, Memory.Allocated)
    assert(json.hcursor.downField("mem_bytes").focus.exists(_.isNull))
  }

  test("a report with another memory limit is marked experimental, in a format the site refuses") {
    val at = java.time.Instant.EPOCH
    val standard = report(Json.obj(), at, Json.obj(), Vector.empty, Options.Default)
    assertEquals(standard.hcursor.get[String]("version").toOption, Some("1"))
    assertEquals(standard.hcursor.downField("experiment").focus, None)
    val other = Options.Default.copy(memoryOverride = Some(14_000_000L))
    List(10, 11).foreach(p =>
      assertEquals(other.limitFor(p), ExBudget.of(10_000_000_000L, 14_000_000L))
    )
    val experimental = report(Json.obj(), at, Json.obj(), Vector.empty, other)
    assertEquals(experimental.hcursor.get[String]("version").toOption, Some("experimental"))
    assertEquals(
      experimental.hcursor.downField("experiment").get[Long]("memory_limit").toOption,
      Some(14_000_000L)
    )
  }

  test("the options are read in any order, and anything else refuses the command line") {
    assertEquals(
      options(List("--memory-limit", "14000000", "--memory", "null", "--warm-up", "0")),
      Some(Options(Memory.Unreported, 0, Some(14_000_000L), BackendChoice.Scarab))
    )
    assertEquals(
      options(List("--backend", "scalus", "--warm-up", "2")),
      Some(Options(Memory.Allocated, 2, None, BackendChoice.Scalus))
    )
    assertEquals(options(List("--backend", "unknown")), None)
    assertEquals(options(List("--warm-up", "-1")), None)
    assertEquals(options(List("--memory", "rss")), None)
    assertEquals(options(List("--memory-limit")), None)
  }

  test("ScalusNdcBackend measures fifty runs with exact budget parity and lazy result thunk") {
    val language = PlutusLanguage.V2
    val model = defaultCostModel(language, 8).fold(e => fail(e.message), identity)
    val ownCtx = OwnBackend.context(language, 8, model).fold(e => fail(e.message), identity)
    val scalusCtx =
      ScalusNdcBackend.context(language, 8, model).fold(e => fail(e.message), identity)
    val text = "(program 1.0.0 [(lam x [(builtin addInteger) x x]) (con integer 21)])"
    val ownPrepared = OwnBackend.source(ownCtx, text)._2.fold(r => fail(r.toString), identity)
    val scalusPrepared =
      ScalusNdcBackend.source(scalusCtx, text)._2.fold(r => fail(r.toString), identity)
    val limit = Options.Default.limitFor(8)
    val ownMeasured =
      measure(ownPrepared, counterOverhead(), limit).fold(e => fail(e.message), identity)
    val scalusMeasured =
      measure(scalusPrepared, counterOverhead(), limit).fold(e => fail(e.message), identity)
    assertEquals(scalusMeasured.spent, ownMeasured.spent)
    assert(scalusMeasured.cpuMicros > 0, "a time is measured")
    assert(scalusMeasured.allocated.forall(_ >= 0), "allocation is never negative")

    // Verify measure never invokes Run.Evaluated's lazy result thunk inside the timed loop
    var thunkCalls = 0
    val countingPrepared = Prepared(
      ownPrepared.version,
      l =>
        ownPrepared.evaluate(l) match
          case Run.Evaluated(spent, res) =>
            Run.Evaluated(
              spent,
              () => {
                thunkCalls += 1
                res()
              }
            )
          case other => other
    )
    val _ = measure(countingPrepared, counterOverhead(), limit).fold(e => fail(e.message), identity)
    assertEquals(thunkCalls, 0, "result conversion thunk must not execute inside timed measure")
  }
