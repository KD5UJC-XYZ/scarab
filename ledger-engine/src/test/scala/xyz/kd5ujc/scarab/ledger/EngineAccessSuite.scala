// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import scala.compiletime.testing.typeChecks

/** What a program outside the engine's package cannot write: a context with a backend of its own,
  * and a session that [[engine.Session.at]] did not make. Each would let a verdict be of a Plutus
  * release, or of parameters, that are not the state's. The calls that do compile stand beside
  * them, so that a name that is gone does not pass for one that is refused.
  */
class EngineAccessSuite extends FunSuite:

  test("a context takes no backend, shows none, and keeps none for other globals") {
    assert(typeChecks("(c: engine.LedgerContext) => engine.LedgerContext.of(c.globals, c.history)"))
    assert(!typeChecks("""(c: engine.LedgerContext, b: xyz.kd5ujc.scarab.plutus.PlutusBackend) =>
      new engine.LedgerContext(c.globals, c.history, c.verdicts, b)"""))
    assert(!typeChecks("""(c: engine.LedgerContext, b: xyz.kd5ujc.scarab.plutus.PlutusBackend) =>
      engine.LedgerContext(c.globals, c.history, c.verdicts, b)"""))
    assert(typeChecks("(c: engine.LedgerContext) => c.verdicts"))
    assert(!typeChecks("(c: engine.LedgerContext) => c.backend"))
    assert(!typeChecks("(c: engine.LedgerContext) => c.copy(globals = c.globals)"))
    assert(typeChecks("summon[scala.deriving.Mirror.Of[Horizon.Edge]]"))
    assert(!typeChecks("summon[scala.deriving.Mirror.Of[engine.LedgerContext]]"))
  }

  test("a session is made by Session.at alone, and does not show its parts") {
    assert(typeChecks("(s: engine.Session) => s.slot"))
    assert(!typeChecks("(s: engine.Session) => s.point"))
    assert(!typeChecks("(p: Nothing) => new engine.Session(p)"))
    assert(!typeChecks("(p: Nothing) => engine.Session(p)"))
  }

  test("Byron's context and session are made by their checks alone") {
    assert(typeChecks("(c: byron.ByronLedger.Config) => engine.ByronContext.of(c)"))
    assert(!typeChecks("(c: byron.ByronLedger.Config) => new engine.ByronContext(c)"))
    assert(typeChecks("""(s: engine.ByronSession) =>
      engine.ByronSession.at(s.state, s.slot, s.context)"""))
    assert(!typeChecks("""(s: engine.ByronSession) =>
      new engine.ByronSession(s.state, s.slot, s.context)"""))
    assert(!typeChecks("""(s: engine.ByronSession) =>
      engine.ByronSession(s.state, s.slot, s.context)"""))
    assert(!typeChecks("(s: engine.ByronSession) => s.after(s.state)"))
  }
