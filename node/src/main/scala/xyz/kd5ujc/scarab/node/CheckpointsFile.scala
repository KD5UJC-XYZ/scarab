// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import io.circe.Json
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.consensus.HeaderCheckpoints
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, FromJson, NumberError}

/** Cardano/Node/Protocol/Checkpoints.hs:56–114 at the pinned cardano-node 11.1.3. */
object CheckpointsFile:
  enum Problem extends DomainError:
    case DuplicateBlockNumbers(numbers: Set[BigInt])

    /** The `blockNo` of the checkpoint at `index`, which `FromJSON BlockNo` refuses. */
    case BlockNumber(index: Int, cause: NumberError)

    def message: String = this match
      case DuplicateBlockNumbers(numbers) =>
        s"duplicate checkpoints for block numbers ${numbers.toVector.sorted.mkString(", ")}"
      case BlockNumber(index, cause) => s"checkpoints[$index].blockNo: ${cause.message}"

  def parse(
      file: String,
      bytes: Array[Byte],
      expectedHash: Option[Bytes] = None
  ): Either[ConfigError, HeaderCheckpoints] =
    for
      _ <- expectedHash.traverse_ { expected =>
        val actual = Blake2b.hash256.hash(Bytes.fromArray(bytes))
        Either.cond(
          actual == expected,
          (),
          ConfigError(
            ConfigProblem.GenesisHashMismatch("Checkpoints", file, expected.hex, actual.hex)
          )
        )
      }
      // `Aeson.eitherDecodeStrict' content` (`Checkpoints.hs:73-75` at cardano-node 11.1.3, 11.2.4
      // and 2d43d1c5): aeson's grammar, the instance below, then the check for input after the value
      checkpoints <- AesonFile.decodeStrict(Bytes.fromArray(bytes))(checkpointsMap(file))(e =>
        ConfigError(ConfigProblem.AesonSyntax(file, e))
      )
    yield checkpoints

  // `instance FromJSON WrapCheckpointsMap` (`Checkpoints.hs:81-98` at cardano-node 11.1.3, 11.2.4 and 2d43d1c5)
  private def checkpointsMap(file: String)(json: Json): Either[ConfigError, HeaderCheckpoints] =
    def field[A: io.circe.Decoder](json: Json, name: String): Either[ConfigError, A] =
      json.hcursor.get[A](name).leftMap(e => ConfigError(ConfigProblem.JsonField(file, name, e)))
    for
      rows <- field[Vector[Json]](json, "checkpoints")
      entries <- rows.zipWithIndex.traverse { (row, index) =>
        for
          // `c .: "blockNo"`, a `BlockNo`, whose `FromJSON` is `Word64` 's (`parseBoundedIntegral`,
          // [[FromJson.word64]]): any notation of a whole number in range, the exponent wrapping as
          // aeson's machine `Int`, and a numeric string refused (cardano-node 11.1.3, 11.2.1,
          // b004fe0c and b9c1dbea `cardano-node/src/Cardano/Node/Protocol/Checkpoints.hs:81-89`;
          // `BlockNo`, `cardano-slotting/src/Cardano/Slotting/Block.hs:22-25` at cardano-base
          // 060819b5, 5813d211 and c1e1ed8d). Duplicates are of the number read, so `7` and `7.0`
          // are the same.
          written <- field[Json](row, "blockNo")
          number <- FromJson
            .word64(written)
            .bimap(
              e => ConfigError(ConfigProblem.Ancillary(Problem.BlockNumber(index, e))),
              _.toBigInt
            )
          text <- field[String](row, "hash")
          hash <- Bytes.fromHex(text).leftMap(e => ConfigError(ConfigProblem.Hex(e)))
          _ <- Either.cond(
            hash.size == 32,
            (),
            ConfigError(ConfigProblem.ByteLength("checkpoint hash", 32, hash.size))
          )
        yield number -> hash
      }
      duplicates = entries
        .groupMapReduce(_._1)(_ => 1)(_ + _)
        .collect {
          case (number, count) if count > 1 => number
        }
        .toSet
      _ <- Either.cond(
        duplicates.isEmpty,
        (),
        ConfigError(ConfigProblem.Ancillary(Problem.DuplicateBlockNumbers(duplicates)))
      )
    yield HeaderCheckpoints(entries.toMap)
