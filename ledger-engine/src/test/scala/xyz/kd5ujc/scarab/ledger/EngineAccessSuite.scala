// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite

/** What a program outside the engine's package cannot write: a context with a backend of its own,
  * and a session that [[engine.Session.at]] did not make. Each would let a verdict be of a Plutus
  * release, or of parameters, that are not the state's.
  */
class EngineAccessSuite extends FunSuite:
  test("a context takes no backend, and keeps none for other globals") {
    val built = compileErrors(
      """new engine.LedgerContext(engine.EngineKit.context.globals, engine.EngineKit.history, Verdicts.Direct,
         xyz.kd5ujc.scarab.plutus.PlutusBackend.default)"""
    )
    assert(built.contains("cannot be accessed"), built)
    val copied =
      compileErrors("engine.EngineKit.context.copy(globals = engine.EngineKit.leios.globals)")
    assert(copied.contains("copy is not a member"), copied)
    val read = compileErrors("engine.EngineKit.context.backend")
    assert(read.contains("cannot be accessed"), read)
  }

  test("a session is made by Session.at alone") {
    val made = compileErrors("(p: Nothing) => new engine.Session(p)")
    assert(made.contains("cannot be accessed"), made)
    val point = compileErrors("(s: engine.Session) => s.point")
    assert(point.contains("cannot be accessed"), point)
    assertEquals(compileErrors("(s: engine.Session) => s.slot"), "")
  }
