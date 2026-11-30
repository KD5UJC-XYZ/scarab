// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.time.Instant
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

class ConfigProblemSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Release11_1

  test("genesis syntax preserves the JSON parser failure") {
    Genesis.shelley("{") match
      case Left(ConfigError(ConfigProblem.JsonSyntax("shelley genesis", cause))) =>
        assert(cause.underlying != null)
      case other => fail(s"unexpected $other")
  }

  test("genesis credential decoding retains the hex cause") {
    val decoded = Bytes.fromHex("zz").left.map(e => ConfigError(ConfigProblem.Hex(e)))
    assertEquals(GenesisState.hex28("zz").map(_ => ()), decoded.map(_ => ()))
  }

  test("unknown credential and DRep presentations are distinct cases") {
    assertEquals(
      GenesisState.credential("invalid"),
      Left(ConfigError(ConfigProblem.Credential("invalid")))
    )
    assertEquals(GenesisState.drep("invalid"), Left(ConfigError(ConfigProblem.DRep("invalid"))))
  }

  test("invalid epoch geometry retains the field and value") {
    assertEquals(
      EpochGeometry
        .checked(Instant.EPOCH, 0, TestGeometry.slots(100), TestGeometry.k(1), TestGeometry.f("1")),
      Left(ConfigError(ConfigProblem.NonPositive("slot length", BigDecimal(0))))
    )
    assertEquals(
      EpochGeometry.checked(
        Instant.EPOCH,
        1000,
        TestGeometry.slots(0),
        TestGeometry.k(1),
        TestGeometry.f("1")
      ),
      Left(ConfigError(ConfigProblem.NonPositive("epoch length", BigDecimal(0))))
    )
    // an epoch no longer than 4k/f is accepted, as the reference node accepts it (#474)
    assertEquals(
      EpochGeometry
        .checked(Instant.EPOCH, 1000, TestGeometry.slots(4), TestGeometry.k(1), TestGeometry.f("1"))
        .map(_.epochSize),
      Right(BigInt(4))
    )
  }
