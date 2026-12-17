// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Cbor, Value}
import xyz.kd5ujc.scarab.ledger.GenesisState
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** `GetGenesisConfig` on the public networks' Shelley genesis files. `cardano-cli query tip` asks
  * for it (it reads the genesis parameters from the node), so a genesis that cannot be encoded
  * breaks the command on that network.
  */
class GenesisConfigSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Release11_1

  private def genesis(network: String) =
    val text = Files.readString(Path.of("fixtures", network, "genesis", "shelley-genesis.json"))
    parser.parse(text).fold(e => fail(e.message), identity)

  List("preview", "preprod", "mainnet").foreach { network =>
    test(s"the $network Shelley genesis encodes") {
      val encoded = GenesisConfig.encode(genesis(network))
      assert(encoded.isRight, encoded.toString)
    }
  }

  test("networkId Mainnet is written as 1, and any other name as 0") {
    def networkId(name: String): Value =
      val encoded = GenesisConfig
        .encode(genesis("preview").deepMerge(Json.obj("networkId" -> Json.fromString(name))))
        .fold(e => fail(e.message), identity)
      Cbor.decode(encoded).fold(e => fail(e.message), identity).value match
        case Value.Arr(fields) => fields(2).value
        case other             => fail(s"not an array: $other")
    assertEquals(networkId("Mainnet"), Value.UInt(BigInt(1)))
    assertEquals(networkId("Testnet"), Value.UInt(BigInt(0)))
    assertEquals(networkId("Other"), Value.UInt(BigInt(0)))
  }

  test("a missing field is a typed failure carrying its JSON field") {
    val missing = genesis("preview").mapObject(_.remove("networkMagic"))
    assert(GenesisConfig.encode(missing).left.exists {
      case GenesisConfig.Error.InvalidField("networkMagic", _) => true
      case _                                                   => false
    })
  }

  test("invalid decimal, system-start and nonce values have distinct typed errors") {
    val valid = genesis("preview")
    val decimal = valid.deepMerge(Json.obj("activeSlotsCoeff" -> Json.fromString("not a ratio")))
    assertEquals(
      GenesisConfig.encode(decimal),
      Left(
        GenesisConfig.Error.InvalidActiveSlotsCoeff(
          xyz.kd5ujc.scarab.ledger.json.NumberError.TypeMismatch(
            xyz.kd5ujc.scarab.ledger.json.JsonKind.String
          )
        )
      )
    )
    val start = valid.deepMerge(Json.obj("systemStart" -> Json.fromString("not a time")))
    assert(GenesisConfig.encode(start).left.exists {
      case GenesisConfig.Error.InvalidSystemStart(value, cause) =>
        value == "not a time" && cause.isInstanceOf[java.time.format.DateTimeParseException]
      case _ => false
    })
    val nonce = valid.deepMerge(
      Json.obj(
        "protocolParams" -> Json.obj(
          "extraEntropy" -> Json.obj(
            "tag" -> Json.fromString("Nonce"),
            "contents" -> Json.fromString("gg")
          )
        )
      )
    )
    assert(GenesisConfig.encode(nonce).left.exists {
      case GenesisConfig.Error.InvalidHex("contents", _) => true
      case _                                             => false
    })
  }

  test("malformed genesis-delegate keys have a typed hexadecimal failure") {
    val valid = genesis("preview")
    val delegate =
      Json.obj("delegate" -> Json.fromString("00" * 28), "vrf" -> Json.fromString("00" * 32))
    val invalid = valid.mapObject(_.add("genDelegs", Json.obj("gg" -> delegate)))
    assert(GenesisConfig.encode(invalid).left.exists {
      case GenesisConfig.Error.InvalidHex("genesis key", _) => true
      case _                                                => false
    })
  }

  test("of two spellings of one genesis key, the one the ledger keeps is encoded") {
    val valid = genesis("preview")
    def pair(delegate: String) =
      Json.obj("delegate" -> Json.fromString(delegate * 28), "vrf" -> Json.fromString("00" * 32))
    val key = "ab" * 28
    // "AB.." sorts before "ab.." in aeson's Text order, so its pair is kept
    val both =
      valid.mapObject(
        _.add("genDelegs", Json.obj(key.toUpperCase -> pair("11"), key -> pair("22")))
      )
    val first = valid.mapObject(_.add("genDelegs", Json.obj(key -> pair("11"))))
    assertEquals(GenesisConfig.encode(both), GenesisConfig.encode(first))
    assertEquals(GenesisState.genDelegs(both), GenesisState.genDelegs(first))
  }

  test("the active slot coefficient is read as the reference's PositiveUnitInterval") {
    val valid = genesis("preview")
    def coefficient(value: Json) =
      GenesisConfig.encode(valid.deepMerge(Json.obj("activeSlotsCoeff" -> value)))
    val ratio = Json.obj("numerator" -> Json.fromInt(2), "denominator" -> Json.fromInt(40))
    // the object form is reduced, so it encodes as the decimal 0.05 does
    assertEquals(coefficient(ratio), GenesisConfig.encode(valid))
    assert(coefficient(Json.fromBigDecimal(BigDecimal("1e-20"))) match {
      case Left(
            GenesisConfig.Error
              .InvalidActiveSlotsCoeff(xyz.kd5ujc.scarab.ledger.json.NumberError.TooPrecise(_))
          ) =>
        true
      case _ => false
    })
  }
