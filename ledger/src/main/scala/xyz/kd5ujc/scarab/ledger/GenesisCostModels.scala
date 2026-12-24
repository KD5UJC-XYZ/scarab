// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.crypto.pq.PqCrypto
import xyz.kd5ujc.scarab.ledger.json.{FromJson, JsonKey, JsonPreview, Scientific}
import xyz.kd5ujc.scarab.plutus.ParamNames
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A Plutus language of the ledger (`Language`, `Cardano/Ledger/Plutus/Language.hs`), with the
  * number of parameters its cost model had when it was added (`costModelInitParamCount`,
  * `Cardano/Ledger/Plutus/CostModels.hs` lines 233-241 at cardano-ledger `f649f975`).
  */
enum CostModelLanguage(val tag: Int, val key: String, val initialCount: Int):
  case PlutusV1 extends CostModelLanguage(0, "PlutusV1", 166)
  case PlutusV2 extends CostModelLanguage(1, "PlutusV2", 175)
  case PlutusV3 extends CostModelLanguage(2, "PlutusV3", 251)
  case PlutusV4 extends CostModelLanguage(3, "PlutusV4", 251)

  /** `costModelParamNames` (`CostModels.hs` lines 221-223, cardano-ledger f649f975): the names of
    * the parameters in the order of the on-chain list, those of the genesis files for PlutusV1.
    */
  def parameterNames: Vector[String] = this match
    case PlutusV1            => GenesisCostModels.genesisNamesV1
    case PlutusV2            => ParamNames.v2
    case PlutusV3 | PlutusV4 => ParamNames.v3

  /** `costModelInitParamNames` (`CostModels.hs` lines 227-228, cardano-ledger f649f975), as the
    * 11.1 and 11.2 builds have them; a build's are [[GenesisCostModels.initialNames]].
    */
  def initialNames: Vector[String] = parameterNames.take(initialCount)

/** Why a genesis file's cost models are refused. Each case is a failure of the reference's JSON
  * parsers (`parseCostModels` and what calls it), in the order the reference checks them.
  */
enum CostModelProblem extends DomainError:
  /** A value that must be an object: `CostModels` (`withObject`), `extraConfig`, the genesis file.
    */
  case NotObject(actual: Json)

  /** The cost model of a language is neither an array nor an object (`parseCostModel`). */
  case NotObjectOrArray(language: CostModelLanguage, actual: Json)

  /** The Conway genesis' PlutusV3 cost model is not an array (`parseCostModelAsArray`). */
  case NotArray(actual: Json)

  /** A parameter that is not an `Int64`. */
  case NotInt64(language: Option[CostModelLanguage], actual: Json)

  /** A cost model given by name lacks parameters (`costModelFromMap`), listed in order. */
  case MissingParameters(language: CostModelLanguage, names: Vector[String])

  /** The non-lenient parsers need exactly the initial number of parameters
    * (`guardNumberOfParameters`).
    */
  case ParameterCount(language: CostModelLanguage, supplied: Int, expected: Int)

  /** The Alonzo genesis has no PlutusV1 cost model (`AlonzoGenesis`). */
  case MissingLanguage(language: CostModelLanguage)

  /** A key of `Unknown` is not a `Word8` literal. */
  case UnknownKey(key: String)

  /** A required key is absent. */
  case MissingField(field: String)

  def message: String = this match
    case NotObject(actual)      => s"expected an object, got ${JsonPreview.of(actual)}"
    case NotObjectOrArray(l, _) => s"${l.key} cost model is neither an array nor an object"
    case NotArray(actual)       => s"expected an array, got ${JsonPreview.of(actual)}"
    case NotInt64(l, actual) =>
      s"${l.fold("cost model")(_.key)} parameter ${JsonPreview.of(actual)} is not an Int64"
    case MissingParameters(l, n) => s"${l.key} cost model lacks parameters: ${n.mkString(", ")}"
    case ParameterCount(l, supplied, expected) =>
      s"${l.key} cost model has $supplied parameters, expected $expected"
    case MissingLanguage(l) => s"the genesis has no ${l.key} cost model"
    case UnknownKey(key)    => s"unknown cost model key `$key` is not a Word8"
    case MissingField(f)    => s"missing required field $f"

/** The cost models of the genesis files as the reference reads them.
  *
  *   - The Alonzo genesis' `costModels` go through `parseCostModels False [PlutusV1]`, its
  *     `extraConfig.costModels` through `parseCostModels True []`, and the PlutusV1 model is
  *     required (`Alonzo/Genesis.hs` lines 110-114 and 222-242, cardano-ledger f649f975).
  *   - The Conway genesis' `plutusV3CostModel` goes through `parseCostModelAsArray False PlutusV3`
  *     (`Conway/PParams.hs` line 1095).
  *   - `parseCostModels`, `parseCostModel`, `parseCostModelAsMap`, `parseCostModelAsArray`,
  *     `guardNumberOfParameters`, `costModelFromMap`, `mkCostModelsLenient` and `updateCostModels`
  *     are in `Cardano/Ledger/Plutus/CostModels.hs` lines 138-200, 205-215, 400-415 and 421-436.
  *
  * What is not mirrored: `mkCostModel` (lines 278-291) hands the values to Plutus
  * `mkEvaluationContext`, whose failure `CostModelApplyError` cannot be told from the parameter
  * names. `fixtures/reference/genesis-cost-models/sweep.json` records that the reference accepted
  * every list of the sweep (each parameter of each language at `Int64` 's minimum, `-1`, `0` and
  * maximum, 4,188 lists), so no refusal is produced here; the list is not a proof for every list.
  *
  * All the files in `fixtures/reference/genesis-cost-models` come from the unchanged reference.
  */
object GenesisCostModels:

  /** `CostModels`: the models of the languages the ledger knows, with the values they were built
    * from, and the values of the languages it does not (`Word8` to parameters).
    */
  final case class Models(
      valid: Map[CostModelLanguage, Vector[Long]],
      unknown: Map[Int, Vector[Long]]
  ):
    /** `updateCostModels` (lines 400-415): the languages of `update` replace those here, and a
      * language that becomes valid no longer counts as unknown.
      */
    def updated(update: Models): Models =
      val newValid = valid ++ update.valid
      Models(newValid, (unknown ++ update.unknown) -- newValid.keys.map(_.tag))

    /** `flattenCostModels` (lines 446-451): the language tag to the parameters. */
    def flatten: Map[Int, Vector[BigInt]] =
      (unknown ++ valid.map((language, values) => language.tag -> values)).map((tag, values) =>
        tag -> values.map(BigInt(_))
      )

  object Models:
    val empty: Models = Models(Map.empty, Map.empty)

  /** The PlutusV1 parameter names of the genesis files: the names of the `ParamName` enum, but six
    * of them under the older names (`plutusV1ParamNames`, `CostModels.hs` lines 247-260,
    * cardano-ledger f649f975).
    */
  private[ledger] val genesisNamesV1: Vector[String] =
    val older = Map(
      "blake2b_256-cpu-arguments-intercept" -> "blake2b-cpu-arguments-intercept",
      "blake2b_256-cpu-arguments-slope" -> "blake2b-cpu-arguments-slope",
      "blake2b_256-memory-arguments" -> "blake2b-memory-arguments",
      "verifyEd25519Signature-cpu-arguments-intercept" -> "verifySignature-cpu-arguments-intercept",
      "verifyEd25519Signature-cpu-arguments-slope" -> "verifySignature-cpu-arguments-slope",
      "verifyEd25519Signature-memory-arguments" -> "verifySignature-memory-arguments"
    )
    ParamNames.v1.map(name => older.getOrElse(name, name))

  /** The cost models of an Alonzo genesis file: its PlutusV1 model, and the models of
    * `extraConfig.costModels` when it has them.
    */
  final case class Alonzo(plutusV1: Vector[Long], extra: Option[Models]):
    /** The initial cost models: the PlutusV1 model, with the extra ones laid over it. */
    def models: Models =
      Models(Map(CostModelLanguage.PlutusV1 -> plutusV1), Map.empty)
        .updated(extra.getOrElse(Models.empty))

  /** `FromJSON AlonzoGenesis` for the cost models (`Alonzo/Genesis.hs` lines 222-242,
    * cardano-ledger f649f975).
    */
  def alonzo(genesis: Json)(using ReferenceBuild): Either[CostModelProblem, Alonzo] =
    for
      base <- alonzoBase(genesis)
      extra <- alonzoExtra(genesis)
      v1 <- alonzoPlutusV1(base)
    yield Alonzo(v1, extra)

  /** The first of [[alonzo]]'s three steps, as `FromJSON AlonzoGenesis` takes them apart with the
    * genesis's other fields between them (`Alonzo/Genesis.hs` lines 222-242, cardano-ledger
    * f649f975): `parseCostModels False [PlutusV1] =<< o .: "costModels"`, which an empty map
    * passes.
    */
  def alonzoBase(genesis: Json)(using ReferenceBuild): Either[CostModelProblem, Models] =
    for
      o <- genesis.asObject.toRight(CostModelProblem.NotObject(genesis))
      raw <- o("costModels").toRight(CostModelProblem.MissingField("costModels"))
      base <- parse(lenient = false, Vector(CostModelLanguage.PlutusV1), raw)
    yield base

  /** The second of [[alonzo]]'s steps: `o .:? "extraConfig"`, after the genesis's other fields
    * (`Alonzo/Genesis.hs` line 232, cardano-ledger f649f975).
    */
  def alonzoExtra(genesis: Json)(using ReferenceBuild): Either[CostModelProblem, Option[Models]] =
    genesis.asObject.toRight(CostModelProblem.NotObject(genesis)).flatMap(extraConfig)

  /** The last of [[alonzo]]'s steps: the PlutusV1 model `costModels` must hold, checked after
    * `extraConfig` (`Alonzo/Genesis.hs` lines 233-241, cardano-ledger f649f975).
    */
  def alonzoPlutusV1(base: Models): Either[CostModelProblem, Vector[Long]] =
    base.valid
      .get(CostModelLanguage.PlutusV1)
      .toRight(CostModelProblem.MissingLanguage(CostModelLanguage.PlutusV1))

  /** `FromJSON AlonzoExtraConfig` (`Alonzo/Genesis.hs` lines 110-114, cardano-ledger f649f975): an
    * absent or null `extraConfig` has no models, and `costModels` is optional in it.
    */
  private def extraConfig(genesis: JsonObject)(using
      ReferenceBuild
  ): Either[CostModelProblem, Option[Models]] =
    present(genesis, "extraConfig")
      .traverse { config =>
        for
          o <- config.asObject.toRight(CostModelProblem.NotObject(config))
          models <- present(o, "costModels").traverse(parse(lenient = true, Vector.empty, _))
        yield models
      }
      .map(_.flatten)

  /** The PlutusV2 model of the Alonzo genesis's top-level `costModels` on a network of Dingo's
    * post-quantum prototype (`network` enabled), and no model on any other network.
    *
    * A Deviation from the reference, read on this branch only; it must not reach main as it is. The
    * reference parses that object for PlutusV1 alone, so a PlutusV2 model there is not read
    * (`parseCostModels False [PlutusV1]`, cardano-ledger df9c5805
    * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Genesis.hs:225`, the same line at f649f975; only
    * the listed languages are parsed, `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
    * CostModels.hs:152-157`), as [[alonzoBase]] mirrors. Dingo's library reads every language the
    * object names (gouroboros 30c41160dd48, the version dingo 14accd2 builds with,
    * `ledger/alonzo/genesis.go:58-106`), puts each in the Alonzo parameters, refusing only a model
    * shorter than its language's count (`ledger/alonzo/pparams.go:39-43, 255-303`), and the later
    * eras carry them (`ledger/babbage/pparams.go:401`, `ledger/conway/pparams.go:1354`, dingo
    * `ledger/eras/dijkstra.go:118-121`). The model is read here as [[parse]] reads the PlutusV1
    * one, a list of at least the initial count taken whole under the Leios build
    * ([[longerListTaken]]); the list is the form of the network's file, and the object form was not
    * compared with Dingo's reader. The chain's start takes it beneath the `extraConfig` models
    * ([[ProtocolParams.injectedCostModels]]), which replace it as Dingo's overlay does
    * (`ApplyExtraConfigCostModels`, `ledger/alonzo/pparams.go:314-350`).
    */
  def dingoPlutusV2(genesis: Json, network: PqCrypto)(using
      ReferenceBuild
  ): Either[CostModelProblem, Models] = network match
    case PqCrypto.Disabled => Right(Models.empty)
    case _: PqCrypto.Enabled =>
      for
        o <- genesis.asObject.toRight(CostModelProblem.NotObject(genesis))
        raw <- o("costModels").toRight(CostModelProblem.MissingField("costModels"))
        models <- parse(lenient = false, Vector(CostModelLanguage.PlutusV2), raw)
      yield models

  /** `.:?`: a key that is absent or null has no value. */
  private def present(o: JsonObject, key: String): Option[Json] = o(key).filterNot(_.isNull)

  /** The PlutusV3 cost model of a Conway genesis file (`Conway/PParams.hs` line 1095,
    * cardano-ledger f649f975).
    */
  def conwayPlutusV3(genesis: Json)(using ReferenceBuild): Either[CostModelProblem, Vector[Long]] =
    for
      o <- genesis.asObject.toRight(CostModelProblem.NotObject(genesis))
      raw <- o("plutusV3CostModel").toRight(CostModelProblem.MissingField("plutusV3CostModel"))
      array <- raw.asArray.toRight(CostModelProblem.NotArray(raw))
      values <- parseAsArray(lenient = false, CostModelLanguage.PlutusV3, array)
    yield values

  /** The PlutusV4 cost model of a Dijkstra genesis file, the value of its `plutusV4CostModel`
    * (`parseCostModelAsArray False PlutusV4`, cardano-ledger 9df9f98c `Dijkstra/PParams.hs:450`,
    * fa5547e6 `:451`): an array of exactly the build's initial number of PlutusV4 parameters
    * ([[plutusV4InitialCount]]).
    */
  def plutusV4(value: Json)(using ReferenceBuild): Either[CostModelProblem, Vector[Long]] =
    value.asArray
      .toRight(CostModelProblem.NotArray(value))
      .flatMap(parseAsArray(lenient = false, CostModelLanguage.PlutusV4, _))

  /** `costModelInitParamCount PlutusV4` of the build's ledger: 251 up to cardano-ledger cf400247
    * (`CostModels.hs:233-241` at f649f975), and 369 under the Leios build rc-2026w49, whose
    * cardano-ledger fa5547e6 takes all of plutus 1.73.0.0's PlutusV4 parameters (`CostModels.hs:
    * 234-242`).
    */
  def plutusV4InitialCount(build: ReferenceBuild): Int = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
      CostModelLanguage.PlutusV4.initialCount
    case ReferenceBuild.Leios => 369

  /** `costModelInitParamCount` of `language` in the build: [[CostModelLanguage.initialCount]], but
    * PlutusV4's is the build's ([[plutusV4InitialCount]]).
    */
  def initialCount(language: CostModelLanguage)(using build: ReferenceBuild): Int =
    language match
      case CostModelLanguage.PlutusV4 => plutusV4InitialCount(build)
      case CostModelLanguage.PlutusV1 | CostModelLanguage.PlutusV2 | CostModelLanguage.PlutusV3 =>
        language.initialCount

  /** `costModelInitParamNames` of `language` in the build, the first [[initialCount]] of its names
    * (`CostModels.hs:228-229`, cardano-ledger fa5547e6). They are
    * [[CostModelLanguage.parameterNames]], but PlutusV4's in the Leios build, which are those of
    * plutus 1.73.0.0's own `ParamName` (`PlutusLedgerApi/V4/ParamName.hs` at `889179340`;
    * `plutusVXParamNames PlutusV4`, `CostModels.hs:263-267`, cardano-ledger fa5547e6): the 361 of
    * [[ParamNames.v3]] and the eight of [[ParamNames.policyFilters]], 369, in that order. A genesis
    * cost model given by name is read by these names.
    */
  def initialNames(language: CostModelLanguage)(using build: ReferenceBuild): Vector[String] =
    val names = language match
      case CostModelLanguage.PlutusV4 =>
        build match
          case ReferenceBuild.Leios => ParamNames.v3 ++ ParamNames.policyFilters
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => language.parameterNames
      case CostModelLanguage.PlutusV1 | CostModelLanguage.PlutusV2 | CostModelLanguage.PlutusV3 =>
        language.parameterNames
    names.take(initialCount(language))

  /** `parseCostModels` (`CostModels.hs` lines 141-165, cardano-ledger f649f975).
    *
    * @param lenient
    *   do not restrict the number of parameters to the initial count, and read the `Unknown` models
    * @param languages
    *   the languages to read; all of them when empty
    */
  def parse(
      lenient: Boolean,
      languages: Vector[CostModelLanguage],
      value: Json
  )(using ReferenceBuild): Either[CostModelProblem, Models] =
    for
      o <- value.asObject.toRight(CostModelProblem.NotObject(value))
      chosen = if languages.isEmpty then CostModelLanguage.values.toVector else languages
      parsed <- chosen.traverse(language =>
        parseCostModel(lenient, o, language).map(_.tupleLeft(language))
      )
      unknown <- if lenient then unknownModels(o) else Right(Models.empty)
    yield Models(parsed.flatMap(_.map((language, values) => language -> values)).toMap, Map.empty)
      .updated(unknown)

  /** `parseCostModel` (`CostModels.hs` lines 173-180, cardano-ledger f649f975). */
  private def parseCostModel(
      lenient: Boolean,
      o: JsonObject,
      language: CostModelLanguage
  )(using ReferenceBuild): Either[CostModelProblem, Option[Vector[Long]]] =
    present(o, language.key).traverse { value =>
      value.fold(
        jsonNull = Left(CostModelProblem.NotObjectOrArray(language, value)),
        jsonBoolean = _ => Left(CostModelProblem.NotObjectOrArray(language, value)),
        jsonNumber = _ => Left(CostModelProblem.NotObjectOrArray(language, value)),
        jsonString = _ => Left(CostModelProblem.NotObjectOrArray(language, value)),
        jsonArray = parseAsArray(lenient, language, _),
        jsonObject = parseAsMap(lenient, language, _)
      )
    }

  /** `parseCostModelAsMap` (`CostModels.hs` lines 182-186, cardano-ledger f649f975): the parameters
    * by name, in the order of the build's names ([[initialNames]]), and the object must have
    * exactly the initial number of keys unless lenient.
    */
  private def parseAsMap(
      lenient: Boolean,
      language: CostModelLanguage,
      m: JsonObject
  )(using ReferenceBuild): Either[CostModelProblem, Vector[Long]] =
    val names = initialNames(language)
    for
      named <- m.toVector.traverse((name, value) => int64(Some(language), value).tupleLeft(name))
      byName = named.toMap
      missing = names.filterNot(byName.contains)
      _ <- Either.cond(missing.isEmpty, (), CostModelProblem.MissingParameters(language, missing))
      _ <- guardNumberOfParameters(lenient, language, m.size)
    yield names.map(byName)

  /** `parseCostModelAsArray` (`CostModels.hs` lines 188-192, cardano-ledger f649f975). */
  private def parseAsArray(
      lenient: Boolean,
      language: CostModelLanguage,
      a: Vector[Json]
  )(using ReferenceBuild): Either[CostModelProblem, Vector[Long]] =
    for
      values <- a.traverse(int64(Some(language), _))
      _ <- guardNumberOfParameters(
        lenient || longerListTaken(language, values.size),
        language,
        values.size
      )
    yield values

  /** Whether a cost model given as a list longer than the initial count is taken whole. The Leios
    * build's network may be Dingo's post-quantum prototype, whose genesis reader keeps a list as it
    * is (gouroboros 21e6ecb575 `ledger/alonzo/genesis.go:79-84`, `ledger/conway/genesis.go:39`) and
    * refuses only one shorter than its language's count (`checkCostModelParamCount`,
    * `ledger/alonzo/pparams.go:252-293`; the whole list becomes the parameter, `:262`, and
    * `ledger/conway/pparams.go:543-547`); its devnet's files hold 332, 332 and 350 values (dingo
    * 615343434b `config/cardano/devnet`). The Haskell Leios build refuses such a list, so this is
    * read on this branch only. PlutusV4's list, the Dijkstra genesis's, stays at its exact count:
    * the devnet's file has it, and how Dingo reads a longer one was not checked.
    */
  private def longerListTaken(language: CostModelLanguage, supplied: Int)(using
      build: ReferenceBuild
  ): Boolean =
    build match
      case ReferenceBuild.Leios =>
        language match
          case CostModelLanguage.PlutusV1 | CostModelLanguage.PlutusV2 |
              CostModelLanguage.PlutusV3 =>
            supplied > initialCount(language)
          case CostModelLanguage.PlutusV4 => false
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => false

  /** `guardNumberOfParameters` (`CostModels.hs` lines 194-203, cardano-ledger f649f975), against
    * the build's initial count ([[initialCount]]).
    */
  private def guardNumberOfParameters(
      lenient: Boolean,
      language: CostModelLanguage,
      supplied: Int
  )(using ReferenceBuild): Either[CostModelProblem, Unit] =
    val expected = initialCount(language)
    Either.cond(
      lenient || supplied == expected,
      (),
      CostModelProblem.ParameterCount(language, supplied, expected)
    )

  /** The `Unknown` models of a lenient parse and `mkCostModelsLenient` (`CostModels.hs` lines
    * 421-436, cardano-ledger f649f975): the models of a language the ledger knows count as valid,
    * the others as unknown. The map is aeson's `FromJSON (Map Word8 [Int64])`
    * (`src/Data/Aeson/Types/FromJSON.hs:2026-2029`, aeson v2.2.5.0, and `:2021-2024`, aeson
    * v2.2.5.1): its keys read in the `KeyMap` 's key order, the first failure reported, and of two
    * keys that read as one `Word8` (`4` and `04`) the first in that order kept (`M.insert` of each
    * key into the map of the keys after it).
    */
  private def unknownModels(o: JsonObject): Either[CostModelProblem, Models] =
    present(o, "Unknown").fold(Right(Models.empty)) { raw =>
      for
        entries <- raw.asObject.toRight(CostModelProblem.NotObject(raw))
        inKeyOrder = entries.toVector.sortBy((key, _) => JsonKey.fromString(key))
        parsed <- inKeyOrder.traverse { (key, value) =>
          for
            tag <- word8Key(key).toRight(CostModelProblem.UnknownKey(key))
            array <- value.asArray.toRight(CostModelProblem.NotArray(value))
            values <- array.traverse(int64(None, _))
          yield tag -> values
        }
      yield
        val (unknown, known) = parsed.reverse.toMap.toVector.partitionMap { (tag, values) =>
          CostModelLanguage.values.find(_.tag == tag).map(_ -> values).toRight(tag -> values)
        }
        Models(known.toMap, unknown.toMap)
    }

  /** A cost model's value, an `Int64` (`cmValues`, `Plutus/CostModels.hs:107`, cardano-ledger
    * f649f975), read as `FromJSON Int64` reads it ([[FromJson.int64]]).
    */
  private def int64(
      language: Option[CostModelLanguage],
      value: Json
  ): Either[CostModelProblem, Long] =
    FromJson.int64(value).left.map(_ => CostModelProblem.NotInt64(language, value))

  /** `parseScientificText` (`src/Data/Aeson/Types/FromJSON.hs:214-217`, aeson v2.2.5.0 and
    * v2.2.5.1): the whole text read by `scanScientific`
    * (`src/Data/Aeson/Internal/Scientific.hs:18-113` in both), a grammar of its own, not the JSON
    * number's: a `+` or `-` sign, leading zeros, then an optional fraction and exponent, each with
    * at least one digit. The exponent's digits are read into the machine `Int` (`fromInteger`) and
    * added to the fraction's, both wrapping as a signed 64-bit integer does. `None` for any other
    * text, which the reference refuses.
    */
  private def scientificText(text: String): Option[Scientific] =
    text match
      case ScientificText(sign, whole, fraction, expSign, expDigits) =>
        val places = Option(fraction).fold(0)(_.length)
        val magnitude = BigInt(whole + Option(fraction).getOrElse(""))
        val written = Option(expDigits).fold(0L)(d => BigInt(d).toLong)
        val exponent = if expSign == "-" then -places.toLong - written else -places.toLong + written
        Some(Scientific(if sign == "-" then -magnitude else magnitude, exponent))
      case _ => None

  private val ScientificText = raw"([+-]?)([0-9]+)(?:\.([0-9]+))?(?:[eE]([+-]?)([0-9]+))?".r

  /** `FromJSONKey Word8` (`parseBoundedIntegralText "Word8"`,
    * `src/Data/Aeson/Types/FromJSON.hs:229-232` and `:1799-1800`, aeson v2.2.5.0, and `:229-232`
    * and `:1794-1795`, aeson v2.2.5.1): the key's [[scientificText]] by `toBoundedInteger` within
    * `0 .. 255`, with no bound on the exponent, so `04`, `+4`, `4.0`, `0.4e1` and `0e-3000000000`
    * are keys, and `256` or `0.5` are not.
    */
  private def word8Key(key: String): Option[Int] =
    scientificText(key).flatMap(_.toBoundedInteger(0, 255)).map(_.toInt)
