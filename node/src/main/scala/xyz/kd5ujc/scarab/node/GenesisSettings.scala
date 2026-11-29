// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.Json
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.network.genesis.LeakyBucket
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Node/Genesis.hs:90-190 at consensus 82ecba329 and Cardano/Node/Orphans.hs:48-59. These are
  * production defaults, rather than the older high-level design's 5,000-token example. Durations
  * retain the reference's picosecond precision at the policy boundary.
  */
final case class GenesisSettings(
    enableCSJ: Boolean = true,
    enableLoEAndGDD: Boolean = true,
    enableLoP: Boolean = true,
    blockFetchGracePicos: BigInt = 10 * GenesisSettings.PicosPerSecond,
    bucketCapacity: BigInt = 100000,
    bucketRate: Rational = Rational(500),
    jumpSlots: BigInt = 4320,
    gddIntervalPicos: BigInt = GenesisSettings.PicosPerSecond
):
  def bucket: LeakyBucket.Config =
    if enableLoP then LeakyBucket.Config(Rational(bucketCapacity), bucketRate)
    else LeakyBucket.Config.disabled

object GenesisSettings:
  val PicosPerSecond: BigInt = BigInt(10).pow(12)

  /** `FromJSON GenesisConfigFlags` (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Orphans.hs:48-58`, 11.2.1 `:49-59`, and b9c1dbea `:51-61`, the
    * Leios build), each key `.:?`, so absent or `null` is the default, read as the build's aeson
    * reads the field's type in `GenesisConfigFlags` (`Ouroboros/Consensus/Node/Genesis.hs:76-86`,
    * the same at ouroboros-consensus 82ecba32, 808e4005 and d91b3557): the flags `Bool`;
    * `BlockFetchGracePeriod` and `GDDRateLimit` a `DiffTime` ([[ConfigFields.diffTime]]);
    * `BucketCapacity` and `BucketRate` an `Integer` ([[ConfigFields.integer]]); `CSJJumpSize` a
    * `SlotNo`, whose `FromJSON` is `Word64` 's (cardano-base c1e1ed8d
    * `cardano-slotting/src/Cardano/Slotting/Slot.hs:44-47`, `parseBoundedIntegral`,
    * [[ConfigFields.word64]]). A number refused is `ConfigFieldError.Number` at the key.
    */
  def parse(value: Option[Json])(using ReferenceBuild): Either[ConfigError, GenesisSettings] =
    value match
      case None => Right(GenesisSettings())
      case Some(json) =>
        for
          fields <- ConfigFields.read("LowLevelGenesisOptions", json)
          csj <- fields.optional[Boolean]("EnableCSJ")
          density <- fields.optional[Boolean]("EnableLoEAndGDD")
          patience <- fields.optional[Boolean]("EnableLoP")
          grace <- fields.diffTime("BlockFetchGracePeriod")
          // Node/Genesis.hs:81–82,187–188 uses signed Integer fields. LeakyBucket.hs:319–326
          // (ouroboros-consensus 82ecba32) explicitly permits zero and negative rates; do not add a
          // stricter parser domain.
          capacity <- fields.integer("BucketCapacity")
          rate <- fields.integer("BucketRate")
          jump <- fields.word64("CSJJumpSize")
          interval <- fields.diffTime("GDDRateLimit")
        yield GenesisSettings(
          csj.getOrElse(true),
          density.getOrElse(true),
          patience.getOrElse(true),
          grace.fold(10 * PicosPerSecond)(_.toPicoseconds),
          capacity.getOrElse(BigInt(100000)),
          rate.fold(Rational(500))(Rational(_)),
          jump.fold(BigInt(4320))(_.toBigInt),
          interval.fold(PicosPerSecond)(_.toPicoseconds)
        )
