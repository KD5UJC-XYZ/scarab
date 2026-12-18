// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import io.circe.parser
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqOpCerts, PqCrypto, PqKesScheme, VrfParamsSeed}

/** [[GenesisPqCrypto.read]] against the cases of dingo 91dbdeae33 `config/cardano/pq.go:66-125`.
  * The seed is the one `pqnet` writes (`internal/test/devnet/pqnet/generate.go:44-45`),
  * "dingo-pq-devnet-lav-params-v1" padded with zeros.
  */
class GenesisPqCryptoSuite extends FunSuite:
  import GenesisPqCrypto.{Error, Key, Setting}

  private val seedHex = "64696e676f2d70712d6465766e65742d6c61762d706172616d732d7631000000"

  private def genesis(pqCrypto: String): Json =
    parser
      .parse(s"""{"networkMagic": 42, "pqCrypto": $pqCrypto}""")
      .fold(e => fail(e.message), identity)

  private def refusal(pqCrypto: String): Either[ConfigProblem, PqCrypto] =
    GenesisPqCrypto.read(genesis(pqCrypto)).left.map(_.problem)

  private val enabled: PqCrypto =
    Bytes
      .fromHex(seedHex)
      .toOption
      .flatMap(VrfParamsSeed.fromBytes)
      .fold(fail("seed"))(PqCrypto.Enabled(_, PqKesScheme.Sum6FnDsa512, PqOpCerts.InEveryHeader))

  test("no object, a null one and one not enabled are no gate") {
    assertEquals(GenesisPqCrypto.read(Json.obj()), Right(PqCrypto.Disabled))
    assertEquals(refusal("null"), Right(PqCrypto.Disabled))
    assertEquals(refusal("{}"), Right(PqCrypto.Disabled))
    assertEquals(
      refusal(s"""{"enabled": false, "vrfParamsSeed": "$seedHex"}"""),
      Right(PqCrypto.Disabled)
    )
    // the other fields of a gate that is off are not looked at
    assertEquals(
      refusal("""{"enabled": false, "vrfParamsSeed": "zz", "kes": "x", "opcertReuse": true}"""),
      Right(PqCrypto.Disabled)
    )
  }

  test("the gate pqnet writes, and its defaults written out") {
    assertEquals(refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex"}"""), Right(enabled))
    assertEquals(
      refusal(
        s"""{"enabled": true, "vrfParamsSeed": "${seedHex.toUpperCase}", "kes": "sum6-fn-dsa-512",
           |"leiosVotes": "", "opcertReuse": false}""".stripMargin
      ),
      Right(enabled)
    )
  }

  test("a seed that is not the hex of 32 bytes is refused") {
    Vector("", "00", seedHex.drop(2), seedHex + "00", "zz" + seedHex.drop(2)).foreach { seed =>
      assertEquals(
        refusal(s"""{"enabled": true, "vrfParamsSeed": "$seed"}"""),
        Left(ConfigProblem.GenesisPqCrypto(Error.VrfParamsSeed(seed))),
        seed
      )
    }
  }

  test("a field of another JSON type is refused, the gate on or off") {
    Vector(
      """{"enabled": "yes"}""",
      """{"enabled": false, "vrfParamsSeed": 7}""",
      """{"enabled": false, "opcertReuse": "no"}"""
    ).foreach { text =>
      refusal(text) match
        case Left(_: ConfigProblem.JsonField) => ()
        case other                            => fail(s"$text: $other")
    }
  }

  test("names Dingo does not know are refused as unknown") {
    assertEquals(
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex", "kes": "sum7"}"""),
      Left(ConfigProblem.GenesisPqCrypto(Error.UnknownKes("sum7")))
    )
    assertEquals(
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex", "leiosVotes": "bls"}"""),
      Left(ConfigProblem.GenesisPqCrypto(Error.UnknownLeiosVotes("bls")))
    )
  }

  test("kes names the scheme of the gate, Sum6KES over FN-DSA-512 where it is empty") {
    def gate(kes: String): Either[ConfigProblem, PqCrypto] =
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex", "kes": "$kes"}""")
    val compact = enabled match
      case on: PqCrypto.Enabled => on.copy(kes = PqKesScheme.HashedCompactSum6FnDsa512)
      case PqCrypto.Disabled    => fail("the gate is on")
    assertEquals(gate(""), Right(enabled))
    assertEquals(gate("sum6-fn-dsa-512"), Right(enabled))
    assertEquals(gate("hashed-compact-sum6-fn-dsa-512"), Right(compact))
    assertEquals(
      gate("Hashed-Compact-Sum6-FN-DSA-512"),
      Left(ConfigProblem.GenesisPqCrypto(Error.UnknownKes("Hashed-Compact-Sum6-FN-DSA-512")))
    )
  }

  test("the settings of Dingo's that this node does not follow are refused as unsupported") {
    def gate(field: String): Either[ConfigProblem, PqCrypto] =
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex", $field}""")
    assertEquals(
      gate(""""leiosVotes": "fn-dsa-512""""),
      Left(ConfigProblem.GenesisPqCrypto(Error.Unsupported(Setting.FnDsaLeiosVotes)))
    )
  }

  test("opcertReuse is the form of the network's operational certificates") {
    def gate(field: String): Either[ConfigProblem, PqCrypto] =
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex"$field}""")
    def form(gate: Either[ConfigProblem, PqCrypto]): Option[PqOpCerts] = gate.toOption.collect {
      case PqCrypto.Enabled(_, _, opCerts) => opCerts
    }
    assertEquals(form(gate(""", "opcertReuse": true""")), Some(PqOpCerts.Reused))
    assertEquals(form(gate(""", "opcertReuse": false""")), Some(PqOpCerts.InEveryHeader))
    assertEquals(form(gate("")), Some(PqOpCerts.InEveryHeader))
  }

  private def whole(text: String): Either[ConfigProblem, PqCrypto] =
    GenesisPqCrypto
      .read(parser.parse(text).fold(e => fail(e.message), identity))
      .left
      .map(_.problem)

  // Each case below was run through go 1.27.4's `json.Unmarshal` with the struct of `pq.go:28-37`.
  test("a key in another case is the key, as Go's encoding/json finds it") {
    assertEquals(refusal(s"""{"Enabled": true, "VRFPARAMSSEED": "$seedHex"}"""), Right(enabled))
    assertEquals(
      whole(s"""{"PQCRYPTO": {"enabled": true, "vrfParamsSeed": "$seedHex"}}"""),
      Right(enabled)
    )
    assertEquals(
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex", "\u212ae\u017f": "nothing"}"""),
      Left(ConfigProblem.GenesisPqCrypto(Error.UnknownKes("nothing")))
    )
    assertEquals(
      whole("""{"PqCrypto": "on"}""").left.map {
        case ConfigProblem.JsonField(_, name, _) => name
        case other                               => fail(s"$other")
      },
      Left("pqCrypto")
    )
  }

  test("a name spelled more than once in an object is refused, whatever the values") {
    assertEquals(
      refusal(s"""{"enabled": true, "ENABLED": false, "vrfParamsSeed": "$seedHex"}"""),
      Left(
        ConfigProblem.GenesisPqCrypto(Error.RepeatedKey(Key.Enabled, Vector("enabled", "ENABLED")))
      )
    )
    assertEquals(
      whole(s"""{"pqCrypto": {"enabled": true, "vrfParamsSeed": "$seedHex"}, "PqCrypto": null}"""),
      Left(
        ConfigProblem.GenesisPqCrypto(
          Error.RepeatedKey(Key.PqCrypto, Vector("pqCrypto", "PqCrypto"))
        )
      )
    )
    assertEquals(
      refusal("""{"kes": "", "Kes": ""}"""),
      Left(ConfigProblem.GenesisPqCrypto(Error.RepeatedKey(Key.Kes, Vector("kes", "Kes"))))
    )
  }
