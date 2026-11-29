// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.NonEmptyVector
import cats.syntax.all.*
import io.circe.{ACursor, Json, JsonObject}
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.json.{BoundedRatio, FromJson, JsonKind, NumberError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Shelley, Alonzo and Conway genesis files as the reference's parsers read them: every field
  * they require is required here, of the type they read it with, and a field they read as optional
  * may be absent (cardano-ledger f649f975). The node checks each file at start-up, so a file the
  * reference node would refuse is refused before any reader of it runs.
  *
  *   - Shelley: `instance FromJSON ShelleyGenesis` (`Shelley/Genesis.hs:494-513`) and its
  *     `LegacyJSONPParams` (`403-437`).
  *   - Alonzo: `instance FromJSON AlonzoGenesis` (`Alonzo/Genesis.hs:222-242`), with `Prices` and
  *     `ExUnits` of `Plutus/ExUnits.hs`.
  *   - Conway: `instance FromJSON ConwayGenesis` (`Conway/Genesis.hs:156-165`) and
  *     `UpgradeConwayPParams` (`Conway/PParams.hs:1082-1095`).
  *
  * The cost models are read by [[GenesisCostModels]], whose refusal is kept as it is
  * ([[ConfigProblem.GenesisCostModel]]); the funds' addresses by [[GenesisState.address]] and the
  * committee's credentials by [[GenesisState.credential]], whose refusals are kept as
  * [[GenesisFieldError.Nested]].
  */
object GenesisSchema:
  def shelley(json: Json)(using ReferenceBuild): Either[ConfigError, Unit] =
    run(GenesisFile.Shelley, shelleyFile)(json)

  def alonzo(json: Json)(using ReferenceBuild): Either[ConfigError, Unit] =
    run(GenesisFile.Alonzo, alonzoFile)(json) *> costModels(GenesisCostModels.alonzo(json))

  def conway(json: Json)(using ReferenceBuild): Either[ConfigError, Unit] =
    run(GenesisFile.Conway, conwayFile)(json) *> costModels(GenesisCostModels.conwayPlutusV3(json))

  /** A bounded ratio at `path` under `cursor` ([[BoundedRatio.fromJson]]), for the readers of the
    * files: the same instance the check reads it with, so a file the check accepts is read.
    */
  def ratio(file: GenesisFile, interval: BoundedRatio)(
      cursor: ACursor,
      path: Vector[String]
  )(using ReferenceBuild): Either[ConfigError, Rational] =
    at(file, cursor, path).flatMap(json =>
      interval.fromJson(json).leftMap(e => fieldError(file, path, GenesisFieldError.Number(e)))
    )

  /** A number at `path` under `cursor`, read by `read`, the `FromJSON` instance of its type
    * ([[json.FromJson]]), for the readers of the files: the instance the check reads it with, so a
    * file the check accepts is read, and a refusal is the check's, at the field's path.
    */
  def numberAt[A](file: GenesisFile, read: Json => Either[NumberError, A])(
      cursor: ACursor,
      path: Vector[String]
  ): Either[ConfigError, A] =
    at(file, cursor, path).flatMap(json =>
      read(json).leftMap(e => fieldError(file, path, GenesisFieldError.Number(e)))
    )

  /** An optional number at `path` under `cursor` (`.:? ... .!= default`): absent or `null` is
    * `default`, any other value is read as [[numberAt]] reads it.
    */
  def optionalNumberAt[A](file: GenesisFile, read: Json => Either[NumberError, A], default: A)(
      cursor: ACursor,
      path: Vector[String]
  ): Either[ConfigError, A] =
    cursor.focus
      .filterNot(_.isNull)
      .fold(Right(default))(_ => numberAt(file, read)(cursor, path))

  /** A unit of `FromJSON ExUnits` (`Plutus/ExUnits.hs:118-128`, cardano-ledger f649f975):
    * `o .: first <|> o .: second` as a `Natural`, then within `Word64` (so a first name out of
    * bounds does not fall back).
    */
  def unit(file: GenesisFile)(
      cursor: ACursor,
      path: Vector[String],
      first: String,
      second: String
  )(using ReferenceBuild): Either[ConfigError, BigInt] =
    def natural(name: String) =
      at(file, cursor.downField(name), path :+ name).flatMap(json =>
        FromJson
          .natural(json)
          .leftMap(e => fieldError(file, path :+ name, GenesisFieldError.Number(e)))
      )
    natural(first)
      .orElse(natural(second))
      .flatMap(n =>
        Either.cond(
          n <= state.Word64.max.toBigInt,
          n,
          fieldError(
            file,
            path,
            GenesisFieldError.Number(NumberError.NotWord(64, json.Scientific(n, 0)))
          )
        )
      )

  /** `updateQuorum`, a `Word64` (`sgUpdateQuorum`, `Shelley/Genesis.hs:317,507`, cardano-ledger
    * f649f975), kept whole as `Globals` ' `quorum` keeps it (`BaseTypes.hs:777`, `Genesis.hs:776`):
    * PPUP compares vote counts with the word, and the MIR check narrows it to an `Int`
    * ([[state.Word64.haskellInt]]), so a quorum from 2^63 up is not one a clamp could stand for.
    */
  def updateQuorum(shelley: Json): Either[ConfigError, state.Word64] =
    val path = Vector("updateQuorum")
    at(GenesisFile.Shelley, shelley.hcursor.downField("updateQuorum"), path).flatMap(json =>
      FromJson
        .word64(json)
        .leftMap(e => fieldError(GenesisFile.Shelley, path, GenesisFieldError.Number(e)))
    )

  /** `systemStart`, the text `FromJSON UTCTime` reads (`sgSystemStart`,
    * `Shelley/Genesis.hs:308,498`, cardano-ledger f649f975), refused as [[shelley]] refuses it:
    * [[Genesis.shelley]] reads it first, in the reference's order, so a missing start, or one that
    * is not a string, is refused before any other field. A genesis that is not an object is refused
    * at its root first, as `withObject "ShelleyGenesis"` refuses it before it reads a field
    * (`:496`). The text's reading as a time is the reader's.
    */
  def systemStart(shelley: Json): Either[ConfigError, String] =
    val path = Vector("systemStart")
    anObjectOf(shelley)
      .leftMap(fieldError(GenesisFile.Shelley, Vector.empty, _))
      .flatMap(_ =>
        at(GenesisFile.Shelley, shelley.hcursor.downField("systemStart"), path)
          .flatMap(json => string(json).leftMap(fieldError(GenesisFile.Shelley, path, _)))
      )

  /** `networkMagic`, a `Word32` (`sgNetworkMagic`, `Shelley/Genesis.hs:309,499`, cardano-ledger
    * f649f975), refused as [[shelley]] refuses it: [[Genesis.shelley]] reads it before `networkId`,
    * in the reference's order, so a magic out of range is refused before a wrong `networkId`.
    */
  def networkMagic(shelley: Json): Either[ConfigError, Long] =
    val path = Vector("networkMagic")
    at(GenesisFile.Shelley, shelley.hcursor.downField("networkMagic"), path).flatMap(json =>
      FromJson
        .word(32)(json)
        .bimap(e => fieldError(GenesisFile.Shelley, path, GenesisFieldError.Number(e)), _.toLong)
    )

  private def at(file: GenesisFile, cursor: ACursor, path: Vector[String]) =
    cursor.focus.toRight(fieldError(file, path, GenesisFieldError.Missing))

  /** A refusal at `path` below the value checked. */
  private final case class Failure(path: Vector[String], cause: GenesisFieldError)

  private type Check = Json => Either[Failure, Unit]

  private enum Presence:
    /** `.:`: absent is a refusal. */
    case Required

    /** `.:?` (with `.!=` or `maybeToStrictMaybe`): absent or `null` is the default. */
    case Optional

  /** A field under one of `names` read by `check`; `after` reads the value that was taken. */
  private final case class Field(
      names: NonEmptyVector[String],
      presence: Presence,
      check: Check,
      after: Check = _ => Right(())
  )

  private def req(name: String, check: Check): Field =
    Field(NonEmptyVector.one(name), Presence.Required, check)
  private def opt(name: String, check: Check): Field =
    Field(NonEmptyVector.one(name), Presence.Optional, check)

  /** `o .: first <|> o .: second`: the first name that is present and reads. */
  private def either(first: String, second: String, check: Check, after: Check = _ => Right(())) =
    Field(NonEmptyVector.of(first, second), Presence.Required, check, after)

  private def run(file: GenesisFile, check: Check)(json: Json): Either[ConfigError, Unit] =
    check(json).leftMap(f => fieldError(file, f.path, f.cause))

  private def fieldError(file: GenesisFile, path: Vector[String], cause: GenesisFieldError) =
    ConfigError(ConfigProblem.GenesisField(file, path, cause))

  /** The cost models' refusal as [[GenesisCostModels]] gives it: it names the field and language.
    */
  private def costModels[A](read: Either[CostModelProblem, A]): Either[ConfigError, Unit] =
    read.bimap(e => ConfigError(ConfigProblem.GenesisCostModel(e)), _ => ())

  private def leaf[A](read: Json => Either[GenesisFieldError, A]): Check =
    json => read(json).bimap(Failure(Vector.empty, _), _ => ())

  private def number[A](read: Json => Either[NumberError, A]): Check =
    leaf(read(_).leftMap(GenesisFieldError.Number(_)))

  private def kind(expected: JsonKind)(json: Json): Either[GenesisFieldError, Json] =
    val found = JsonKind.of(json)
    Either.cond(found == expected, json, GenesisFieldError.Kind(expected, found))

  private def anObjectOf(json: Json): Either[GenesisFieldError, JsonObject] =
    json.asObject.toRight(GenesisFieldError.Kind(JsonKind.Object, JsonKind.of(json)))

  private val anything: Check = _ => Right(())
  private val text: Check = leaf(kind(JsonKind.String))
  private val anObject: Check = leaf(kind(JsonKind.Object))
  private def integer(using ReferenceBuild): Check = number(FromJson.integer)
  private def natural(using ReferenceBuild): Check = number(FromJson.natural)
  private val word64: Check = number(FromJson.word64)
  private def word(bits: Int): Check = number(FromJson.word(bits))
  private def bounded(interval: BoundedRatio)(using ReferenceBuild): Check =
    number(interval.fromJson)

  private def string(json: Json): Either[GenesisFieldError, String] =
    json.asString.toRight(GenesisFieldError.Kind(JsonKind.String, JsonKind.of(json)))

  private def choice(allowed: String*): Check =
    leaf(json =>
      string(json).flatMap(v =>
        Either.cond(allowed.contains(v), v, GenesisFieldError.Choice(v, allowed.toVector))
      )
    )

  /** A hash: hexadecimal text of `bytes` bytes (`FromJSON (Hash h a)`). */
  private def hexHash(bytes: Int)(value: String): Either[GenesisFieldError, Unit] =
    Bytes
      .fromHex(value)
      .toOption
      .filter(_.size == bytes)
      .toRight(GenesisFieldError.Hash(bytes, value))
      .void

  private def hash(bytes: Int): Check = leaf(string(_).flatMap(hexHash(bytes)))

  /** An object read field by field, in the order the instance reads them. */
  private def obj(fields: Field*): Check = json =>
    anObjectOf(json).leftMap(Failure(Vector.empty, _)).flatMap { o =>
      fields.toVector.traverse_ { field =>
        // `<|>`: the first name that is present and reads; otherwise the last one's refusal
        def attempt(name: String) =
          o(name)
            .toRight(Failure(Vector(name), GenesisFieldError.Missing))
            .flatMap(v => field.check(v).as(v).leftMap(f => f.copy(path = name +: f.path)))
            .flatMap(v => field.after(v).leftMap(f => f.copy(path = name +: f.path)))
            .map(_ => ())
        val absent = field.names.forall(n => o(n).forall(_.isNull))
        if field.presence == Presence.Optional && absent then Right(())
        else
          // `after` reads the value `<|>` took, so it does not make `<|>` try the next name
          val taken = field.names.find(n => o(n).exists(v => field.check(v).isRight))
          taken.fold(attempt(field.names.last))(attempt)
      }
    }

  /** A JSON object read as a map: each key by `key`, each value by `value`. */
  private def mapOf(key: String => Either[GenesisFieldError, Unit], value: Check): Check = json =>
    anObjectOf(json).leftMap(Failure(Vector.empty, _)).flatMap { o =>
      o.toVector.traverse_ { (k, v) =>
        key(k).leftMap(Failure(Vector(k), _)) *> value(v).leftMap(f => f.copy(path = k +: f.path))
      }
    }

  /** `FromJSONKey Credential`: `keyHash-` or `scriptHash-` and 28 bytes of hexadecimal. */
  private def credential(key: String): Either[GenesisFieldError, Unit] =
    GenesisState.credential(key).bimap(e => GenesisFieldError.Nested(e.problem), _ => ())

  /** `FromJSON Version` (`Binary/Version.hs:86-87`, cardano-ledger f649f975): a `Word32` within
    * `MinVersion .. MaxVersion` (0 to 13), the major protocol version's type.
    */
  def protocolMajor(json: Json): Either[NumberError, BigInt] =
    FromJson
      .word(32)(json)
      .flatMap(v =>
        Either.cond(
          v <= DecoderVersion.MaxVersion,
          v,
          NumberError.OutsideOfBounds(xyz.kd5ujc.scarab.codec.Rational(v))
        )
      )

  private val version: Check = number(protocolMajor)

  /** `parseNonce` of `LegacyJSONPParams` (`Shelley/Genesis.hs:427-437`, cardano-ledger f649f975).
    */
  private val nonce: Check = json =>
    obj(req("tag", choice("Nonce", "NeutralNonce")))(json) *>
      json.hcursor
        .downField("tag")
        .focus
        .filter(_ == Json.fromString("Nonce"))
        .traverse_(_ => obj(req("contents", hash(32)))(json))

  /** `FromJSON ProtVer` (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:230-235`,
    * cardano-ledger f649f975): the major a [[version]], the minor `pvMinor :: Word32` (`:211`).
    */
  private val protVer: Check = obj(req("major", version), req("minor", word(32)))

  /** The Shelley genesis parameters (`instance FromJSON LegacyJSONPParams`,
    * `Shelley/Genesis.hs:403-425`, cardano-ledger f649f975). The fees, deposits and minimums are
    * read into `CompactForm Coin` and `CoinPerByte`, both `FromJSON Word64` (`Coin.hs:150, 222`): a
    * negative value or one above `Word64` refuses the file, so no deposit of the ledger state can
    * leave that range (#573).
    */
  private def shelleyParams(using ReferenceBuild): Check = obj(
    req("minFeeA", word64),
    req("minFeeB", word64),
    req("maxBlockBodySize", word(32)),
    req("maxTxSize", word(32)),
    req("maxBlockHeaderSize", word(16)),
    req("keyDeposit", word64),
    req("poolDeposit", word64),
    req("eMax", word(32)),
    req("nOpt", word(16)),
    req("a0", bounded(BoundedRatio.NonNegative)),
    req("rho", bounded(BoundedRatio.Unit)),
    req("tau", bounded(BoundedRatio.Unit)),
    req("decentralisationParam", bounded(BoundedRatio.Unit)),
    req("extraEntropy", nonce),
    req("protocolVersion", protVer),
    opt("minUTxOValue", word64),
    opt("minPoolCost", word64)
  )

  private def address(hex: String): Either[GenesisFieldError, Unit] =
    GenesisState.address(hex).bimap(e => GenesisFieldError.Nested(e.problem), _ => ())

  // staking: `FromJSON ShelleyGenesisStaking` (`Shelley/Genesis.hs:526-531`, cardano-ledger
  // f649f975); its entries are read by [[rules.GenesisInjections]]

  /** `slotLength`, a `NominalDiffTimeMicro`, which is a `Fixed E6` (`Shelley/Genesis.hs:264-267,
    * 316, 506`, cardano-ledger f649f975): `withBoundedScientific'`
    * (`src/Data/Aeson/Types/FromJSON.hs:1730-1731`, aeson v2.2.5.0; `:1725-1726`, aeson v2.2.5.1),
    * the exponent bounded as the build's aeson bounds it.
    */
  private def slotLength(using ReferenceBuild): Check = number(FromJson.boundedScientific)

  // extraConfig: `FromJSON ShelleyExtraConfig` (`Shelley/Genesis.hs:255-260`, cardano-ledger
  // f649f975): an object of optional injections, read by [[rules.GenesisInjections]]
  private def shelleyFile(using ReferenceBuild): Check = obj(
    req("systemStart", text),
    req("networkMagic", word(32)),
    req("networkId", choice("Mainnet", "Testnet")),
    req("activeSlotsCoeff", bounded(BoundedRatio.PositiveUnit)),
    req("securityParam", number(FromJson.nonZeroWord64)),
    req("epochLength", word64),
    req("slotsPerKESPeriod", word64),
    req("maxKESEvolutions", word64),
    req("slotLength", slotLength),
    req("updateQuorum", word64),
    req("maxLovelaceSupply", word64),
    req("protocolParams", shelleyParams),
    req("genDelegs", mapOf(hexHash(28), obj(req("delegate", hash(28)), req("vrf", hash(32))))),
    req("initialFunds", mapOf(address, integer)),
    opt("staking", obj(req("pools", anObject), req("stake", anObject))),
    opt("extraConfig", anObject)
  )

  /** `FromJSON ExUnits` (`Plutus/ExUnits.hs:118-128`, cardano-ledger f649f975): each unit
    * `o .: "memory" <|> o .: "exUnitsMem"` (and the steps alike) as a `Natural`, then within
    * `Word64`.
    */
  private def exUnits(using ReferenceBuild): Check = obj(
    either("memory", "exUnitsMem", natural, word64),
    either("steps", "exUnitsSteps", natural, word64)
  )

  // executionPrices: `FromJSON Prices` (`Plutus/ExUnits.hs:176-181`, cardano-ledger f649f975)

  // extraConfig: `FromJSON AlonzoExtraConfig` (`Alonzo/Genesis.hs:110-114`, cardano-ledger
  // f649f975): an object whose optional cost models [[GenesisCostModels]] reads
  private def alonzoFile(using ReferenceBuild): Check = obj(
    req("lovelacePerUTxOWord", integer),
    req("costModels", anything),
    req(
      "executionPrices",
      obj(
        either("priceSteps", "prSteps", bounded(BoundedRatio.NonNegative)),
        either("priceMemory", "prMem", bounded(BoundedRatio.NonNegative))
      )
    ),
    req("maxTxExUnits", exUnits),
    req("maxBlockExUnits", exUnits),
    req("maxValueSize", word(32)),
    req("collateralPercentage", word(16)),
    req("maxCollateralInputs", word(16)),
    opt("extraConfig", anObject)
  )

  private def thresholds(names: String*)(using ReferenceBuild): Check =
    obj(names.map(req(_, bounded(BoundedRatio.Unit)))*)

  // extraConfig: `FromJSON ConwayExtraConfig` (`Conway/Genesis.hs:99-103`, cardano-ledger
  // f649f975): an object of optional injections
  private def conwayFile(using ReferenceBuild): Check = obj(
    req(
      "poolVotingThresholds",
      thresholds(
        "motionNoConfidence",
        "committeeNormal",
        "committeeNoConfidence",
        "hardForkInitiation",
        "ppSecurityGroup"
      )
    ),
    req(
      "dRepVotingThresholds",
      thresholds(
        "motionNoConfidence",
        "committeeNormal",
        "committeeNoConfidence",
        "updateToConstitution",
        "hardForkInitiation",
        "ppNetworkGroup",
        "ppEconomicGroup",
        "ppTechnicalGroup",
        "ppGovGroup",
        "treasuryWithdrawal"
      )
    ),
    req("committeeMinSize", word(16)),
    req("committeeMaxTermLength", word(32)),
    req("govActionLifetime", word(32)),
    req("govActionDeposit", integer),
    req("dRepDeposit", integer),
    req("dRepActivity", word(32)),
    req("minFeeRefScriptCostPerByte", bounded(BoundedRatio.NonNegative)),
    req("plutusV3CostModel", anything),
    req(
      "constitution",
      obj(req("anchor", obj(req("url", text), req("dataHash", hash(32)))), opt("script", hash(28)))
    ),
    req(
      "committee",
      obj(req("members", mapOf(credential, word64)), req("threshold", bounded(BoundedRatio.Unit)))
    ),
    opt("delegs", anObject),
    opt("initialDReps", anObject),
    opt("extraConfig", anObject)
  )
