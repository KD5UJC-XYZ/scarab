// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Block,
  Horizon,
  PlutusCase,
  PosixClock,
  ProtocolParams,
  TestLedger,
  Tx as FlatTx,
  TxEnv,
  TxIn,
  TxOut as FlatTxOut,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Build,
  NewEpochState,
  ShelleyBasedEra,
  ShelleyCertState,
  SlotNo,
  UTxOState,
  UtxoTables
}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.mempool.LocalSubmission
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.{Family, RefusalEra}
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}

/** The recorded Alonzo transactions the era rules of UTXO and UTXOS are held to the flat rules and
  * the reference on (`AlonzoUtxosSuite`, `AlonzoUtxoSuite`), each read both ways with the state it
  * is judged on:
  *
  *   - the 10 Alonzo submissions of `fixtures/reference/v1-context` (protocol 5 and 6), each with
  *     the outputs it spends and puts up as collateral, and the reference's verdict;
  *   - the 13 Alonzo cases of the refusal corpora, each with the reference's state ticked to the
  *     slot it was judged at and its UTxO set, and the reference's refusal.
  *
  * Neither corpus places its slot past an era history's horizon, so each is judged with one era
  * from the start that never ends ([[BabbageRecorded.covering]]); the forecast-horizon corpus's
  * cases carry the era history of their cluster (`AlonzoUtxoSuite`).
  */
object AlonzoRecorded extends munit.Assertions:
  given ShelleyBasedEra[Alonzo] = ShelleyBasedEra.SAlonzo

  def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  /** A transaction both ways, with the state and parameters it is judged on, the clock its scripts'
    * contexts are given and the era history UTXO's forecast is checked against.
    */
  final case class Judged(
      name: String,
      flat: FlatTx,
      typed: AlonzoTx,
      known: Map[TxIn, FlatTxOut],
      pp: ProtocolParams,
      cert: ShelleyCertState,
      state: UTxOState[Alonzo],
      globals: Globals,
      slot: BigInt,
      clock: PosixClock,
      epochInfo: Horizon
  ):
    /** The flat rules' environment at `slot`, of the same geometry the era rules ask (`Globals`).
      */
    def ctx: TxEnv =
      val epoch = globals.epochOf(slot)
      TestLedger.env.copy(
        slot = slot,
        epoch = epoch,
        network = globals.networkId.wire,
        firstSlotNextEpoch = globals.firstSlot(epoch + 1),
        stabilityWindow = globals.stabilityWindow,
        updateQuorum = globals.quorum,
        clock = Some(clock)
      )

  // ---- the recorded V1-context submissions

  final case class Verdict(accepted: Boolean, text: String)

  lazy val v1: Vector[(PlutusCase, Verdict)] =
    Vector("alonzo-pv5", "alonzo-pv6").flatMap { name =>
      val path = Path.of(s"fixtures/reference/v1-context/$name.json")
      if !Files.isRegularFile(path) then fail(s"missing committed fixture $path")
      right(name)(parse(Files.readString(path))).asArray
        .getOrElse(fail(s"$name: not an array"))
        .map { j =>
          val reference = j.hcursor.downField("reference")
          PlutusCase.fromJson(j) -> Verdict(
            right("accepted")(reference.get[Boolean]("accepted")),
            right("error")(reference.get[String]("error"))
          )
        }
    }

  def v1Judged(c: PlutusCase): Judged =
    val witnesses = c.tx.witnesses.raw.getOrElse(fail(s"${c.name}: no witness bytes"))
    val parts = Block.Transaction(c.tx.body.raw, witnesses, c.tx.auxiliary, c.tx.isValid)
    val known = c.spent ++ c.references ++ c.collateral
    val nes: NewEpochState[Alonzo] = Build.funded(Build.nes[Alonzo](5, c.params), known)
    val ls = nes.es.ls
    Judged(
      c.name,
      c.tx,
      right(s"${c.name} typed")(AlonzoTx.decode(parts, StateLayout.Node11_1)),
      known,
      c.params,
      ls.cert,
      ls.utxo,
      TestLedger.globals,
      TestLedger.env.slot,
      TestLedger.env.clock.getOrElse(fail("no clock")),
      BabbageRecorded.covering(TestLedger.globals)
    )

  def caseNamed(name: String): PlutusCase =
    v1.map(_._1).find(_.name == name).getOrElse(fail(s"no case $name"))

  // ---- the refusal corpora's Alonzo cases, with their recorded states

  /** A recorded case: its judgment both ways and the reference's reason. */
  final case class Refused(judged: Judged, reason: Bytes, families: Vector[Family])

  lazy val refusals: Vector[Refused] =
    val loaded = right("the refusal corpus")(
      ReferenceRefusalSuite.load(Path.of("fixtures/reference/refusals"))
    )
    loaded.corpora.filter(_.era == RefusalEra.Alonzo).flatMap { c =>
      val setup = right(s"${c.path} genesis")(
        NodeSetup.fromFiles(c.build)(name => c.genesis.get(name).map(_.toArray))
      )
      val globals = Globals(setup.globals, setup.geometry)
      val codecs = right(s"${c.path} layout")(ReferenceRefusalSuite.stateCodecs(c.build))
      c.cases.map { rc =>
        val what = s"${c.path}/${rc.label}"
        val nes = right(s"$what state")(
          codecs.newEpochState[Alonzo].decodeBytes(c.states(rc.state), HaskellState.limits)
        )
        val known = right(s"$what UTxO")(UtxoCodecs.utxo.decodeBytes(c.utxos(rc.utxo)))
        val funded = NewEpochState
          .ledger[Alonzo]
          .modify(ls =>
            ls.copy[Alonzo](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(known))))
          )(nes)
        val slot = rc.tipSlot + 1
        val ticked = right(s"$what tick")(
          Sts(Tick.sts[Alonzo])(globals, (), funded, right("slot")(SlotNo.fromBigInt(slot)))
        )
        val ls = ticked.es.ls
        val bytes = right(s"$what item")(LocalSubmission.unwrap(rc.item)).raw
        Refused(
          Judged(
            what,
            right(s"$what flat")(FlatTx.fromEnvelope(bytes, ProtocolEra.Alonzo)),
            right(s"$what typed")(AlonzoTx.fromEnvelope(bytes, StateLayout.Node11_1)),
            known,
            ls.utxo.gov.curPParams,
            ls.cert,
            ls.utxo,
            globals,
            slot,
            PosixClock.Total(_ * 1000),
            BabbageRecorded.covering(globals)
          ),
          rc.reason,
          rc.families
        )
      }
    }
