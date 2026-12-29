// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import xyz.kd5ujc.scarab.ledger.json.NativeJson.RepeatedKey
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The format of the configuration document a cardano-config release writes, and reads every
  * earlier one as (`currentFormatVersion`, `Schema.hs:372-373` at 6ab54503 and `:360-361` at
  * a0a47d43). Formats 3 and 4 are those of cardano-config 3 and 4, which no reference build of the
  * node links; format 5's reader migrates a document in them as it does one in format 2.
  */
enum ConfigFormat(val version: Long, val build: ReferenceBuild):
  /** cardano-config 2.2.3.0 (6ab54503), which cardano-node 11.2.4 links. */
  case V2 extends ConfigFormat(2, ReferenceBuild.Release11_2)

  /** cardano-config 5.0.0.0 (a0a47d43), which cardano-node 12.0.0 links. */
  case V5 extends ConfigFormat(5, ReferenceBuild.Release12_0)

  /** `schemaId "config.schema.json"` at the version's tag (`Schema.hs:412-422` at 6ab54503,
    * `:402-412` at a0a47d43).
    */
  def schemaId: String =
    s"https://raw.githubusercontent.com/IntersectMBO/cardano-config/v$version/schemas/config.schema.json"

  /** Which value of a repeated key an envelope is read by, in every object of it. Format 5's reader
    * takes the last, as `Yaml.decodeEither'` does (`File/Merge.hs:47-64` at a0a47d43): yaml
    * 0.11.11.2's `parseM` inserts each member over the one before and only warns of it
    * (`Data/Yaml/Internal.hs:291-332`). Format 2's takes the first, where its reference, which
    * reads by the same library, takes the last (#1979).
    */
  def repeatedKey: RepeatedKey = this match
    case V2 => RepeatedKey.First
    case V5 => RepeatedKey.Last

object ConfigFormat:
  /** The format `build` 's node reads envelopes in, or none where it does not read them:
    * cardano-node 11.1.3 links no cardano-config, and the Leios build refuses an envelope
    * ([[xyz.kd5ujc.scarab.node.ConfigProblem.CardanoConfigEnvelope]]).
    */
  def of(build: ReferenceBuild): Option[ConfigFormat] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => None
    case ReferenceBuild.Release11_2                        => Some(V2)
    case ReferenceBuild.Release12_0                        => Some(V5)
