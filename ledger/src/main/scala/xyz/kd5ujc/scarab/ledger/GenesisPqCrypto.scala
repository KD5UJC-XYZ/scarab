// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{Decoder, Json}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.crypto.pq.{PqCrypto, VrfParamsSeed}

/** The `pqCrypto` object of a Shelley genesis as Dingo's post-quantum prototype reads it
  * (`parsePQCryptoGenesis` and `parsePQLeiosVotes`, dingo 91dbdeae33
  * `config/cardano/pq.go:24-37, 66-125`): `{enabled, vrfParamsSeed, kes, leiosVotes, opcertReuse}`,
  * every field optional. An absent or null object, or one not enabled, is no gate, and its other
  * fields are then not looked at beyond their JSON types. The Haskell builds have no such object
  * and ignore the key.
  *
  * Not as Go's `encoding/json` reads it: a key is matched in its exact case here.
  */
object GenesisPqCrypto:
  enum Error extends DomainError:
    /** `vrfParamsSeed` is not the hex of 32 bytes (`pq.go:104-110`). */
    case VrfParamsSeed(value: String)

    /** `kes` names no scheme Dingo knows (`parsePQKES`, `pq.go:45-61`). */
    case UnknownKes(value: String)

    /** `leiosVotes` names no scheme Dingo knows (`pq.go:78-90`). */
    case UnknownLeiosVotes(value: String)

    /** A setting Dingo's prototype has and this node does not follow. */
    case Unsupported(setting: Setting)

    def message: String = this match
      case VrfParamsSeed(_)     => "pqCrypto vrfParamsSeed must be 32 hex-encoded bytes"
      case UnknownKes(v)        => s"pqCrypto kes \"$v\" is not supported"
      case UnknownLeiosVotes(v) => s"pqCrypto leiosVotes \"$v\" is not supported"
      case Unsupported(s)       => s"pqCrypto ${s.label} is not supported by this node"

  /** The settings of Dingo's prototype this node refuses at start. */
  enum Setting(val label: String):
    /** `kes: "hashed-compact-sum6-fn-dsa-512"` (`pq.go:40-43`). */
    case HashedCompactKes extends Setting("kes hashed-compact-sum6-fn-dsa-512")

    /** `leiosVotes: "fn-dsa-512"` (`pq.go:63-64`). */
    case FnDsaLeiosVotes extends Setting("leiosVotes fn-dsa-512")

    /** `opcertReuse: true` (`pq.go:36`). */
    case OpcertReuse extends Setting("opcertReuse")

  private def failure(e: Error): ConfigError = ConfigError(ConfigProblem.GenesisPqCrypto(e))

  /** A field of the object in its Go type: absent and null are the type's zero value. */
  private def field[A: Decoder](
      c: io.circe.ACursor,
      name: String,
      zero: A
  ): Either[ConfigError, A] =
    c.downField(name)
      .as[Option[A]]
      .bimap(
        e => ConfigError(ConfigProblem.JsonField("genesis pqCrypto", name, e)),
        _.getOrElse(zero)
      )

  /** The gate of the network whose Shelley genesis is `shelley`. */
  def read(shelley: Json): Either[ConfigError, PqCrypto] =
    val c = shelley.hcursor.downField("pqCrypto")
    c.focus.filterNot(_.isNull).fold[Either[ConfigError, PqCrypto]](Right(PqCrypto.Disabled)) { _ =>
      for
        enabled <- field(c, "enabled", false)
        seed <- field(c, "vrfParamsSeed", "")
        votes <- field(c, "leiosVotes", "")
        kes <- field(c, "kes", "")
        reuse <- field(c, "opcertReuse", false)
        gate <- if enabled then enabledGate(seed, kes, votes, reuse) else Right(PqCrypto.Disabled)
      yield gate
    }

  private def enabledGate(
      seed: String,
      kes: String,
      votes: String,
      reuse: Boolean
  ): Either[ConfigError, PqCrypto] =
    for
      seedBytes <- Bytes
        .fromHex(seed)
        .toOption
        .flatMap(VrfParamsSeed.fromBytes)
        .toRight(failure(Error.VrfParamsSeed(seed)))
      _ <- kes match
        case "" | "sum6-fn-dsa-512" => Right(())
        case "hashed-compact-sum6-fn-dsa-512" =>
          Left(failure(Error.Unsupported(Setting.HashedCompactKes)))
        case other => Left(failure(Error.UnknownKes(other)))
      _ <- votes match
        case ""           => Right(())
        case "fn-dsa-512" => Left(failure(Error.Unsupported(Setting.FnDsaLeiosVotes)))
        case other        => Left(failure(Error.UnknownLeiosVotes(other)))
      _ <- Either.cond(!reuse, (), failure(Error.Unsupported(Setting.OpcertReuse)))
    yield PqCrypto.Enabled(seedBytes)
