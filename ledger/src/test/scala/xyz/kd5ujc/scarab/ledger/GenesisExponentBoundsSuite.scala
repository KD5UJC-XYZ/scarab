// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.dijkstra.{DijkstraGenesis, RecordedDijkstraGenesis}
import xyz.kd5ujc.scarab.ledger.json.{NumberError, RatioKey, Scientific}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The genesis readers' integral numbers by build (#1544): a number whose exponent, as written, is
  * below -1024 is read by the 11.1 build (aeson 2.2.5.0) and refused by the 11.2 and Leios builds
  * (aeson 2.2.5.1), wherever the reference reads it through `parseIntegral` (`Integer`, `Natural`,
  * `Coin`) or, for the slot length, `withBoundedScientific'` (`Fixed`). A field read through
  * `parseBoundedIntegral` (the words) is read under every build.
  */
class GenesisExponentBoundsSuite extends FunSuite:
  private val earlier = ReferenceBuild.Release11_1
  private val later = Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios)

  private def parse(text: String): Json = parser.parse(text).fold(e => fail(e.message), identity)

  /** `value` written with `zeros` zeros and the exponent `-zeros`: the same number, its exponent
    * -zeros.
    */
  private def spelled(value: BigInt, zeros: Int): Json =
    parse(if value == 0 then s"0e-$zeros" else s"$value${"0" * zeros}e-$zeros")

  private def preview(era: String): Json =
    parse(Files.readString(Path.of(s"fixtures/preview/genesis/$era-genesis.json")))

  private def edit(json: Json, path: List[String], value: Json): Json = path match
    case Nil => value
    case key :: rest =>
      json.mapObject(o => o.add(key, edit(o(key).getOrElse(Json.obj()), rest, value)))

  private def value(json: Json, path: List[String]): BigInt =
    path
      .foldLeft(json.hcursor: io.circe.ACursor)(_.downField(_))
      .as[BigInt]
      .fold(e => fail(e.message), identity)

  private def refusedAt(
      result: Either[ConfigError, Unit],
      file: GenesisFile,
      path: List[String],
      cause: NumberError
  ): Unit =
    assertEquals(
      result.left.map(_.problem),
      Left(ConfigProblem.GenesisField(file, path.toVector, GenesisFieldError.Number(cause)))
    )

  private enum Check:
    case Shelley, Alonzo, Conway

  private def check(kind: Check, json: Json)(using ReferenceBuild): Either[ConfigError, Unit] =
    kind match
      case Check.Shelley => GenesisSchema.shelley(json)
      case Check.Alonzo  => GenesisSchema.alonzo(json)
      case Check.Conway  => GenesisSchema.conway(json)

  private def fileOf(kind: Check): GenesisFile = kind match
    case Check.Shelley => GenesisFile.Shelley
    case Check.Alonzo  => GenesisFile.Alonzo
    case Check.Conway  => GenesisFile.Conway

  /** Where a respelled number is: a field, or a component of a ratio's object form, which is
    * refused at the ratio as that component.
    */
  private enum At:
    case Field(field: List[String])
    case Component(ratio: List[String], key: RatioKey)

    def path: List[String] = this match
      case Field(p)          => p
      case Component(r, key) => r :+ key.key

    def refusal(cause: NumberError): (List[String], NumberError) = this match
      case Field(p)          => (p, cause)
      case Component(r, key) => (r, NumberError.InComponent(key, cause))

  /** The fields the reference reads through `parseIntegral` or `withBoundedScientific'`, and the
    * value each is respelled with: the preview file's, or the one given where the file has none.
    * Their types, at cardano-ledger f649f975:
    *   - `slotLength`, a `NominalDiffTimeMicro`, which is a `Fixed E6`
    *     (`Shelley/Genesis.hs:264-267, 316`, cardano-ledger f649f975);
    *   - an `initialFunds` entry, a `Coin` (`Shelley/Genesis.hs:321`, cardano-ledger f649f975),
    *     here under an enterprise address;
    *   - `lovelacePerUTxOWord`, a `CoinPerWord`, which is a `Coin` (`Alonzo/PParams.hs:401-403`,
    *     cardano-ledger f649f975);
    *   - a unit of `maxTxExUnits`, a `Natural`, then within `Word64` (`Plutus/ExUnits.hs:118-128`,
    *     cardano-ledger f649f975);
    *   - `govActionDeposit` and `dRepDeposit`, `Coin` s (`Conway/PParams.hs:753-754`,
    *     cardano-ledger f649f975);
    *   - the committee's threshold in the object form of a `UnitInterval`, its numerator an
    *     `Integer` (`BaseTypes.hs:437-442`, cardano-ledger f649f975).
    */
  private val bounded: Vector[(Check, At, Option[BigInt])] = Vector(
    (Check.Shelley, At.Field(List("slotLength")), None),
    (Check.Shelley, At.Field(List("initialFunds", "60" + "00" * 28)), Some(BigInt(5))),
    (Check.Alonzo, At.Field(List("lovelacePerUTxOWord")), None),
    (Check.Alonzo, At.Field(List("maxTxExUnits", "exUnitsMem")), None),
    (Check.Conway, At.Field(List("govActionDeposit")), None),
    (Check.Conway, At.Field(List("dRepDeposit")), None),
    (Check.Conway, At.Component(List("committee", "threshold"), RatioKey.Numerator), None)
  )

  private def era(kind: Check): String = kind match
    case Check.Shelley => "shelley"
    case Check.Alonzo  => "alonzo"
    case Check.Conway  => "conway"

  bounded.foreach { (kind, at, supplied) =>
    val file = preview(era(kind))
    val n = supplied.getOrElse(value(file, at.path))
    val name = s"${era(kind)} ${at.path.mkString(".")}"
    test(s"$name: exponent -1024 is read under every build") {
      val json = edit(file, at.path, spelled(n, 1024))
      ReferenceBuild.values.foreach(build =>
        assertEquals(check(kind, json)(using build), Right(()))
      )
    }
    test(s"$name: exponent -1025 is read under 11.1 only") {
      val json = edit(file, at.path, spelled(n, 1025))
      assertEquals(check(kind, json)(using earlier), Right(()))
      val (path, cause) =
        at.refusal(NumberError.ExponentBelowBound(Scientific(n * BigInt(10).pow(1025), -1025)))
      later.foreach(build => refusedAt(check(kind, json)(using build), fileOf(kind), path, cause))
    }
  }

  test("a word read through parseBoundedIntegral is read under every build") {
    // `epochLength :: EpochSize`, a `Word64` (`Shelley/Genesis.hs:313`, cardano-ledger f649f975)
    val n = value(preview("shelley"), List("epochLength"))
    val json = edit(preview("shelley"), List("epochLength"), spelled(n, 1025))
    ReferenceBuild.values.foreach(build =>
      assertEquals(GenesisSchema.shelley(json)(using build), Right(()))
    )
  }

  test(
    "the parameters read after the check read a deposit spelled so as its plain value under 11.1"
  ) {
    // `ProtocolParams.fromGenesis` runs after the check, which under 11.1 accepts the spelling
    val plain = preview("conway")
    val n = value(plain, List("govActionDeposit"))
    val json = edit(plain, List("govActionDeposit"), spelled(n, 1025))
    given ReferenceBuild = earlier
    val read = ProtocolParams.fromGenesis(preview("shelley"), preview("alonzo"), Some(json))
    assertEquals(read.map(_.govActionDeposit), Right(n))
    assertEquals(
      read,
      ProtocolParams.fromGenesis(preview("shelley"), preview("alonzo"), Some(plain))
    )
  }

  test("Genesis.shelley reads the slot length with the build's Fixed bounds, and never throws") {
    // the first reader of `slotLength` at start, before the check (`NodeSetup.assemble`)
    val file = preview("shelley")
    def read(slotLength: Json)(using ReferenceBuild) =
      Genesis.shelley(edit(file, List("slotLength"), slotLength).noSpaces).map(_.geometry)
    val plain = read(parse("1"))(using earlier)
    assert(plain.isRight, s"$plain")
    ReferenceBuild.values.foreach { build =>
      assertEquals(read(spelled(1, 1024))(using build), plain, build.name)
      assertEquals(
        read(parse("1e1025"))(using build).left.map(_.problem),
        Left(
          ConfigProblem.GenesisNumber(
            GenesisNumberField.SlotLength,
            NumberError.ExponentOutOfBounds(Scientific(1, 1025))
          )
        )
      )
      // whole milliseconds a `Long` does not hold: Scarab's slot length, the deviation of #474
      assertEquals(
        read(parse("1e1024"))(using build).left.map(_.problem),
        Left(ConfigProblem.SlotMillisecondsOutOfRange(Scientific(1, 1024)))
      )
      assertEquals(
        read(parse("0.0005"))(using build).left.map(_.problem),
        Left(ConfigProblem.FractionalSlotMilliseconds(Scientific(5, -4)))
      )
    }
    assertEquals(read(spelled(1, 1025))(using earlier), plain)
    later.foreach(build =>
      assertEquals(
        read(spelled(1, 1025))(using build).left.map(_.problem),
        Left(
          ConfigProblem.GenesisNumber(
            GenesisNumberField.SlotLength,
            NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025))
          )
        )
      )
    )
  }

  private val poolCase: Json =
    Files
      .readAllLines(Path.of("fixtures/reference/genesis-pool-fields/cases.jsonl"))
      .asScala
      .map(parse)
      .find(_.hcursor.get[String]("name").contains("coin-exponent-below-minus-1024"))
      .getOrElse(fail("the retained case coin-exponent-below-minus-1024"))

  test("coin-exponent-below-minus-1024: pledge 1 under 11.1, refused under 11.2 and Leios") {
    // recorded with aeson 2.2.5.0 (the fixture's provenance): accepted, pledge 1
    assertEquals(poolCase.hcursor.get[Boolean]("accepted"), Right(true))
    assertEquals(poolCase.hcursor.get[BigInt]("pledge"), Right(BigInt(1)))
    val pool = parse(poolCase.hcursor.get[String]("poolJson").fold(e => fail(e.message), identity))
    assertEquals(
      GenesisPoolFields.pool("07" * 28, pool)(using earlier).map(_._2.pledge),
      Right(BigInt(1))
    )
    // the same pledge written with 1024 zeros and `e-1024` is read under every build
    val boundary = pool.mapObject(_.add("pledge", spelled(1, 1024)))
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        GenesisPoolFields.pool("07" * 28, boundary)(using build).map(_._2.pledge),
        Right(BigInt(1)),
        build.name
      )
    )
    later.foreach { build =>
      val refused = GenesisPoolFields.pool("07" * 28, pool)(using build)
      assertEquals(
        refused.left.map(_.problem),
        Left(
          ConfigProblem.GenesisPool(
            GenesisPoolFields.Error.Number(
              "pledge",
              NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025))
            )
          )
        )
      )
      assertEquals(
        refused.left.map {
          case ConfigError(ConfigProblem.GenesisPool(GenesisPoolFields.Error.Number(_, e))) =>
            e.message
          case other => other.message
        },
        Left(
          "parsing Integer failed, found a number with exponent -1025, but it must not be less than -1024"
        )
      )
    }
  }

  private val dijkstra: Json =
    parse(Files.readString(Path.of("fixtures/leios/testnet/config/dijkstra-genesis.json")))

  test("the Dijkstra genesis Coin is read at -1024 and refused at -1025 under the 11.2 build") {
    // the 11.1 and 11.2 builds read `refInputsCostPerMultiAssetPolicy` as an `Integer`; the Leios
    // build reads it as a `CoinPerByte` since cardano-ledger 09d00711f (pinned at 2db03976), a
    // `Word64`, whose reading has no exponent bound
    val path = List("refInputsCostPerMultiAssetPolicy")
    val n = value(dijkstra, path)
    val later = ReferenceBuild.Release11_2
    val plain = DijkstraGenesis.read(dijkstra)(using later)
    assert(plain.isRight)
    assertEquals(DijkstraGenesis.read(edit(dijkstra, path, spelled(n, 1024)))(using later), plain)
    assertEquals(DijkstraGenesis.read(edit(dijkstra, path, spelled(n, 1025)))(using earlier), plain)
    // the Leios build, with the recorded file's PlutusV4 model ([[RecordedDijkstraGenesis]])
    val leios = RecordedDijkstraGenesis.read(dijkstra)
    assert(leios.isRight)
    assertEquals(RecordedDijkstraGenesis.read(edit(dijkstra, path, spelled(n, 1025))), leios)
    assertEquals(
      DijkstraGenesis
        .read(edit(dijkstra, path, spelled(n, 1025)))(using later)
        .left
        .map(_.problem),
      Left(
        ConfigProblem.GenesisField(
          GenesisFile.Dijkstra,
          path.toVector,
          GenesisFieldError.Number(NumberError.ExponentBelowBound(Scientific(0, -1025)))
        )
      )
    )
  }
