// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import java.util.concurrent.{CountDownLatch, ExecutionException, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import munit.CatsEffectSuite

/** The catalogue [[BuiltinBudget]] measures: every builtin is in it, and a program of each succeeds
  * within a transaction's limits. Times are not asserted.
  */
class BuiltinBudgetSuite extends CatsEffectSuite:
  test("every builtin a mainnet script may name has a shape, and no two shapes share a name") {
    assertEquals(BuiltinBudgetShapes.missing, Set.empty[DefaultFun])
    val names = BuiltinBudgetShapes.all.map(_.name)
    assertEquals(names.diff(names.distinct), Vector.empty[String])
  }

  test("a program of each builtin fits a transaction and succeeds, its results dropped or held") {
    // `policy` fails for a program that is not a success or is over a transaction's size
    BuiltinBudgetShapes.all.groupBy(_.function).values.flatMap(_.headOption).foreach { shape =>
      BuiltinBudgetShapes.Results.values.foreach { results =>
        val (language, script) = BuiltinBudget.policy(shape.name, results)
        assertEquals(language, shape.language)
        assert(script.size <= 16384, s"${shape.name} $results")
      }
    }
  }

  test("every integer operand has exactly the words its shape names") {
    // the same operands serve several builtins, in both languages
    val sized = BuiltinBudgetShapes.all.flatMap(_.sized).distinctBy(_._2)
    assert(sized.size > 100, sized.size)
    val wrong = sized.collect {
      case (operand, program) if !BuiltinBudget.succeeds(PlutusLanguage.V3, program) => operand
    }
    assertEquals(wrong, Vector.empty[String])
  }

  private case object Broken extends RuntimeException("a program that fails")

  test("a program that fails while its heap is sampled fails the measurement") {
    // the first two runs, before the sampling, succeed; the heap is not read, whichever collector
    // the tests run with
    val runs = AtomicInteger()
    val third = CountDownLatch(1)
    def program(): Unit = if runs.incrementAndGet > 2 then
      third.countDown()
      throw Broken
    // three readings come before the sampling; the first in it waits for the run that fails
    val readings = AtomicInteger()
    def inUse(): Long =
      if readings.incrementAndGet > 3 then assert(third.await(30, TimeUnit.SECONDS), "no third run")
      0L
    BuiltinBudget
      .held(Vector(() => program()), () => inUse())
      .attempt
      .map {
        case Left(failure: ExecutionException) => assertEquals(root(failure), Broken)
        case other                             => fail(s"$other")
      }
  }

  private def root(e: Throwable): Throwable = Option(e.getCause).fold(e)(root)

  test("the modes are read from the command line, anything else is none") {
    import BuiltinBudget.Mode
    assertEquals(BuiltinBudget.mode(List("budget", "1", "3")), Some(Mode.Budget(1, 3, Nil)))
    assertEquals(BuiltinBudget.mode(List("heap", "x")), Some(Mode.Heap(List("x"))))
    assertEquals(BuiltinBudget.mode(List("export")), Some(Mode.Export(Nil)))
    assertEquals(BuiltinBudget.mode(List("budget", "1", "0")), None)
    assertEquals(BuiltinBudget.mode(List("5", "addInteger")), None)
  }
