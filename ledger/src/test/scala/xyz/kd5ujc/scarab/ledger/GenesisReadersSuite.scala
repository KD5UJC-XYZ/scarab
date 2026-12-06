// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.json.{FromJson, JsonKind, NumberError, Scientific}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The readers the node runs on the Shelley, Alonzo and Conway genesis files read each number as
  * [[GenesisSchema]] reads it, the `FromJSON` instance of its reference type, under every build
  * (#1552): a file the check accepts is read, to the value of that instance, and a number the check
  * refuses is refused by the reader too, at its path and with the same cause. Before #1552 these
  * readers read through Circe, which reads a number written as a string, refuses an exponent past
  * 2^64 that aeson wraps, and does not bound the words.
  *
  * The reference types, the same at cardano-ledger f649f975 (11.1), 29a7d656 (11.2) and 9df9f98c
  * (Leios):
  *   - `LegacyJSONPParams` (`Shelley/Genesis.hs:403-425`, f649f975) into `ShelleyPParams`
  *     (`Shelley/PParams.hs:99-131`, f649f975): `minFeeA` a `CoinPerByte` and `minFeeB`,
  *     `keyDeposit`, `poolDeposit`, `minUTxOValue` and `minPoolCost` `CompactForm Coin`, all
  *     `Word64` (`Coin.hs:150, 220-222`); `maxBlockBodySize` and `maxTxSize` `Word32`,
  *     `maxBlockHeaderSize` and `nOpt` `Word16`, `eMax` an `EpochInterval` (`Word32`); the protocol
  *     version's major a `Version` (a `Word32` of 0 to 13) and its minor a `Word32`
  *     (`BaseTypes.hs:211, 231-236`); `minUTxOValue` and `minPoolCost` `.:? .!= mempty`;
  *   - `epochLength` an `EpochSize` and `maxLovelaceSupply` a `Word64` (`Shelley/Genesis.hs:313,
  *     318`, f649f975);
  *   - `FromJSON AlonzoGenesis` (`Alonzo/Genesis.hs:118-128, 222-232`, f649f975):
  *     `lovelacePerUTxOWord` a `CoinPerWord`, a `Coin`, an `Integer` (`Alonzo/PParams.hs:401-403`,
  *     `Coin.hs:93-103`), `maxValueSize` a `Word32`, `collateralPercentage` and
  *     `maxCollateralInputs` `Word16`;
  *   - `UpgradeConwayPParams` (`Conway/PParams.hs:749-754, 1082-1095`, f649f975):
  *     `committeeMinSize` a `Word16`, `committeeMaxTermLength`, `govActionLifetime` and
  *     `dRepActivity` `EpochInterval` s, `govActionDeposit` and `dRepDeposit` `Coin` s.
  */
class GenesisReadersSuite extends FunSuite:
  private def parse(text: String): Json = parser.parse(text).fold(e => fail(e.message), identity)

  private def preview(era: String): Json =
    parse(Files.readString(Path.of(s"fixtures/preview/genesis/$era-genesis.json")))

  private val byron =
    ByronGenesisFile
      .read(
        Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/preview/genesis/byron-genesis.json")))
      )
      .fold(e => fail(e.toString), _._1)

  /** `value` at `path`, or the key removed with `None`. */
  private def edit(json: Json, path: List[String], value: Option[Json]): Json = path match
    case Nil        => json
    case key :: Nil => json.mapObject(o => value.fold(o.remove(key))(o.add(key, _)))
    case key :: rest =>
      json.mapObject(o => o.add(key, edit(o(key).getOrElse(Json.obj()), rest, value)))

  private enum Kind:
    case Shelley, Alonzo, Conway

    def file: GenesisFile = this match
      case Shelley => GenesisFile.Shelley
      case Alonzo  => GenesisFile.Alonzo
      case Conway  => GenesisFile.Conway

    def era: String = this match
      case Shelley => "shelley"
      case Alonzo  => "alonzo"
      case Conway  => "conway"

    def check(json: Json)(using ReferenceBuild): Either[ConfigError, Unit] = this match
      case Shelley => GenesisSchema.shelley(json)
      case Alonzo  => GenesisSchema.alonzo(json)
      case Conway  => GenesisSchema.conway(json)

  /** The `FromJSON` instance of a field's reference type. */
  private enum Reader:
    case Word64, Integer, Major
    case Word(bits: Int)

    def read(json: Json)(using ReferenceBuild): Either[NumberError, BigInt] = this match
      case Word64     => FromJson.word64(json).map(_.toBigInt)
      case Word(bits) => FromJson.word(bits)(json)
      case Integer    => FromJson.integer(json)
      case Major      => GenesisSchema.protocolMajor(json)

    /** The largest value the type holds, where it is bounded. */
    def max: Option[BigInt] = this match
      case Word64     => Some(state.Word64.max.toBigInt)
      case Word(bits) => Some(BigInt(2).pow(bits) - 1)
      case Integer    => None
      case Major      => Some(DecoderVersion.MaxVersion)

  /** What a missing or `null` field is: `.:` refuses both; `.:? .!= mempty` reads both as 0. */
  private enum Presence:
    case Required, Optional

  /** The readers' results: the Shelley genesis, the ledger's constants and the parameters. */
  private final case class Read(
      genesis: ShelleyGenesis,
      globals: LedgerGlobals,
      params: ProtocolParams
  )

  /** Where a reader refuses a field: at its path in its file ([[ConfigProblem.GenesisField]]), or,
    * for the Shelley genesis's own numbers, read before the check, as
    * [[ConfigProblem.GenesisNumber]].
    */
  private enum Refusal:
    case AtPath
    case Number(field: GenesisNumberField)

  private final case class Row(
      kind: Kind,
      path: List[String],
      reader: Reader,
      presence: Presence,
      refusal: Refusal,
      values: Vector[Read => BigInt]
  ):
    def name: String = s"${kind.era} ${path.mkString(".")}"

  private def shelleyParam(name: String, reader: Reader, value: ProtocolParams => BigInt) =
    Row(
      Kind.Shelley,
      List("protocolParams", name),
      reader,
      Presence.Required,
      Refusal.AtPath,
      Vector(r => value(r.params))
    )

  private val rows: Vector[Row] = Vector(
    shelleyParam("minFeeA", Reader.Word64, _.minFeeA),
    shelleyParam("minFeeB", Reader.Word64, _.minFeeB),
    shelleyParam("maxBlockBodySize", Reader.Word(32), _.maxBlockBodySize),
    shelleyParam("maxTxSize", Reader.Word(32), _.maxTxSize),
    shelleyParam("maxBlockHeaderSize", Reader.Word(16), _.maxBlockHeaderSize),
    shelleyParam("keyDeposit", Reader.Word64, _.keyDeposit),
    shelleyParam("poolDeposit", Reader.Word64, _.poolDeposit),
    shelleyParam("eMax", Reader.Word(32), _.eMax),
    shelleyParam("nOpt", Reader.Word(16), _.nOpt),
    shelleyParam("minUTxOValue", Reader.Word64, _.minUTxOValue).copy(presence = Presence.Optional),
    shelleyParam("minPoolCost", Reader.Word64, _.minPoolCost).copy(presence = Presence.Optional),
    Row(
      Kind.Shelley,
      List("protocolParams", "protocolVersion", "major"),
      Reader.Major,
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.protocolMajor)
    ),
    Row(
      Kind.Shelley,
      List("protocolParams", "protocolVersion", "minor"),
      Reader.Word(32),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.protocolMinor)
    ),
    Row(
      Kind.Shelley,
      List("epochLength"),
      Reader.Word64,
      Presence.Required,
      Refusal.Number(GenesisNumberField.EpochLength),
      Vector(_.genesis.geometry.epochSize, _.globals.epochLength)
    ),
    Row(
      Kind.Shelley,
      List("maxLovelaceSupply"),
      Reader.Word64,
      Presence.Required,
      Refusal.Number(GenesisNumberField.MaxLovelaceSupply),
      Vector(_.genesis.maxLovelaceSupply.toBigInt, _.globals.maxSupply)
    ),
    Row(
      Kind.Alonzo,
      List("lovelacePerUTxOWord"),
      Reader.Integer,
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.coinsPerUTxOWord, _.globals.alonzo.coinsPerUTxOWord.unCoinPerWord.value)
    ),
    Row(
      Kind.Alonzo,
      List("maxValueSize"),
      Reader.Word(32),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.maxValueSize, _.globals.alonzo.maxValSize.value)
    ),
    Row(
      Kind.Alonzo,
      List("collateralPercentage"),
      Reader.Word(16),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.collateralPercentage, _.globals.alonzo.collateralPercentage.value)
    ),
    Row(
      Kind.Alonzo,
      List("maxCollateralInputs"),
      Reader.Word(16),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.maxCollateralInputs, _.globals.alonzo.maxCollateralInputs.value)
    ),
    Row(
      Kind.Conway,
      List("dRepDeposit"),
      Reader.Integer,
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.drepDeposit, conway(_.drepDeposit))
    ),
    Row(
      Kind.Conway,
      List("dRepActivity"),
      Reader.Word(32),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.drepActivity, conway(_.drepActivity))
    ),
    Row(
      Kind.Conway,
      List("govActionDeposit"),
      Reader.Integer,
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.govActionDeposit, conway(_.govActionDeposit))
    ),
    Row(
      Kind.Conway,
      List("govActionLifetime"),
      Reader.Word(32),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.govActionLifetime, conway(_.govActionLifetime))
    ),
    Row(
      Kind.Conway,
      List("committeeMinSize"),
      Reader.Word(16),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.committeeMinSize, conway(_.committeeMinSize))
    ),
    Row(
      Kind.Conway,
      List("committeeMaxTermLength"),
      Reader.Word(32),
      Presence.Required,
      Refusal.AtPath,
      Vector(_.params.committeeMaxTermLength, conway(_.committeeMaxTermLength))
    )
  )

  private def row(name: String): Row = rows.find(_.name == name).getOrElse(fail(s"no row $name"))

  private def conway(value: ConwayParams => BigInt)(r: Read): BigInt =
    r.globals.conway.fold(fail("no Conway parameters"))(value)

  /** The readers the node runs on the files, in its order (`NodeSetup.assemble`): the Shelley
    * genesis, the ledger's constants, and the parameters of a start in Conway and of the eras'
    * translations.
    */
  private def readers(shelley: Json, alonzo: Json, conway: Json)(using
      ReferenceBuild
  ): Either[ConfigProblem, Read] =
    val read =
      for
        genesis <- Genesis.shelley(shelley.noSpaces)
        files = GenesisState.Files(shelley, alonzo, conway, byron, Some(genesis.networkMagic))
        globals <- GenesisState.globals(files, genesis)
        params <- ProtocolParams.fromGenesis(shelley, alonzo, Some(conway))
        translated <- ProtocolParams.translatedFromGenesis(shelley, alonzo, Some(conway))
      yield
        assertEquals(translated.copy(costModels = params.costModels), params)
        Read(genesis, globals, params)
    read.left.map(_.problem)

  private def withField(row: Row, value: Option[Json]): (Json, Json, Json) =
    val files = Vector(Kind.Shelley, Kind.Alonzo, Kind.Conway).map { kind =>
      val base = preview(kind.era)
      if kind == row.kind then edit(base, row.path, value) else base
    }
    (files(0), files(1), files(2))

  /** The spellings each field is read in: `None` is the key left out. An exponent of 2^64 wraps to
    * 0, and one of 2^64 - 1 to -1, as aeson's machine `Int` does.
    */
  private def spellings(reader: Reader): Vector[Option[String]] =
    val common = Vector(
      Some("5"),
      Some("\"5\""),
      Some("5.0"),
      Some("0.5e1"),
      Some("5e18446744073709551616"),
      Some("5e18446744073709551615"),
      Some("50e18446744073709551615"),
      Some(s"5${"0" * 1024}e-1024"),
      Some(s"5${"0" * 1025}e-1025"),
      Some("1e1025"),
      Some("-1"),
      Some("5.5"),
      Some("true"),
      Some("null"),
      None
    )
    common ++ reader.max.toVector.flatMap(m => Vector(Some(m.toString), Some((m + 1).toString)))

  /** What the reference reads a spelling as: the instance of the type, `.:` or `.:?`. */
  private def expected(row: Row, value: Option[Json])(using
      ReferenceBuild
  ): Either[GenesisFieldError, BigInt] =
    (row.presence, value) match
      case (Presence.Optional, None)                      => Right(BigInt(0))
      case (Presence.Optional, Some(json)) if json.isNull => Right(BigInt(0))
      case (Presence.Required, None)                      => Left(GenesisFieldError.Missing)
      case (Presence.Required | Presence.Optional, Some(j)) =>
        row.reader.read(j).left.map(GenesisFieldError.Number(_))

  private def readerRefusal(row: Row, cause: GenesisFieldError): Option[ConfigProblem] =
    (row.refusal, cause) match
      case (Refusal.AtPath, _) =>
        Some(ConfigProblem.GenesisField(row.kind.file, row.path.toVector, cause))
      case (Refusal.Number(field), GenesisFieldError.Number(e)) =>
        Some(ConfigProblem.GenesisNumber(field, e))
      // a missing Shelley number is refused by `Genesis.shelley`'s field read, as before #1552
      case (Refusal.Number(_), _) => None

  rows.foreach { row =>
    test(s"${row.name} is read by the node's readers as the check reads it, under every build") {
      ReferenceBuild.values.foreach { build =>
        given ReferenceBuild = build
        spellings(row.reader).foreach { spelling =>
          val value = spelling.map(parse)
          val (shelley, alonzo, conway) = withField(row, value)
          val edited = row.kind match
            case Kind.Shelley => shelley
            case Kind.Alonzo  => alonzo
            case Kind.Conway  => conway
          val clue = s"${row.name} = ${spelling.getOrElse("(missing)")} under ${build.name}"
          val checked = row.kind.check(edited).left.map(_.problem)
          val read = readers(shelley, alonzo, conway)
          expected(row, value) match
            case Right(n) =>
              assertEquals(checked, Right(()), clue)
              read match
                case Right(r) => row.values.foreach(v => assertEquals(v(r), n, clue))
                case Left(e)  => fail(s"$clue: refused by the readers: $e")
            case Left(cause) =>
              assertEquals(
                checked,
                Left(ConfigProblem.GenesisField(row.kind.file, row.path.toVector, cause)),
                clue
              )
              readerRefusal(row, cause) match
                case Some(problem) => assertEquals(read.map(_ => ()), Left(problem), clue)
                case None          => assert(read.isLeft, clue)
        }
      }
    }
  }

  test("the probe of #1552: minFeeA 44e18446744073709551616 is read as 44 under every build") {
    // the exponent 2^64 wraps to 0 in aeson's machine `Int`, so the reference reads 44; Circe refused
    // the number
    val (shelley, alonzo, conway) = withField(
      rows.head,
      Some(parse("44e18446744073709551616"))
    )
    ReferenceBuild.values.foreach { build =>
      given ReferenceBuild = build
      assertEquals(GenesisSchema.shelley(shelley), Right(()), build.name)
      assertEquals(readers(shelley, alonzo, conway).map(_.params.minFeeA), Right(BigInt(44)))
    }
  }

  test("a number written as a string, which Circe read, is refused by the readers at its path") {
    val (shelley, alonzo, conway) = withField(rows.head, Some(Json.fromString("44")))
    ReferenceBuild.values.foreach { build =>
      given ReferenceBuild = build
      assertEquals(
        readers(shelley, alonzo, conway).map(_ => ()),
        Left(
          ConfigProblem.GenesisField(
            GenesisFile.Shelley,
            Vector("protocolParams", "minFeeA"),
            GenesisFieldError.Number(NumberError.TypeMismatch(JsonKind.String))
          )
        )
      )
    }
  }

  test(
    "an Integer deposit at exponent -1025 is read under 11.1 and refused under the later builds"
  ) {
    val n = BigInt(500000000)
    val spelled = parse(s"$n${"0" * 1025}e-1025")
    val (shelley, alonzo, conway) = withField(row("conway dRepDeposit"), Some(spelled))
    assertEquals(
      readers(shelley, alonzo, conway)(using ReferenceBuild.Release11_1).map(_.params.drepDeposit),
      Right(n)
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        readers(shelley, alonzo, conway)(using build).map(_ => ()),
        Left(
          ConfigProblem.GenesisField(
            GenesisFile.Conway,
            Vector("dRepDeposit"),
            GenesisFieldError.Number(
              NumberError.ExponentBelowBound(Scientific(n * BigInt(10).pow(1025), -1025))
            )
          )
        ),
        build.name
      )
    )
  }

  test("an epoch length and a supply from 2^63 up are read whole, as the Word64s they are") {
    val big = BigInt(2).pow(63)
    Vector("epochLength", "maxLovelaceSupply").foreach { name =>
      val at = row(s"shelley $name")
      val (shelley, alonzo, conway) = withField(at, Some(Json.fromBigInt(big)))
      ReferenceBuild.values.foreach { build =>
        given ReferenceBuild = build
        readers(shelley, alonzo, conway) match
          case Right(r) => at.values.foreach(v => assertEquals(v(r), big, s"$name ${build.name}"))
          case Left(e)  => fail(s"$name ${build.name}: $e")
      }
    }
  }

  /** The cost per byte the reference derives from a cost per word: `div` 8, rounded down, then
    * `fromIntegral` into a `Word64` (`coinsPerUTxOWordToCoinsPerUTxOByte`,
    * `Babbage/PParams.hs:389-391`, cardano-ledger f649f975).
    */
  private val perByte: Vector[(String, BigInt)] = Vector(
    "34482" -> BigInt(4310),
    "7" -> BigInt(0),
    "8" -> BigInt(1),
    "0" -> BigInt(0),
    "-1" -> (BigInt(2).pow(64) - 1),
    "-1e18446744073709551616" -> (BigInt(2).pow(64) - 1),
    "-8" -> (BigInt(2).pow(64) - 1),
    "-9" -> (BigInt(2).pow(64) - 2),
    "147573952589676412928" -> BigInt(0),
    "147573952589676412936" -> BigInt(1)
  )

  test("the cost per byte is the reference's of every cost per word, a negative one wrapping") {
    perByte.foreach { (perWord, byte) =>
      val (shelley, alonzo, conway) =
        withField(row("alonzo lovelacePerUTxOWord"), Some(parse(perWord)))
      ReferenceBuild.values.foreach { build =>
        given ReferenceBuild = build
        assertEquals(
          readers(shelley, alonzo, conway).map(_.params.coinsPerUTxOByte),
          Right(byte),
          s"$perWord ${build.name}"
        )
        assertEquals(
          ProtocolParams
            .translatedFromGenesis(shelley, alonzo, Some(conway))
            .map(_.coinsPerUTxOByte)
            .left
            .map(_.problem),
          Right(byte),
          s"translated $perWord ${build.name}"
        )
      }
    }
  }
