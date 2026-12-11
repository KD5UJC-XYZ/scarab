// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.dijkstra

import io.circe.Json
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Dijkstra genesis of a network recorded before the re-cut rc-2026w49: the public Leios
  * testnet up to that release, the recorded Leios states and the Dijkstra devnet. Their PlutusV4
  * cost model has the 251 parameters of the builds that made them (`costModelInitParamCount
  * PlutusV4`, `CostModels.hs:234-242` at cardano-ledger cf400247), and their chains, states and
  * script integrity hashes were made with those values; the Leios build reads 369 since
  * cardano-ledger fa5547e6 (`CostModels.hs:234-242`) and refuses such a file. Their multi-asset fee
  * is under its old name, `refInputsCostPerMultiAssetPolicy`, which the builds that made them read
  * as a `CoinPerByte` when the new name is absent (`Dijkstra/PParams.hs:468-470`, cardano-ledger
  * 2db03976); the Leios build reads the new name alone since cardano-ledger cf400247
  * (`Dijkstra/PParams.hs:467`).
  *
  * [[read]] reads such a file as the Leios build reads every other field, and keeps the recorded
  * model: the model is extended to 369 parameters for the reading and given back as recorded, and a
  * fee under the old name alone is read under the new one. A file whose model has another length is
  * read with its model as it is.
  */
object RecordedDijkstraGenesis:
  /** The number of PlutusV4 parameters of the recorded networks. */
  val recordedCount: Int = 251

  /** The number the Leios build reads (cardano-ledger fa5547e6). */
  val leiosCount: Int = 369

  def read(json: Json): Either[ConfigError, DijkstraGenesis] =
    given ReferenceBuild = ReferenceBuild.Leios
    val fee = renamedFee(json)
    fee.hcursor
      .downField("plutusV4CostModel")
      .focus
      .flatMap(_.asArray)
      .filter(_.sizeIs == recordedCount)
      .fold(DijkstraGenesis.read(fee)) { model =>
        val extended = model.padTo(leiosCount, Json.fromInt(0))
        DijkstraGenesis
          .read(fee.mapObject(_.add("plutusV4CostModel", Json.fromValues(extended))))
          .map(g => g.copy(plutusV4CostModel = g.plutusV4CostModel.take(recordedCount)))
      }

  /** The old fee name's value under the new name, when the new name is absent. */
  def renamedFee(json: Json): Json =
    json.mapObject(o =>
      o("refInputsCostPerMultiAssetPolicy")
        .filter(_ => !o.contains("refInputsCostPerMultiAssetByte"))
        .fold(o)(fee =>
          o.remove("refInputsCostPerMultiAssetPolicy").add("refInputsCostPerMultiAssetByte", fee)
        )
    )
