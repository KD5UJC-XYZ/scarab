// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import io.circe.parser
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.VoteScheme
import xyz.kd5ujc.scarab.crypto.pq.{
  PqOpCerts,
  PqCrypto,
  PqKesScheme,
  VrfParamsSeed,
  PqPlutusBuiltins
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** [[GenesisPqCrypto.read]] against the cases of dingo 615343434b `config/cardano/pq.go:66-125`.
  * The seed is the one `pqnet` writes (`internal/test/devnet/pqnet/generate.go:44-45`),
  * "dingo-pq-devnet-lav-params-v1" padded with zeros.
  */
class GenesisPqCryptoSuite extends FunSuite:
  import GenesisPqCrypto.{Error, Key}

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
      .fold(fail("seed"))(
        PqCrypto.Enabled(
          _,
          PqKesScheme.Sum6FnDsa512,
          PqOpCerts.InEveryHeader,
          PqPlutusBuiltins.Closed
        )
      )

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
    // the last but one is dingo 679bebd's `TestPQConfigPlutusBuiltinsRejectsNonBoolean`
    // (`pq_test.go:271-281`), and go 1.27.5's `json.Unmarshal` refuses the last too
    Vector(
      """{"enabled": "yes"}""",
      """{"enabled": false, "vrfParamsSeed": 7}""",
      """{"enabled": false, "opcertReuse": "no"}""",
      s"""{"enabled": true, "vrfParamsSeed": "$seedHex", "plutusBuiltins": "yes"}""",
      """{"enabled": false, "plutusBuiltins": 1}"""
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
    def of(scheme: PqKesScheme) = enabled match
      case on: PqCrypto.Enabled => on.copy(kes = scheme)
      case PqCrypto.Disabled    => fail("the gate is on")
    assertEquals(gate(""), Right(enabled))
    assertEquals(gate("sum6-fn-dsa-512"), Right(enabled))
    assertEquals(
      gate("hashed-compact-sum6-fn-dsa-512"),
      Right(of(PqKesScheme.HashedCompactSum6FnDsa512))
    )
    assertEquals(
      gate("Hashed-Compact-Sum6-FN-DSA-512"),
      Left(ConfigProblem.GenesisPqCrypto(Error.UnknownKes("Hashed-Compact-Sum6-FN-DSA-512")))
    )
  }

  // dingo 8fcc6221c `config/cardano/pq.go:48-57`: the names its switch takes, exactly
  test("kes names the schemes over ML-DSA-44 that Dingo names, in its spelling only") {
    def gate(kes: String): Either[ConfigProblem, PqCrypto] =
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex", "kes": "$kes"}""")
    def scheme(kes: String): Option[PqKesScheme] = gate(kes).toOption.collect {
      case PqCrypto.Enabled(_, scheme, _, _) => scheme
    }
    assertEquals(scheme("sum6-ml-dsa-44"), Some(PqKesScheme.Sum6MlDsa44))
    assertEquals(
      scheme("hashed-compact-sum6-ml-dsa-44"),
      Some(PqKesScheme.HashedCompactSum6MlDsa44)
    )
    Vector(
      "sum6-ml-dsa-65",
      "Sum6-ML-DSA-44",
      "sum6-mldsa-44",
      "hashed-sum6-ml-dsa-44",
      "sum6-ml-dsa-44 "
    ).foreach { kes =>
      assertEquals(gate(kes), Left(ConfigProblem.GenesisPqCrypto(Error.UnknownKes(kes))), kes)
    }
  }

  test("leiosVotes chooses the vote scheme of an enabled object, BLS otherwise") {
    def scheme(pq: String, build: ReferenceBuild = ReferenceBuild.Leios) =
      GenesisPqCrypto.voteScheme(genesis(pq))(using build).left.map(_.problem)
    val enabled = s""""enabled": true, "vrfParamsSeed": "$seedHex""""
    assertEquals(scheme(s"""{$enabled, "leiosVotes": "fn-dsa-512"}"""), Right(VoteScheme.FnDsa512))
    assertEquals(scheme(s"""{$enabled, "leiosVotes": ""}"""), Right(VoteScheme.Bls))
    assertEquals(scheme(s"""{$enabled}"""), Right(VoteScheme.Bls))
    assertEquals(scheme("""{"leiosVotes": "fn-dsa-512"}"""), Right(VoteScheme.Bls))
    assertEquals(scheme("null"), Right(VoteScheme.Bls))
    assertEquals(
      scheme(s"""{$enabled, "leiosVotes": "FN-DSA-512"}"""),
      Left(ConfigProblem.GenesisPqCrypto(Error.UnknownLeiosVotes("FN-DSA-512")))
    )
    assertEquals(
      refusal(s"""{$enabled, "leiosVotes": "fn-dsa-512"}""").map(_ => ()),
      Right(()),
      "the gate of a network of FN-DSA votes"
    )
    assertEquals(
      scheme(s"""{$enabled, "leiosVotes": "fn-dsa-512"}""", ReferenceBuild.Release11_2),
      Right(VoteScheme.Bls),
      "the Haskell builds ignore the object"
    )
  }

  test("opcertReuse is the form of the network's operational certificates") {
    def gate(field: String): Either[ConfigProblem, PqCrypto] =
      refusal(s"""{"enabled": true, "vrfParamsSeed": "$seedHex"$field}""")
    def form(gate: Either[ConfigProblem, PqCrypto]): Option[PqOpCerts] = gate.toOption.collect {
      case PqCrypto.Enabled(_, _, opCerts, _) => opCerts
    }
    assertEquals(form(gate(""", "opcertReuse": true""")), Some(PqOpCerts.Reused))
    assertEquals(form(gate(""", "opcertReuse": false""")), Some(PqOpCerts.InEveryHeader))
    assertEquals(form(gate("")), Some(PqOpCerts.InEveryHeader))
  }

  // dingo 679bebd `TestPQConfigPlutusBuiltinsIsOptIn` (`config/cardano/pq_test.go:236-269`), and
  // the key in another case and `null`, each run through go 1.27.5's `json.Unmarshal` with the
  // struct of `pq.go:28-42`
  test("plutusBuiltins opens the CIP-0206 builtins only on a network whose gate is on") {
    def builtins(text: String): Either[ConfigProblem, PqPlutusBuiltins] =
      refusal(text).map(_.scriptBuiltins)
    val on = s""""enabled": true, "vrfParamsSeed": "$seedHex""""
    assertEquals(builtins(s"{$on}"), Right(PqPlutusBuiltins.Closed))
    assertEquals(builtins(s"""{$on, "plutusBuiltins": false}"""), Right(PqPlutusBuiltins.Closed))
    assertEquals(builtins(s"""{$on, "plutusBuiltins": null}"""), Right(PqPlutusBuiltins.Closed))
    assertEquals(builtins(s"""{$on, "plutusBuiltins": true}"""), Right(PqPlutusBuiltins.Cip0206))
    assertEquals(builtins(s"""{$on, "PLUTUSBUILTINS": true}"""), Right(PqPlutusBuiltins.Cip0206))
    assertEquals(
      refusal("""{"enabled": false, "plutusBuiltins": true}"""),
      Right(PqCrypto.Disabled)
    )
    assertEquals(
      refusal(s"""{$on, "plutusBuiltins": true}"""),
      Right(enabled match
        case on: PqCrypto.Enabled => on.copy(plutusBuiltins = PqPlutusBuiltins.Cip0206)
        case PqCrypto.Disabled    => fail("the gate is on"))
    )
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
