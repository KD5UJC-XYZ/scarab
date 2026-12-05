// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoGenesis
import xyz.kd5ujc.scarab.ledger.rules.{NativeRules, Translate}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, FuturePParams, Mary}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, HaskellStateCodecs}

/** The translation of the recorded Haskell Mary state into Alonzo against the reference's own
  * recorded Alonzo state of the same chain (`fixtures/haskell-state`: `mary-2308`, in the chain's
  * one Mary epoch, and `alonzo-3013`, in its first Alonzo epoch). The chain started in Byron, and
  * its Alonzo genesis is the cluster's (`fixtures/eras/genesis/alonzo-genesis.json`, the same file
  * every run of the cluster writes). The Mary epoch's parameters, upgraded with the genesis
  * (`upgradePParams`, cardano-ledger f649f975 `Alonzo/Translation.hs:64-65`), are the previous
  * parameters of the first Alonzo epoch, which NEWEPOCH moved there, and the upgrade of its
  * potential prediction their current parameters, which NEWEPOCH adopted. A Haskell Mary state
  * holds none of Alonzo's fields, so the flat step this replaced, which kept the record's and set
  * only the cost per word, gave no prices, units or cost models here.
  */
class MaryAlonzoRecordedSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Default

  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def at(n: Node, path: Int*): Node = path.foldLeft(n)((m, i) => items(m)(i))

  /** The new-epoch state of the current era of a recorded `state` file, and the era's index. */
  private def recorded(dir: String): (Int, Node) =
    val path = s"fixtures/haskell-state/$dir/state"
    val root =
      right("CBOR")(Cbor.decode(Bytes.wrap(Files.readAllBytes(Path.of(path))), HaskellState.limits))
    val telescope = items(at(root, 1, 0))
    val index = telescope.size - 1
    (index, at(root, 1, 0, index, 1, 1, 1))

  test("the recorded Mary parameters, upgraded with the Alonzo genesis, are the reference's") {
    val (maryIndex, maryNode) = recorded("mary-2308")
    val (alonzoIndex, alonzoNode) = recorded("alonzo-3013")
    assertEquals((maryIndex, alonzoIndex), (3, 4))
    val mary = right("Mary")(HaskellStateCodecs.newEpochState[Mary].decode(maryNode))
    val alonzo = right("Alonzo")(HaskellStateCodecs.newEpochState[Alonzo].decode(alonzoNode))
    val genesis = right("genesis")(
      parser.parse(Files.readString(Path.of("fixtures/eras/genesis/alonzo-genesis.json")))
    )
    val upgrade = right("upgrade")(AlonzoGenesis.upgrade(genesis))
    val globals = NativeRules.globals(NativeRules.ledgerGlobals.copy(alonzo = upgrade))
    val translated = right("translation")(Translate.maryToAlonzo(globals, mary))
    val reference = alonzo.es.ls.utxo.gov.prevPParams
    val maryGov = mary.es.ls.utxo.gov
    val gov = translated.es.ls.utxo.gov
    assertEquals(gov.curPParams, reference)
    // the genesis's PlutusV1 cost model only, not the one its `extraConfig` injects
    assertEquals(reference.costModels.keySet, Set(0))
    // each record is its own Mary record's upgrade: the Mary state holds three that differ (the
    // previous at protocol 3.0, the current at 4.0, a potential prediction at 5.0), each keeping its
    // Mary fields but the minimum UTxO value and taking Alonzo's that the reference recorded
    def upgraded(p: xyz.kd5ujc.scarab.ledger.ProtocolParams) =
      p.copy(
        minUTxOValue = 0,
        coinsPerUTxOWord = reference.coinsPerUTxOWord,
        costModels = reference.costModels,
        priceMem = reference.priceMem,
        priceSteps = reference.priceSteps,
        maxTxExUnits = reference.maxTxExUnits,
        maxBlockExUnits = reference.maxBlockExUnits,
        maxValueSize = reference.maxValueSize,
        collateralPercentage = reference.collateralPercentage,
        maxCollateralInputs = reference.maxCollateralInputs
      )
    val prediction = maryGov.futurePParams match
      case FuturePParams.PotentialPParamsUpdate(Some(p)) => p
      case other => fail(s"not a potential prediction: $other")
    assertEquals(
      Vector(maryGov.prevPParams, maryGov.curPParams, prediction).map(_.protocolMajor),
      Vector(BigInt(3), BigInt(4), BigInt(5))
    )
    assertEquals(gov.prevPParams, upgraded(maryGov.prevPParams))
    assertEquals(gov.curPParams, upgraded(maryGov.curPParams))
    // the prediction stays a potential one, upgraded; NEWEPOCH adopted it as the reference's
    // current parameters of the first Alonzo epoch
    assertEquals(
      gov.futurePParams,
      FuturePParams.PotentialPParamsUpdate(Some(upgraded(prediction)))
    )
    assertEquals(upgraded(prediction), alonzo.es.ls.utxo.gov.curPParams)
  }
