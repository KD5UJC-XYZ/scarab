// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{Decoder, Json, JsonObject}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.crypto.bls.VoteScheme
import xyz.kd5ujc.scarab.crypto.pq.{
  PqCrypto,
  PqKesScheme,
  PqOpCerts,
  PqPlutusBuiltins,
  VrfParamsSeed
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The `pqCrypto` object of a Shelley genesis as Dingo's post-quantum prototype reads it
  * (`parsePQCryptoGenesis` and `parsePQLeiosVotes`, dingo 615343434b
  * `config/cardano/pq.go:24-37, 66-125`; `plutusBuiltins` since dingo 679bebd, `pq.go:38-41, 130`):
  * `{enabled, vrfParamsSeed, kes, leiosVotes, opcertReuse, plutusBuiltins}`, every field optional.
  * An absent or null object, or one not enabled, is no gate, and its other fields are then not
  * looked at beyond their JSON types. The Haskell builds have no such object and ignore the key.
  *
  * A key is found as Go's `encoding/json` finds a struct field (go 1.27.4
  * `src/encoding/json/decode.go:699-702`: the exact name, else the name under `foldName`,
  * `fold.go:14-51`), so `Enabled` and `PQCRYPTO` are the keys too. Go writes every matching key of
  * an object into the one field, in the file's order; this reader does not see that order, so an
  * object with more than one key that matches a name is refused ([[Error.RepeatedKey]]). A key
  * repeated in the same spelling is collapsed before this reader, the first kept, where Go keeps
  * the last.
  */
object GenesisPqCrypto:
  enum Error extends DomainError:
    /** `vrfParamsSeed` is not the hex of 32 bytes (`pq.go:104-110`). */
    case VrfParamsSeed(value: String)

    /** `kes` names no scheme Dingo knows (`parsePQKES`, `pq.go:45-61`; dingo 8fcc6221c
      * `pq.go:48-67`).
      */
    case UnknownKes(value: String)

    /** `leiosVotes` names no scheme Dingo knows (`parsePQLeiosVotes`, dingo 679bebd
      * `config/cardano/pq.go:79-101`).
      */
    case UnknownLeiosVotes(value: String)

    /** More than one key of an object is `key` to Go, which then takes the last in the file. */
    case RepeatedKey(key: Key, spellings: Vector[String])

    def message: String = this match
      case VrfParamsSeed(_)     => "pqCrypto vrfParamsSeed must be 32 hex-encoded bytes"
      case UnknownKes(v)        => s"pqCrypto kes \"$v\" is not supported"
      case UnknownLeiosVotes(v) => s"pqCrypto leiosVotes \"$v\" is not supported"
      case RepeatedKey(k, spellings) =>
        s"the genesis spells the key ${k.name} more than once: ${spellings.mkString(", ")}"

  /** The keys Dingo reads (`pq.go:28-37, 71, 97`; `plutusBuiltins`, dingo 679bebd `pq.go:38-41`).
    */
  enum Key(val name: String):
    case PqCrypto extends Key("pqCrypto")
    case Enabled extends Key("enabled")
    case VrfParamsSeed extends Key("vrfParamsSeed")
    case LeiosVotes extends Key("leiosVotes")
    case Kes extends Key("kes")
    case OpcertReuse extends Key("opcertReuse")
    case PlutusBuiltins extends Key("plutusBuiltins")

  private def failure(e: Error): ConfigError = ConfigError(ConfigProblem.GenesisPqCrypto(e))

  /** `foldName` (go 1.27.4 `src/encoding/json/fold.go:14-51`) for the comparison with a name of
    * ASCII letters: such a letter in upper case, and the two other runes whose simple case folding
    * reaches one, U+017F for `S` and U+212A for `K`.
    */
  private def folded(key: String): String = key.map { c =>
    if c >= 'a' && c <= 'z' then (c - 32).toChar
    else if c == '\u017f' then 'S'
    else if c == '\u212a' then 'K'
    else c
  }

  /** The value Go decodes into the field named `key`, if the object has one. */
  private def member(o: JsonObject, key: Key): Either[ConfigError, Option[Json]] =
    val name = folded(key.name)
    o.toVector.filter((k, _) => folded(k) == name) match
      case Vector()       => Right(None)
      case Vector((_, v)) => Right(Some(v))
      case several        => Left(failure(Error.RepeatedKey(key, several.map(_._1))))

  /** A field of the object in its Go type: absent and null are the type's zero value. */
  private def field[A: Decoder](o: JsonObject, key: Key, zero: A): Either[ConfigError, A] =
    member(o, key).flatMap(
      _.fold[Either[ConfigError, A]](Right(zero))(
        _.as[Option[A]].bimap(
          e => ConfigError(ConfigProblem.JsonField("genesis pqCrypto", key.name, e)),
          _.getOrElse(zero)
        )
      )
    )

  /** The gate of the network whose Shelley genesis is `shelley`, as the build reads it: the Leios
    * build reads the `pqCrypto` object ([[read]]); the other builds' genesis carries none, and they
    * ignore the key.
    */
  def of(shelley: Json)(using build: ReferenceBuild): Either[ConfigError, PqCrypto] = build match
    case ReferenceBuild.Leios                                    => read(shelley)
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Right(PqCrypto.Disabled)

  /** The gate of the network whose Shelley genesis is `shelley`. */
  def read(shelley: Json): Either[ConfigError, PqCrypto] = settings(shelley).map(_._1)

  /** The scheme of the Leios votes of the network whose Shelley genesis is `shelley`, as the build
    * reads it: FN-DSA-512 where the Leios build reads an enabled `pqCrypto` object whose
    * `leiosVotes` is `"fn-dsa-512"`, else BLS (`parsePQLeiosVotes`, dingo 679bebd
    * `config/cardano/pq.go:79-101`: the zero value, BLS, unless the object is enabled).
    */
  def voteScheme(shelley: Json)(using build: ReferenceBuild): Either[ConfigError, VoteScheme] =
    build match
      case ReferenceBuild.Leios                                    => settings(shelley).map(_._2)
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Right(VoteScheme.Bls)

  /** The gate and the vote scheme of the network whose Shelley genesis is `shelley`. */
  private def settings(shelley: Json): Either[ConfigError, (PqCrypto, VoteScheme)] =
    shelley.asObject
      .fold[Either[ConfigError, Option[Json]]](Right(None))(member(_, Key.PqCrypto))
      .flatMap(
        _.filterNot(_.isNull).fold[Either[ConfigError, (PqCrypto, VoteScheme)]](
          Right((PqCrypto.Disabled, VoteScheme.Bls))
        ) { value =>
          for
            o <- value
              .as[JsonObject]
              .leftMap(e => ConfigError(ConfigProblem.JsonField("genesis", Key.PqCrypto.name, e)))
            enabled <- field(o, Key.Enabled, false)
            seed <- field(o, Key.VrfParamsSeed, "")
            votes <- field(o, Key.LeiosVotes, "")
            kes <- field(o, Key.Kes, "")
            reuse <- field(o, Key.OpcertReuse, false)
            builtins <- field(o, Key.PlutusBuiltins, false)
            gate <-
              if enabled then enabledGate(seed, kes, votes, reuse, builtins)
              else Right((PqCrypto.Disabled, VoteScheme.Bls))
          yield gate
        }
      )

  private def enabledGate(
      seed: String,
      kes: String,
      votes: String,
      reuse: Boolean,
      builtins: Boolean
  ): Either[ConfigError, (PqCrypto, VoteScheme)] =
    for
      seedBytes <- Bytes
        .fromHex(seed)
        .toOption
        .flatMap(VrfParamsSeed.fromBytes)
        .toRight(failure(Error.VrfParamsSeed(seed)))
      // the ML-DSA-44 schemes are dingo 8fcc6221c's (`pq.go:40-67`)
      scheme <- kes match
        case "" | "sum6-fn-dsa-512"           => Right(PqKesScheme.Sum6FnDsa512)
        case "hashed-compact-sum6-fn-dsa-512" => Right(PqKesScheme.HashedCompactSum6FnDsa512)
        case "sum6-ml-dsa-44"                 => Right(PqKesScheme.Sum6MlDsa44)
        case "hashed-compact-sum6-ml-dsa-44"  => Right(PqKesScheme.HashedCompactSum6MlDsa44)
        case other                            => Left(failure(Error.UnknownKes(other)))
      voteScheme <- votes match
        case ""           => Right(VoteScheme.Bls)
        case "fn-dsa-512" => Right(VoteScheme.FnDsa512)
        case other        => Left(failure(Error.UnknownLeiosVotes(other)))
    yield (
      PqCrypto.Enabled(
        seedBytes,
        scheme,
        if reuse then PqOpCerts.Reused else PqOpCerts.InEveryHeader,
        if builtins then PqPlutusBuiltins.Cip0206 else PqPlutusBuiltins.Closed
      ),
      voteScheme
    )
