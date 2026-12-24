// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.{BlsKey, PoolParamsBlsKey}
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** The genesis forms of Dingo's post-quantum prototype that the Leios build reads on this branch:
  * the pool's `leiosKey` in base64 (gouroboros 21e6ecb575 `ledger/common/certs.go:640-644`),
  * cost-model lists longer than the initial count (`ledger/alonzo/pparams.go:252-293`) and, on a
  * network whose Shelley genesis enables the post-quantum gate, the PlutusV2 model of the Alonzo
  * genesis's top-level `costModels` ([[GenesisCostModels.dingoPlutusV2]], a Deviation). The key is
  * a devnet pool's public voting key, written by dingo 615343434b's `pqnet` generator.
  */
class DingoGenesisFormsSuite extends FunSuite:
  private val publicKeyBase64 =
    "CTgCdbvI5dzqfcTdfgVQ/yrEgJBTlu2lUGJlD40lHJbrSAZzk3zG2dakSqpWymbcEikVyCSghX4u5BSj3Msjrmka5UMpeBMVoMdd8cBNbXpQoDD8hm8J1RYCDvgjJK+uCPI5ujKbOWf+SNcYo2z+X2Kn5C4L8cHtcUFQoWa/vWvPaztYuXW57epW1T8joOhJCyHaeVWWnmEBDHoavBpvATaWHR47ILGnMmrHOP71xyFHnf2Ui1L98kVeRIE+z9iS"
  private val proofBase64 =
    "EpI1/zdRhZVh6NQUVW+kpK/WCaGTfRFSjKup08Pz4eJs3j18vzIghI3aTKJ0wzHGFk/vVO8fjBF0D4NwL32V3Ncj3/FTkKWMyy00JqzO+pMcWD61lTjutBR9erAhvjF3"
  private val publicKeyHex =
    "09380275bbc8e5dcea7dc4dd7e0550ff2ac480905396eda55062650f8d251c96eb480673937cc6d9d6a44aaa56ca66dc122915c824a0857e2ee414a3dccb23ae691ae54329781315a0c75df1c04d6d7a50a030fc866f09d516020ef82324afae08f239ba329b3967fe48d718a36cfe5f62a7e42e0bf1c1ed714150a166bfbd6bcf6b3b58b975b9edea56d53f23a0e8490b21da7955969e61010c7a1abc1a6f0136961d1e3b20b1a7326ac738fef5c721479dfd948b52fdf2455e44813ecfd892"
  private val proofHex =
    "129235ff3751859561e8d414556fa4a4afd609a1937d11528caba9d3c3f3e1e26cde3d7cbf3220848dda4ca274c331c6164fef54ef1f8c11740f83702f7d95dcd723dff15390a58ccb2d3426accefa931c583eb59538eeb4147d7ab021be3177"

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def dingo(key: String, proof: String): Json =
    Json.obj("publicKey" -> Json.fromString(key), "possessionProof" -> Json.fromString(proof))

  private def haskell(key: String, proof: String): Json =
    Json.obj("blsPubKey" -> Json.fromString(key), "blsPossessionProof" -> Json.fromString(proof))

  private val expected = BlsKey(hex(publicKeyHex), hex(proofHex))

  private def read(pool: Json): Either[ConfigError, PoolParamsBlsKey] =
    GenesisPoolFields.blsKey(StateLayout.Leios, pool)

  test("leiosKey in base64 is the pool's voting key when blsKey is absent") {
    val pool = Json.obj("leiosKey" -> dingo(publicKeyBase64, proofBase64))
    assertEquals(read(pool), Right(PoolParamsBlsKey.Leios(Some(expected))))
  }

  test("leiosKey is read when blsKey is null") {
    val pool = Json.obj("blsKey" -> Json.Null, "leiosKey" -> dingo(publicKeyBase64, proofBase64))
    assertEquals(read(pool), Right(PoolParamsBlsKey.Leios(Some(expected))))
  }

  test("blsKey is read before leiosKey, which is then not looked at") {
    val pool = Json.obj(
      "blsKey" -> haskell(publicKeyHex, proofHex),
      "leiosKey" -> Json.fromString("not an object")
    )
    assertEquals(read(pool), Right(PoolParamsBlsKey.Leios(Some(expected))))
  }

  test("neither key, or a null leiosKey, is no voting key") {
    assertEquals(read(Json.obj()), Right(PoolParamsBlsKey.Leios(None)))
    assertEquals(read(Json.obj("leiosKey" -> Json.Null)), Right(PoolParamsBlsKey.Leios(None)))
  }

  test("the 11.1 layout ignores leiosKey") {
    val pool = Json.obj("leiosKey" -> Json.fromString("not an object"))
    assertEquals(
      GenesisPoolFields.blsKey(StateLayout.Node11_1, pool),
      Right(PoolParamsBlsKey.Node11_1)
    )
  }

  test("leiosKey text that is not base64 is refused with its field") {
    val unpadded = publicKeyBase64.dropRight(1)
    val pool = Json.obj("leiosKey" -> dingo(unpadded, proofBase64))
    assertEquals(
      read(pool).left.map(_.problem),
      Left(ConfigProblem.GenesisPool(GenesisPoolFields.Error.Base64Text("publicKey", unpadded)))
    )
  }

  test("leiosKey bytes of another size are refused as a voting key") {
    val pool = Json.obj("leiosKey" -> dingo(proofBase64, proofBase64))
    read(pool).left.map(_.problem) match
      case Left(ConfigProblem.GenesisPool(GenesisPoolFields.Error.BlsKey(field, _))) =>
        assertEquals(field, "publicKey")
      case other => fail(s"expected a refusal of publicKey, got $other")
  }

  private def list(n: Int): Json = Json.fromValues(Vector.tabulate(n)(i => Json.fromInt(i)))

  private def alonzo(v1: Int): Json = Json.obj("costModels" -> Json.obj("PlutusV1" -> list(v1)))

  private def conway(v3: Int): Json = Json.obj("plutusV3CostModel" -> list(v3))

  test("the Leios build takes a longer cost-model list whole") {
    given ReferenceBuild = ReferenceBuild.Leios
    assertEquals(
      GenesisCostModels.alonzo(alonzo(332)).map(_.plutusV1),
      Right(Vector.tabulate(332)(_.toLong))
    )
    assertEquals(
      GenesisCostModels.conwayPlutusV3(conway(350)),
      Right(Vector.tabulate(350)(_.toLong))
    )
  }

  test("the Leios build still refuses a shorter cost-model list") {
    given ReferenceBuild = ReferenceBuild.Leios
    assertEquals(
      GenesisCostModels.alonzo(alonzo(165)).map(_.plutusV1),
      Left(CostModelProblem.ParameterCount(CostModelLanguage.PlutusV1, 165, 166))
    )
    assertEquals(
      GenesisCostModels.conwayPlutusV3(conway(250)),
      Left(CostModelProblem.ParameterCount(CostModelLanguage.PlutusV3, 250, 251))
    )
  }

  test("the 11.1 and 11.2 builds refuse a longer cost-model list") {
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      given ReferenceBuild = build
      assertEquals(
        GenesisCostModels.alonzo(alonzo(332)).map(_.plutusV1),
        Left(CostModelProblem.ParameterCount(CostModelLanguage.PlutusV1, 332, 166))
      )
      assertEquals(
        GenesisCostModels.conwayPlutusV3(conway(350)),
        Left(CostModelProblem.ParameterCount(CostModelLanguage.PlutusV3, 350, 251))
      )
    }
  }

  private def descending(n: Int): Vector[Long] = Vector.tabulate(n)(i => (1000 + n - i).toLong)

  private def values(v: Vector[Long]): Json = Json.fromValues(v.map(Json.fromLong))

  private val v1 = Vector.tabulate(332)(_.toLong)
  private val v2 = descending(332)

  /** The Alonzo genesis of the quantum-dingo network's form: PlutusV1 and PlutusV2 lists of 332 at
    * the top level, no `extraConfig`.
    */
  private def quantumDingo(plutusV2: Vector[Long], extra: Option[Json] = None): Json =
    Json.fromJsonObject(
      io.circe.JsonObject
        .fromIterable(
          Vector(
            "costModels" -> Json.obj("PlutusV1" -> values(v1), "PlutusV2" -> values(plutusV2))
          ) ++ extra.map("extraConfig" -> _)
        )
    )

  /** A Shelley genesis with a `pqCrypto` object, or none; the quantum-dingo network's object is
    * below.
    */
  private def shelley(gate: Option[Json]): Json =
    Json.fromFields(gate.map("pqCrypto" -> _))

  private val quantumDingoGate = Json.obj(
    "enabled" -> Json.True,
    "kes" -> Json.fromString("hashed-compact-sum6-fn-dsa-512"),
    "opcertReuse" -> Json.True,
    "vrfParamsSeed" -> Json.fromString(
      "d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed"
    )
  )

  private def injected(
      build: ReferenceBuild,
      alonzo: Json,
      gate: Option[Json]
  ): Either[ConfigError, Map[Int, Vector[BigInt]]] =
    given ReferenceBuild = build
    GenesisPqCrypto.of(shelley(gate)).flatMap(ProtocolParams.injectedCostModels(alonzo, _))

  test("a post-quantum network's start injects the top-level PlutusV2 model as the file lists it") {
    val models = injected(ReferenceBuild.Leios, quantumDingo(v2), Some(quantumDingoGate))
    assertEquals(models.map(_.keySet), Right(Set(CostModelLanguage.PlutusV2.tag)))
    assertEquals(
      models.map(_.get(CostModelLanguage.PlutusV2.tag)),
      Right(Some(v2.map(BigInt(_)))),
      "the PlutusV2 model is the file's 332 values in order"
    )
  }

  test("the Leios build without the gate, or with it disabled, reads no top-level PlutusV2") {
    val disabled = Json.obj("enabled" -> Json.False)
    Vector(None, Some(Json.Null), Some(disabled)).foreach { gate =>
      assertEquals(
        injected(ReferenceBuild.Leios, quantumDingo(v2), gate),
        Right(Map.empty[Int, Vector[BigInt]]),
        s"gate $gate"
      )
    }
  }

  test("the 11.1 and 11.2 builds read no top-level PlutusV2, whatever the Shelley genesis holds") {
    val reference = Json.obj(
      "costModels" -> Json
        .obj("PlutusV1" -> values(descending(166)), "PlutusV2" -> values(descending(175)))
    )
    for
      build <- Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2)
      gate <- Vector(None, Some(quantumDingoGate))
    do
      assertEquals(
        injected(build, reference, gate),
        Right(Map.empty[Int, Vector[BigInt]]),
        s"$build, gate $gate"
      )
  }

  test("the extraConfig models replace the top-level PlutusV2 model, as Dingo's overlay does") {
    val extraV2 = descending(175)
    val extraV3 = descending(251)
    val extra = Json.obj(
      "costModels" -> Json.obj("PlutusV2" -> values(extraV2), "PlutusV3" -> values(extraV3))
    )
    val models =
      injected(ReferenceBuild.Leios, quantumDingo(v2, Some(extra)), Some(quantumDingoGate))
    assertEquals(
      models.map(_.get(CostModelLanguage.PlutusV2.tag)),
      Right(Some(extraV2.map(BigInt(_)))),
      "extraConfig's PlutusV2"
    )
    assertEquals(
      models.map(_.get(CostModelLanguage.PlutusV3.tag)),
      Right(Some(extraV3.map(BigInt(_)))),
      "extraConfig's PlutusV3"
    )
    assertEquals(
      injected(ReferenceBuild.Leios, quantumDingo(v2, Some(extra)), None),
      models,
      "without the gate the extraConfig models are the same"
    )
  }

  test("a post-quantum network's top-level PlutusV2 list shorter than its count is refused") {
    assertEquals(
      injected(ReferenceBuild.Leios, quantumDingo(descending(174)), Some(quantumDingoGate)).left
        .map(_.problem),
      Left(
        ConfigProblem.GenesisCostModel(
          CostModelProblem.ParameterCount(CostModelLanguage.PlutusV2, 174, 175)
        )
      )
    )
  }

  test("a post-quantum network's genesis without a top-level PlutusV2 injects none") {
    val noV2 = Json.obj("costModels" -> Json.obj("PlutusV1" -> values(v1)))
    assertEquals(
      injected(ReferenceBuild.Leios, noV2, Some(quantumDingoGate)),
      Right(Map.empty[Int, Vector[BigInt]])
    )
  }
