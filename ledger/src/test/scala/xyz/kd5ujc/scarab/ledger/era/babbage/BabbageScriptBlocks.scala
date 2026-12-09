// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

import cats.Id
import java.nio.file.{Files, Path}
import munit.Assertions
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Value}
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.TestLedger.Key
import xyz.kd5ujc.scarab.ledger.TxIn
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayImp
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.{hex, node}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraImpBatch as B
import xyz.kd5ujc.scarab.ledger.era.rules.{BabbageBlockRun, BbodyEnv, ShelleyBbodyState}
import xyz.kd5ujc.scarab.ledger.state.{
  Babbage,
  BlocksMade,
  Build,
  ChainAccountState,
  Coin,
  LedgerState
}
import xyz.kd5ujc.scarab.plutus.{PlutusLanguage, ScarabEvaluator, ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** Babbage blocks of script transactions at protocol version 8, built in Babbage's forms (untagged
  * sets, array-form redeemers, the script integrity hash over the era's language views), on the
  * recorded Babbage block of `fixtures/eras` as their header's template, and run by Babbage's era
  * run as the node applies Babbage blocks ([[BabbageBlockRun]]).
  */
object BabbageScriptBlocks extends Assertions:
  private def ok[A](e: Either[?, A]): A = e.fold(x => fail(s"$x"), identity)

  val major = 8
  private val layout = StateLayout.Node11_1

  /** The first recorded Babbage block of `fixtures/eras`: its bytes, its body replaced. */
  lazy val plain: Bytes =
    Files
      .readAllLines(Path.of("fixtures/eras/blocks.hex"))
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(hex)
      .find(raw =>
        ConwayImp
          .items(node(raw))
          .headOption
          .exists(_.value match
            case Value.UInt(tag) => tag == 6
            case _               => false)
      )
      .getOrElse(fail("no Babbage block"))

  /** A block of `txs` at version 8, the auxiliary data of a transaction at its index in
    * `auxiliary`.
    */
  def blockOf(txs: Vector[ConwayImp.Built], auxiliary: Map[Int, Bytes] = Map.empty): Bytes =
    ConwayImp.blockFrom(plain, major, txs, auxiliary = auxiliary)

  /** The parameters `stored` as Babbage's. */
  def params(stored: flat.ProtocolParams): PParams[Babbage] =
    PParams[Babbage](ok(BabbagePParams.fromStored(stored)))

  /** The ledger state of a new-epoch state of the parameters `stored` holding `funds`. */
  def state(stored: flat.ProtocolParams, funds: Map[TxIn, flat.TxOut]): LedgerState[Babbage] =
    Build.funded[Babbage](Build.nes[Babbage](0L, stored), funds).es.ls

  /** Babbage's era run of the block `raw` on `ls` with the parameters `pp`, its scripts run by
    * `evaluator` and decoded by `decoder`.
    */
  def program(
      raw: Bytes,
      ls: LedgerState[Babbage],
      pp: PParams[Babbage],
      evaluator: ScriptEvaluator[Id],
      decoder: ScriptDecoder[Id] = ScarabEvaluator.defaultDecoder,
      observing: Option[BabbageBlockRun.Observing] = None
  ): BabbageBlockRun.Body =
    BabbageBlockRun.program(
      ConwayImp.globals,
      BbodyEnv[Babbage](pp, ChainAccountState(Coin(0), Coin(0))),
      ok(AlonzoBlock.decodeBabbage(raw, layout)),
      ConwayImp.globals.systemStart,
      ConwayImp.horizon,
      ShelleyBbodyState[Babbage](ls, BlocksMade.empty),
      evaluator,
      flat.Verdicts.Direct,
      decoder,
      ConwayImp.slotToPosix,
      observing
    )

  /** The witness set's fields of Conway's witnesses `w` in Babbage's forms (plutus scripts by
    * language key, datums and array-form redeemers), without key witnesses.
    */
  def witnessFields(w: conway.ConwayTxWits): Vector[(Int, Node)] =
    val plutus = w.rep.scripts.values
      .collect { case s => s.rep }
      .collect { case AlonzoScriptRep.PlutusScript(p) => p }
      .groupBy(_.kind)
      .toVector
      .sortBy(_._1.ordinal)
      .map { (kind, ps) =>
        val lang = kind match
          case flat.ScriptKind.PlutusV1 => PlutusLanguage.V1
          case flat.ScriptKind.PlutusV2 => PlutusLanguage.V2
          case other                    => fail(s"not a Babbage Plutus script: $other")
        ConwayImp.witnessKeyOf(lang) -> B.arr(ps.toVector.map(p => B.bytes(p.binary))*)
      }
    val datums = Option
      .when(w.rep.datums.datums.nonEmpty)(
        4 -> B.arr(w.rep.datums.datums.values.toVector.map(d => node(d.originalBytes))*)
      )
      .toVector
    val redeemers = Option
      .when(w.rep.redeemers.entries.nonEmpty)(
        5 -> B.arr(
          w.rep.redeemers.entries.toVector.map { case (purpose, (data, units)) =>
            val (tag, ix) = purpose match
              case conway.ConwayPlutusPurpose.ConwaySpending(a)    => (0, a.ix.value)
              case conway.ConwayPlutusPurpose.ConwayMinting(a)     => (1, a.ix.value)
              case conway.ConwayPlutusPurpose.ConwayCertifying(a)  => (2, a.ix.value)
              case conway.ConwayPlutusPurpose.ConwayWithdrawing(a) => (3, a.ix.value)
              case conway.ConwayPlutusPurpose.ConwayVoting(a)      => (4, a.ix.value)
              case conway.ConwayPlutusPurpose.ConwayProposing(a)   => (5, a.ix.value)
            B.arr(
              B.uint(tag),
              B.uint(ix),
              node(data.originalBytes),
              B.arr(B.uint(units.mem), B.uint(units.steps))
            )
          }*
        )
      )
      .toVector
    (plutus ++ datums ++ redeemers).sortBy(_._1)

  /** A Babbage transaction of the body `fields` (field 11, the script integrity hash, computed here
    * over `languages`), its witnesses `more` and a signature by `key`, flagged `valid`.
    */
  def signed(
      fields: Vector[(Int, Node)],
      more: Vector[(Int, Node)],
      key: Key,
      pp: PParams[Babbage],
      languages: Set[PlutusLanguage],
      valid: Boolean
  ): ConwayImp.Built =
    def withHash(integrity: Bytes): ConwayImp.Built =
      val body = B.body((fields :+ (11 -> B.bytes(integrity))).sortBy(_._1)*)
      val wits = B.cmap(
        (Vector(
          B.uint(0) -> B.arr(B.arr(B.bytes(key.vkey), B.bytes(key.sign(B.id(body)))))
        ) ++ more.map((k, v) => B.uint(k) -> v))*
      )
      ConwayImp.Built(B.encode(body), B.encode(wits), valid)
    val draft = withHash(Bytes(Vector.fill(32)(0.toByte)))
    val tx = ok(
      BabbageTx.decode(flat.Block.Transaction(draft.body, draft.wits, None, valid), layout)
    )
    val integrity = ScriptIntegrity
      .mkScriptIntegrity[Babbage, TxLevel.Top](pp, tx, languages)(using
        EraTx.babbage,
        AlonzoEraPParams.babbage,
        EraTxWits.babbage,
        EraTx.babbage.bodyOf.top
      )
      .map(ScriptIntegrity.hashScriptIntegrity(_))
      .getOrElse(fail("no script integrity"))
    withHash(integrity)

  /** A block's bytes, the ledger state it is judged on and its parameters. */
  final case class Minted(raw: Bytes, state: LedgerState[Babbage], params: PParams[Babbage])

  /** A block at version 8 of two transactions, each spending a funded input of its own with
    * collateral of its own and minting what the recorded transaction `original` mints with the
    * scripts and redeemers of `recorded` (its flat reading), flagged `valid`, signed by a key of
    * its own, the auxiliary data of each transaction at its index in `auxiliary` (its hash in its
    * body); on the ledger state that holds their inputs, with the parameters `stored`.
    */
  def minting(
      original: Bytes,
      recorded: conway.ConwayTx,
      stored: flat.ProtocolParams,
      valid: Boolean,
      auxiliary: Map[Int, Bytes] = Map.empty
  ): Minted =
    val pp = params(stored)
    val key = flat.TestLedger.key(0x3b.toByte)
    val fields = node(original).value match
      case Value.Arr(Vector(b, _, _, _)) =>
        node(b.original).value match
          case Value.Map(entries) => entries
          case other              => fail(s"not a map: $other")
      case other => fail(s"not a transaction: $other")
    val mint = fields
      .collectFirst { case (k, v) if k.value == Value.UInt(9) => v }
      .getOrElse(fail("no mint"))
    val funds = Vector.tabulate(4)(i => TxIn(Bytes(Vector.fill(32)((i + 11).toByte)), 0))
    val languages = recorded.wits.rep.scripts.values.toVector
      .map(_.rep)
      .collect { case AlonzoScriptRep.PlutusScript(p) =>
        p.kind match
          case flat.ScriptKind.PlutusV1 => PlutusLanguage.V1
          case flat.ScriptKind.PlutusV2 => PlutusLanguage.V2
          case other                    => fail(s"not a Babbage Plutus script: $other")
      }
      .toSet
    val txs = Vector.tabulate(2) { index =>
      signed(
        Vector(
          0 -> B.arr(ConwayImp.inNode(funds(index * 2))),
          1 -> B.arr(B.arr(B.bytes(B.keyAddress(key)), B.arr(B.uint(9000000), mint))),
          2 -> B.uint(1000000),
          9 -> mint,
          13 -> B.arr(ConwayImp.inNode(funds(index * 2 + 1)))
        ) ++ auxiliary
          .get(index)
          .map(a => 7 -> B.bytes(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(a))),
        witnessFields(recorded.wits),
        key,
        pp,
        languages,
        valid
      )
    }
    Minted(
      blockOf(txs, auxiliary),
      state(stored, funds.map(_ -> flat.TestLedger.out(key.address(), 10000000)).toMap),
      pp
    )
