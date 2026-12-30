// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import munit.FunSuite
import scala.compiletime.testing.typeChecks

/** What a program outside the engine's package can and cannot write. */
class ConsensusEngineAccessSuite extends FunSuite:

  test("a context is made by ConsensusContext.of alone, and not changed") {
    assert(
      typeChecks(
        "(c: engine.ConsensusContext) => engine.ConsensusContext.of(c.globals, c.geometry, c.forks, 5)"
      )
    )
    assert(
      !typeChecks(
        "(c: engine.ConsensusContext) => new engine.ConsensusContext(c.globals, c.geometry, c.forks, 5, c.checkpoints, c.verdicts, ???)"
      )
    )
    assert(!typeChecks("(c: engine.ConsensusContext) => c.copy(rollbackLimit = 5)"))
    assert(!typeChecks("(c: engine.ConsensusContext) => c.rules(None)"))
    assert(!typeChecks("summon[scala.deriving.Mirror.Of[engine.ConsensusContext]]"))
  }

  test("only extend adds a header, and neither chain shows its parts") {
    assert(typeChecks("(c: engine.Candidate) => c.blocks"))
    assert(!typeChecks("(c: engine.Candidate) => c.chain"))
    assert(!typeChecks("(c: engine.Candidate) => new engine.Candidate(c.context, ???)"))
    assert(typeChecks("(s: engine.Selection) => s.blocks"))
    assert(!typeChecks("(s: engine.Selection) => s.chain"))
    assert(!typeChecks("(s: engine.Selection) => new engine.Selection(s.context, ???)"))
  }

  test("a header is given as its bytes and its era, not decoded") {
    assert(
      typeChecks(
        "(b: xyz.kd5ujc.scarab.codec.Bytes) => engine.EncodedHeader(xyz.kd5ujc.scarab.protocol.Era.Conway, b)"
      )
    )
    assert(!typeChecks("(h: xyz.kd5ujc.scarab.ledger.Header) => engine.EncodedHeader(h.era, h)"))
  }
