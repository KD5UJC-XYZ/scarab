// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.data.NonEmptyList
import xyz.kd5ujc.scarab.ledger.json.JsonKey

/** cardano-config 2.2.3.0 `ConfigWarning` (`src/Cardano/Configuration/File/Lint.hs:26-57`), and the
  * one 5.0.0.0 adds, the warnings reading a configuration returns rather than raises; [[message]]
  * is `renderConfigWarning` (`61-90`). cardano-node 11.2.4 traces each at start, after
  * `cardano-config: ` (`CardanoConfigResolve.hs:210-213`, at cardano-node 11.2.4).
  *
  * Resolution's `ConsistencyWarning` s, whose text is a check's description or the gRPC TLS
  * downgrade's, are [[CheckFailed]] and [[GrpcTlsDowngrade]].
  */
enum ConfigWarning:
  /** Keys at the `Configuration` level that no parser recognises (`checkUnknownKeys`, which raises
    * the warning only for a non-empty list).
    */
  case UnrecognisedKeys(keys: NonEmptyList[JsonKey])

  /** A document at the current version that migrating still changed. */
  case MigratedToCurrentFormat

  /** A document at an older format version, migrated to the current one in memory. */
  case OutdatedFormatVersion(declared: Long, current: Long)

  /** Both the old and the current name of a renamed field at one level: the current one is kept. */
  case RenamedKeyCollision(old: JsonKey, current: JsonKey)

  /** A key both beside `Configuration` and inside it: the one inside is kept. */
  case EnvelopeKeyCollision(key: JsonKey)

  /** A flat key whose section states it too (`Lint.hs:52-56` at cardano-config a0a47d43, format 5):
    * the one in the section is kept.
    */
  case SectionKeyCollision(section: JsonKey, key: JsonKey)

  /** `ConsistencyWarning` of a check of severity `CheckWarning` that failed (`runConfigChecks`). */
  case CheckFailed(check: Resolve.ConfigCheck)

  /** `ConsistencyWarning` of `grpcTlsDowngradeWarning`. */
  case GrpcTlsDowngrade

  def message: String = this match
    case CheckFailed(check) => check.description
    case GrpcTlsDowngrade =>
      "the command line replaces the gRPC endpoint the configuration file sets, and the file's " +
        "endpoint served TLS while the command line's does not, so the certificate and private key " +
        "are dropped and the server listens in plaintext. Pass --grpc-tls-certificate and " +
        "--grpc-tls-private-key alongside the endpoint flags to keep TLS"
    case UnrecognisedKeys(keys) =>
      s"unrecognised configuration key(s): ${keys.toList.map(_.text.asString).mkString(", ")} (ignored)"
    case MigratedToCurrentFormat =>
      "the configuration was not in the current canonical format; it was migrated before parsing " +
        "(run `cardano-config migrate` to update the file)"
    case OutdatedFormatVersion(declared, current) =>
      s"the configuration is format version $declared, and this cardano-config writes version " +
        s"$current. It was migrated in memory (run `cardano-config migrate` to update the file)"
    case RenamedKeyCollision(old, current) =>
      val (o, c) = (old.text.asString, current.text.asString)
      s"""both the old key "$o" and its current name "$c" are present; keeping "$c" and dropping "$o""""
    case EnvelopeKeyCollision(key) =>
      s"""the key "${key.text.asString}" appears both at the top level and inside Configuration; """ +
        "keeping the value inside Configuration"
    case SectionKeyCollision(section, key) =>
      val (s, k) = (section.text.asString, key.text.asString)
      s"""the key "$k" appears both on its own and inside the $s section; keeping the value inside $s"""
