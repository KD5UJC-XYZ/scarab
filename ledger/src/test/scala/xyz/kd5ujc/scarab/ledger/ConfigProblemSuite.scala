// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.time.Instant
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes

class ConfigProblemSuite extends FunSuite:

  test("a file aeson refuses keeps the typed refusal, shown with aeson's message") {
    val problem = ConfigProblem.AesonSyntax(
      "shelley-genesis.json",
      json.NativeJson.DecodeError.Syntax(
        json.NativeJson.Error.EndOfInput(json.NativeJson.Expected.KeyOrObjectEnd)
      )
    )
    assertEquals(
      json.AesonFile
        .read(Bytes.fromArray("{".getBytes("UTF-8")))
        .map(_.json)
        .left
        .map(e => ConfigProblem.AesonSyntax("shelley-genesis.json", e)),
      Left(problem)
    )
    assertEquals(
      ConfigError(problem).message,
      "config: shelley-genesis.json is not JSON: Unexpected end-of-input, expecting record key literal or }"
    )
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

  test("a topology port refusal shows the refused number's first characters, however long it is") {
    val written = "65536." + "0" * 100
    val port = io.circe.JsonNumber.fromDecimalStringUnsafe(written)
    val message = ConfigProblem.TopologyPort(io.circe.Json.fromJsonNumber(port)).message
    assertEquals(message, s"TopologyPort(${written.take(json.JsonPreview.Limit)})")
  }
