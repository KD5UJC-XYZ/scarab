// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.node.RecordedLeiosSetup
import cats.data.NonEmptyVector
import cats.syntax.all.*
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Block,
  CollectError as FlatCollectError,
  Horizon,
  PlutusCase,
  PlutusFailure,
  PosixClock,
  PpupFailure,
  PredicateFailure,
  ProtocolParams,
  RewardAccount,
  TestLedger,
  TranslationError,
  Tx as FlatTx,
  TxEnv,
  TxIn,
  TxOut as FlatTxOut,
  Utxo,
  UtxoFailure,
  UtxosFailure,
  UtxowFailure
}
import xyz.kd5ujc.scarab.ledger.era.babbage.{
  BabbageEraUTxO,
  BabbagePParams,
  BabbageTestKit,
  BabbageTx
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxo,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  FailureDescription,
  ShelleyPpupPredFailure,
  ShelleyUtxowPredFailure,
  TagMismatchDescription,
  UtxoContext,
  UtxoPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Coin,
  Babbage,
  Build,
  FlatView,
  NewEpochState,
  ShelleyBasedEra,
  ShelleyCertState,
  SlotNo,
  UTxOState,
  UtxoTables
}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.mempool.LocalSubmission
import xyz.kd5ujc.scarab.node.ntc.{PastHorizonReferenceSuite, ReferenceRefusalSuite}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.{Family, RefusalEra}
import xyz.kd5ujc.scarab.plutus.EvalRequest
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}

/** The recorded Babbage transactions the era rules of UTXO and UTXOS are held to the flat rules and
  * the reference on (`BabbageUtxosSuite`, `BabbageUtxoSuite`), each read both ways with the state
  * it is judged on:
  *
  *   - the 22 Babbage submissions of `fixtures/reference/v1-context` (protocol 7 and 8), each with
  *     the outputs it spends, references and puts up as collateral, and the reference's verdict;
  *   - the 32 Babbage cases of the refusal corpora, each with the reference's state ticked to the
  *     slot it was judged at and its UTxO set, and the reference's refusal.
  *
  * Neither corpus places its slot past an era history's horizon, so each is judged with one era
  * from the start that never ends ([[covering]]); the forecast-horizon corpora's cases carry the
  * era history of their cluster (`BabbageUtxoSuite`).
  */
object BabbageRecorded extends munit.Assertions:
  given ShelleyBasedEra[Babbage] = ShelleyBasedEra.SBabbage

  def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  def slotNo(n: BigInt): SlotNo = right(s"slot $n")(SlotNo.fromBigInt(n))

  def hex(s: String): Bytes = right(s)(Bytes.fromHex(s))

  /** One era from slot 0 at the geometry of `globals`, which never ends: every slot translates. */
  def covering(globals: Globals): Horizon =
    val g = globals.geometry
    val window = g.stabilityWindow.toBigInt
    Horizon(
      NonEmptyVector.one(
        Horizon.Era(
          Horizon.Edge(0, 0, 0),
          None,
          Horizon.Params(g.epochSize, g.slotLengthMillis, window, window)
        )
      )
    )

  /** A transaction both ways, with the state and parameters it is judged on, the clock its scripts'
    * contexts are given and the era history UTXO's forecast is checked against.
    */
  final case class Judged(
      name: String,
      flat: FlatTx,
      typed: BabbageTx,
      known: Map[TxIn, FlatTxOut],
      pp: ProtocolParams,
      cert: ShelleyCertState,
      state: UTxOState[Babbage],
      globals: Globals,
      slot: BigInt,
      clock: PosixClock,
      epochInfo: Horizon,
      account: ChainAccountState = ChainAccountState(Coin.zero, Coin.zero)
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
    Vector("babbage-pv7", "babbage-pv8").flatMap { name =>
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
    val nes: NewEpochState[Babbage] = Build.funded(Build.nes[Babbage](5, c.params), known)
    val ls = nes.es.ls
    Judged(
      c.name,
      c.tx,
      right(s"${c.name} typed")(BabbageTx.decode(parts, StateLayout.Node11_1)),
      known,
      c.params,
      ls.cert,
      ls.utxo,
      TestLedger.globals,
      TestLedger.env.slot,
      TestLedger.env.clock.getOrElse(fail("no clock")),
      covering(TestLedger.globals)
    )

  def caseNamed(name: String): PlutusCase =
    v1.map(_._1).find(_.name == name).getOrElse(fail(s"no case $name"))

  // ---- the refusal corpora's Babbage cases, with their recorded states

  /** A recorded case: its judgment both ways and the reference's reason. */
  final case class Refused(judged: Judged, reason: Bytes, families: Vector[Family])

  lazy val refusals: Vector[Refused] =
    val loaded = right("the refusal corpus")(
      ReferenceRefusalSuite.load(Path.of("fixtures/reference/refusals"))
    )
    loaded.corpora.filter(_.era == RefusalEra.Babbage).flatMap { c =>
      val setup = right(s"${c.path} genesis")(
        RecordedLeiosSetup.fromFiles(c.build)(name => c.genesis.get(name).map(_.toArray))
      )
      val globals = Globals(setup.globals, setup.geometry)
      val codecs = right(s"${c.path} layout")(ReferenceRefusalSuite.stateCodecs(c.build))
      c.cases.map { rc =>
        val what = s"${c.path}/${rc.label}"
        val nes = right(s"$what state")(
          codecs.newEpochState[Babbage].decodeBytes(c.states(rc.state), HaskellState.limits)
        )
        val known = right(s"$what UTxO")(UtxoCodecs.utxo.decodeBytes(c.utxos(rc.utxo)))
        val funded = NewEpochState
          .ledger[Babbage]
          .modify(ls =>
            ls.copy[Babbage](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(known))))
          )(nes)
        val slot = rc.tipSlot + 1
        val ticked = right(s"$what tick")(
          Sts(Tick.sts[Babbage])(globals, (), funded, right("slot")(SlotNo.fromBigInt(slot)))
        )
        val ls = ticked.es.ls
        val bytes = right(s"$what item")(LocalSubmission.unwrap(rc.item)).raw
        Refused(
          Judged(
            what,
            right(s"$what flat")(FlatTx.fromEnvelope(bytes, ProtocolEra.Babbage)),
            right(s"$what typed")(BabbageTx.fromEnvelope(bytes, StateLayout.Node11_1)),
            known,
            ls.utxo.gov.curPParams,
            ls.cert,
            ls.utxo,
            globals,
            slot,
            PosixClock.Total(_ * 1000),
            covering(globals),
            ticked.es.chainAccount
          ),
          rc.reason,
          rc.families
        )
      }
    }

  // ---- UTXOS's failures, compared as one type

  /** A failure to collect a script with its context, the purpose that has no redeemer by its tag
    * and index.
    */
  enum Collect:
    case NoRedeemer(tag: Int, ix: BigInt)
    case NoWitness(hash: Bytes)
    case NoCostModel(language: xyz.kd5ujc.scarab.plutus.PlutusLanguage)
    case BadTranslation(error: TranslationError)

  /** A purpose's tag and index, of the scripts the body needs (`getScriptsNeeded`) whose item it
    * names, as `BabbagePlutusContextRefusalsSuite` reads them.
    */
  def purposeIx(
      needed: Vector[AlonzoPlutusPurpose[AsIxItem, Babbage]],
      purpose: AlonzoPlutusPurpose[AsItem, Babbage]
  ): Collect.NoRedeemer =
    val p = needed
      .find(p =>
        EraScript.babbage.hoistPlutusPurpose[AsIxItem, AsItem](
          [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsItem(a)
        )(p) == purpose
      )
      .getOrElse(fail(s"$purpose is not needed"))
    val ix = EraScript.babbage
      .hoistPlutusPurpose[AsIxItem, AsIx]([ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsIx(a))(
        p
      )
    Collect.NoRedeemer(ix.tag, ix.ix.value)

  /** The era's failure to collect, as [[Collect]]. */
  def collectOf(needed: Vector[AlonzoPlutusPurpose[AsIxItem, Babbage]])(
      e: CollectError[Babbage]
  ): Collect = e match
    case CollectError.NoRedeemer(purpose) => purposeIx(needed, purpose)
    case CollectError.NoWitness(h)        => Collect.NoWitness(h)
    case CollectError.NoCostModel(l)      => Collect.NoCostModel(l)
    case CollectError.BadTranslation(e) =>
      Collect.BadTranslation(BabbageTestKit.flatContextError(e))

  /** The flat failure to collect, as [[Collect]]. */
  def flatCollectOf(e: FlatCollectError): Collect = e match
    case FlatCollectError.NoRedeemer(p)     => Collect.NoRedeemer(p.tag, BigInt(p.index))
    case FlatCollectError.NoWitness(h)      => Collect.NoWitness(h)
    case FlatCollectError.NoCostModel(l)    => Collect.NoCostModel(l)
    case FlatCollectError.BadTranslation(e) => Collect.BadTranslation(e)

  /** PPUP's failure as the flat failure, whose projection it is. */
  def flatPpupOf(f: ShelleyPpupPredFailure[Babbage]): PpupFailure = f match
    case ShelleyPpupPredFailure.NonGenesisUpdatePPUP(m) =>
      PpupFailure.NonGenesisUpdate(
        xyz.kd5ujc.scarab.ledger.Mismatch(m.supplied.map(_.bytes), m.expected.map(_.bytes))
      )
    case ShelleyPpupPredFailure.PPUpdateWrongEpoch(c, e, vp) =>
      PpupFailure.PPUpdateWrongEpoch(c.toBigInt, e.toBigInt, vp)
    case ShelleyPpupPredFailure.PVCannotFollowPPUP(pv) =>
      PpupFailure.PVCannotFollow(BigInt(pv.pvMajor.value), pv.pvMinor.value)

  /** The scripts the body of `j` needs, by their purpose's index and item. */
  def needed(j: Judged, utxo: UTxO[Babbage]): Vector[AlonzoPlutusPurpose[AsIxItem, Babbage]] =
    val t = EraTx.babbage
    EraUTxO.babbage
      .getScriptsNeeded[TxLevel.Top](utxo, t.body[TxLevel.Top](j.typed)(using t.bodyOf.top))(using
        t.bodyOf.top
      )
      .unAlonzoScriptsNeeded
      .map(_._1)

  // ---- UTXO's failures, compared as one type (`BabbageUtxoSuite`, `BabbageUtxowSuite`)

  /** A failure of UTXO: one with no script in it as the flat failure, whose projection it is;
    * UTXOS's collection and tag mismatches by their contents, each failing script by its cause and
    * request.
    */
  enum Seen:
    case Utxo(failure: UtxoFailure)
    case Collected(errors: List[Collect])
    case PassedUnexpectedly(flag: Boolean)
    case FailedUnexpectedly(flag: Boolean, failures: List[(EraUtxoRun.Cause, Option[EvalRequest])])

  val stored: StoredTxOut[Babbage] = StoredTxOut.babbage

  def mismatch[A, B](m: Mismatch[?, A])(f: A => B): xyz.kd5ujc.scarab.ledger.Mismatch[B] =
    xyz.kd5ujc.scarab.ledger.Mismatch(f(m.supplied), f(m.expected))

  def rewardAccount(a: xyz.kd5ujc.scarab.ledger.state.AccountAddress): RewardAccount =
    RewardAccount(a.networkId.wire, FlatView.credBack(a.id.credential))

  /** An era failure of UTXO as the flat failure it projects to, or the failure of UTXOS with a
    * script in it, which [[seenOf]] compares by its contents. Every constructor is named.
    */
  def flatUtxoOf(
      f: UtxoPredFailure[Babbage]
  ): Either[AlonzoUtxosPredFailure[Babbage], UtxoFailure] = f match
    case BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(a) => flatAlonzoOf(a)
    case BabbageUtxoPredFailure.IncorrectTotalCollateralField(provided, declared) =>
      Right(UtxoFailure.IncorrectTotalCollateralField(provided.value, declared.value))
    case BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO(outs) =>
      Right(
        UtxoFailure.BabbageOutputTooSmall(
          outs.toList.toVector.map((o, c) => (stored.toStored(o), c.value))
        )
      )
    case BabbageUtxoPredFailure.BabbageNonDisjointRefInputs(ins) =>
      Right(UtxoFailure.BabbageNonDisjointRefInputs(ins.toList.toVector))

  /** UTXOS's failure as UTXO's, matched on its own: a pattern nested inside `UtxosFailure` infers
    * an era of its own, at which PPUP's failure (a match type) does not reduce.
    */
  def flatUtxoOfUtxos(
      u: AlonzoUtxosPredFailure[Babbage]
  ): Either[AlonzoUtxosPredFailure[Babbage], UtxoFailure] = u match
    case AlonzoUtxosPredFailure.UpdateFailure(p) => Right(UtxoFailure.Update(flatPpupOf(p)))
    case other                                   => Left(other)

  def flatAlonzoOf(
      f: AlonzoUtxoPredFailure[Babbage]
  ): Either[AlonzoUtxosPredFailure[Babbage], UtxoFailure] = f match
    case AlonzoUtxoPredFailure.UtxosFailure(u) => flatUtxoOfUtxos(u)
    case other =>
      Right(other match
        case AlonzoUtxoPredFailure.BadInputsUTxO(ins) =>
          UtxoFailure.BadInputs(ins.toSortedSet.unsorted)
        case AlonzoUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slot) =>
          UtxoFailure.OutsideValidityInterval(vi.invalidBefore, vi.invalidHereafter, slot)
        case AlonzoUtxoPredFailure.MaxTxSizeUTxO(m) => UtxoFailure.MaxTxSize(mismatch(m)(identity))
        case AlonzoUtxoPredFailure.InputSetEmptyUTxO() => UtxoFailure.InputSetEmpty
        case AlonzoUtxoPredFailure.FeeTooSmallUTxO(m) =>
          UtxoFailure.FeeTooSmall(mismatch(m)(_.value))
        case AlonzoUtxoPredFailure.ValueNotConservedUTxO(m) =>
          UtxoFailure.ValueNotConserved(mismatch(m)(stored.storedValue))
        case AlonzoUtxoPredFailure.WrongNetwork(n, as) =>
          UtxoFailure.WrongNetwork(n.wire, as.toSortedSet.unsorted.map(_.raw))
        case AlonzoUtxoPredFailure.WrongNetworkWithdrawal(n, as) =>
          UtxoFailure.WrongNetworkWithdrawal(n.wire, as.toSortedSet.unsorted.map(rewardAccount))
        case AlonzoUtxoPredFailure.OutputTooSmallUTxO(outs) =>
          UtxoFailure.OutputTooSmall(outs.toList.toVector.map(stored.toStored))
        case AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(outs) =>
          UtxoFailure.OutputBootAddrAttrsTooBig(outs.toList.toVector.map(stored.toStored))
        case AlonzoUtxoPredFailure.OutputTooBigUTxO(outs) =>
          UtxoFailure.OutputTooBig(
            outs.toList.toVector.map((a, b, o) => (a, b, stored.toStored(o)))
          )
        case AlonzoUtxoPredFailure.InsufficientCollateral(balance, required) =>
          UtxoFailure.InsufficientCollateral(balance.value, required.value)
        case AlonzoUtxoPredFailure.ScriptsNotPaidUTxO(outs) =>
          UtxoFailure.ScriptsNotPaid(outs.toSortedMap.toMap.view.mapValues(stored.toStored).toMap)
        case AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(m) =>
          UtxoFailure.ExUnitsTooBig(mismatch(m)(identity))
        case AlonzoUtxoPredFailure.CollateralContainsNonADA(v) =>
          UtxoFailure.CollateralContainsNonAda(stored.storedValue(v))
        case AlonzoUtxoPredFailure.WrongNetworkInTxBody(m) =>
          UtxoFailure.WrongNetworkInTxBody(mismatch(m)(_.wire))
        case AlonzoUtxoPredFailure.OutsideForecast(slot) => UtxoFailure.OutsideForecast(slot)
        case AlonzoUtxoPredFailure.TooManyCollateralInputs(m) =>
          UtxoFailure.TooManyCollateralInputs(mismatch(m)(_.value.toInt))
        case AlonzoUtxoPredFailure.NoCollateralInputs() => UtxoFailure.NoCollateralInputs
        case AlonzoUtxoPredFailure.UtxosFailure(u) => fail(s"UTXOS's failure, matched above: $u"))

  def utxosSeenOf(
      needed: Vector[AlonzoPlutusPurpose[AsIxItem, Babbage]]
  )(u: AlonzoUtxosPredFailure[Babbage]): Seen = u match
    case AlonzoUtxosPredFailure.CollectErrors(es) =>
      Seen.Collected(es.toList.map(collectOf(needed)))
    case AlonzoUtxosPredFailure.ValidationTagMismatch(
          flag,
          TagMismatchDescription.PassedUnexpectedly
        ) =>
      Seen.PassedUnexpectedly(flag == IsPhase2Valid.Phase2Valid)
    case AlonzoUtxosPredFailure.ValidationTagMismatch(
          flag,
          TagMismatchDescription.FailedUnexpectedly(fs)
        ) =>
      Seen.FailedUnexpectedly(
        flag == IsPhase2Valid.Phase2Valid,
        fs.toList.map { case FailureDescription.PlutusFailure(cause, pwc) =>
          EraUtxoRun.cause(cause) -> Some(PlutusWithContext.evalRequest(pwc))
        }
      )
    case AlonzoUtxosPredFailure.UpdateFailure(p) => Seen.Utxo(UtxoFailure.Update(flatPpupOf(p)))

  def seenOf(needed: Vector[AlonzoPlutusPurpose[AsIxItem, Babbage]])(
      f: UtxoPredFailure[Babbage]
  ): Seen =
    flatUtxoOf(f).fold(utxosSeenOf(needed), Seen.Utxo(_))

  def flatSeenOf(f: PredicateFailure): Seen = f match
    case PredicateFailure.Utxow(UtxowFailure.Utxo(UtxoFailure.Utxos(u))) =>
      u match
        case UtxosFailure.CollectErrors(es) => Seen.Collected(es.toVector.toList.map(flatCollectOf))
        case UtxosFailure.ValidationTagMismatch(flag, None) => Seen.PassedUnexpectedly(flag)
        case UtxosFailure.ValidationTagMismatch(flag, Some(fs)) =>
          Seen.FailedUnexpectedly(flag, fs.toList.map(p => EraUtxoRun.cause(p.cause) -> p.request))
    case PredicateFailure.Utxow(UtxowFailure.Utxo(other)) => Seen.Utxo(other)
    case other                                            => fail(s"not a failure of UTXO: $other")

  /** An era failure of UTXO as the flat failure the node's refusal encoder writes, a script's
    * failure by its cause and request as the era encoder of Conway's failures projects it. A
    * missing redeemer, which the flat failure names by a purpose of its own, is not encoded here.
    */
  def flatOf(f: UtxoPredFailure[Babbage]): PredicateFailure =
    flatOfWith(p => fail(s"not encoded here: $p"))(f)

  /** [[flatOf]], a missing redeemer's purpose given its flat form by `purpose`. */
  def flatOfWith(purpose: AlonzoPlutusPurpose[AsItem, Babbage] => xyz.kd5ujc.scarab.ledger.Purpose)(
      f: UtxoPredFailure[Babbage]
  ): PredicateFailure =
    PredicateFailure.utxo(
      flatUtxoOf(f).fold(u => UtxoFailure.Utxos(flatUtxosOf(u, purpose)), identity)
    )

  def flatUtxosOf(
      u: AlonzoUtxosPredFailure[Babbage],
      purpose: AlonzoPlutusPurpose[AsItem, Babbage] => xyz.kd5ujc.scarab.ledger.Purpose
  ): UtxosFailure = u match
    case AlonzoUtxosPredFailure.ValidationTagMismatch(flag, description) =>
      UtxosFailure.ValidationTagMismatch(
        flag == IsPhase2Valid.Phase2Valid,
        description match
          case TagMismatchDescription.PassedUnexpectedly => None
          case TagMismatchDescription.FailedUnexpectedly(fs) =>
            Some(fs.toList.toVector.map { case FailureDescription.PlutusFailure(cause, pwc) =>
              PlutusFailure(cause, Bytes.empty, Some(PlutusWithContext.evalRequest(pwc)))
            })
      )
    case AlonzoUtxosPredFailure.CollectErrors(es) =>
      UtxosFailure.CollectErrors(es.toNev.map {
        case CollectError.BadTranslation(e) =>
          FlatCollectError.BadTranslation(BabbageTestKit.flatContextError(e))
        case CollectError.NoWitness(h)   => FlatCollectError.NoWitness(h)
        case CollectError.NoCostModel(l) => FlatCollectError.NoCostModel(l)
        case CollectError.NoRedeemer(p)  => FlatCollectError.NoRedeemer(purpose(p))
      })
    case AlonzoUtxosPredFailure.UpdateFailure(p) => fail(s"UTXO's own failure, not UTXOS's: $p")

  // ---- UTXOW's failures, compared as one type (`BabbageUtxowSuite`, `BabbageLedgerSuite`)

  /** A failure of UTXOW: UTXOW's own as the flat failure, UTXO's as `BabbageUtxoSuite` sees it. */
  enum WSeen:
    case Own(failure: UtxowFailure)
    case Utxo(seen: Seen)

  /** The flat purpose of a missing redeemer's in `j`, of the needed purpose whose item it is
    * ([[AlonzoPlutusPurpose.toStored]]).
    */
  def storedPurpose(j: Judged)(
      p: AlonzoPlutusPurpose[AsItem, Babbage]
  ): xyz.kd5ujc.scarab.ledger.Purpose =
    val toAsItem = EraScript.babbage.hoistPlutusPurpose[AsIxItem, AsItem](
      [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsItem(a)
    )
    needed(j, eraUtxo(j))
      .find(toAsItem(_) == p)
      .flatMap(AlonzoPlutusPurpose.toStored(_, eraUtxo(j)))
      .getOrElse(fail(s"${j.name}: $p is not a needed purpose with a flat form"))

  /** Shelley's failures of UTXOW as the flat failure, UTXO's apart. */
  def shelleyOf(
      f: ShelleyUtxowPredFailure[Babbage]
  ): Either[UtxoPredFailure[Babbage], UtxowFailure] = f match
    case ShelleyUtxowPredFailure.UtxoFailure(u) => Left(u)
    case other =>
      Right(other match
        case ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(ks) =>
          UtxowFailure.InvalidWitnesses(ks.toList.toVector)
        case ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(hs) =>
          UtxowFailure.MissingVKeyWitnesses(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(hs) =>
          UtxowFailure.MissingScriptWitnesses(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(hs) =>
          UtxowFailure.ScriptWitnessNotValidating(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(signers) =>
          UtxowFailure.MIRInsufficientGenesisSigs(signers)
        case ShelleyUtxowPredFailure.MissingTxBodyMetadataHash(h) =>
          UtxowFailure.MissingTxBodyMetadataHash(h)
        case ShelleyUtxowPredFailure.MissingTxMetadata(h) => UtxowFailure.MissingTxMetadata(h)
        case ShelleyUtxowPredFailure.ConflictingMetadataHash(m) =>
          UtxowFailure.ConflictingMetadataHash(mismatch(m)(identity))
        case ShelleyUtxowPredFailure.InvalidMetadata() => UtxowFailure.InvalidMetadata
        case ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(hs) =>
          UtxowFailure.ExtraneousScriptWitnesses(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.UtxoFailure(u) => fail(s"UTXO's failure, matched above: $u"))

  def alonzoOf(j: Judged)(
      f: AlonzoUtxowPredFailure[Babbage]
  ): Either[UtxoPredFailure[Babbage], UtxowFailure] = f match
    case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(s) => shelleyOf(s)
    case AlonzoUtxowPredFailure.MissingRedeemers(ps) =>
      Right(
        UtxowFailure.MissingRedeemers(ps.toList.toVector.map((p, h) => (storedPurpose(j)(p), h)))
      )
    case AlonzoUtxowPredFailure.MissingRequiredDatums(missing, received) =>
      Right(UtxowFailure.MissingRequiredDatums(missing.toSortedSet.unsorted, received))
    case AlonzoUtxowPredFailure.NotAllowedSupplementalDatums(unallowed, acceptable) =>
      Right(UtxowFailure.NotAllowedSupplementalDatums(unallowed.toSortedSet.unsorted, acceptable))
    case AlonzoUtxowPredFailure.PPViewHashesDontMatch(m) =>
      Right(UtxowFailure.PPViewHashesDontMatch(mismatch(m)(identity)))
    case AlonzoUtxowPredFailure.UnspendableUTxONoDatumHash(ins) =>
      Right(UtxowFailure.UnspendableUTxONoDatumHash(ins.toSortedSet.unsorted))
    case AlonzoUtxowPredFailure.ExtraRedeemers(ps) =>
      Right(UtxowFailure.ExtraRedeemers(ps.toList.toVector.map(p => (p.tag, p.ix.value))))
    case AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch(m, expected) =>
      Right(UtxowFailure.ScriptIntegrityHashMismatch(mismatch(m)(identity), expected))

  /** An era failure of UTXOW as the flat failure of UTXOW's own it projects to, or UTXO's. Every
    * constructor is named, each family matched on a value typed at Babbage.
    */
  def flatUtxowOf(j: Judged)(
      f: BabbageUtxowPredFailure[Babbage]
  ): Either[UtxoPredFailure[Babbage], UtxowFailure] =
    f match
      case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a) => alonzoOf(j)(a)
      case BabbageUtxowPredFailure.UtxoFailure(u)                     => Left(u)
      case BabbageUtxowPredFailure.MalformedScriptWitnesses(hs) =>
        Right(UtxowFailure.MalformedScriptWitnesses(hs.toSortedSet.unsorted))
      case BabbageUtxowPredFailure.MalformedReferenceScripts(hs) =>
        Right(UtxowFailure.MalformedReferenceScripts(hs.toSortedSet.unsorted))
      case BabbageUtxowPredFailure.ScriptIntegrityHashMismatch(m, expected) =>
        Right(UtxowFailure.ScriptIntegrityHashMismatch(mismatch(m)(identity), expected))

  def wseenOf(j: Judged)(f: BabbageUtxowPredFailure[Babbage]): WSeen =
    flatUtxowOf(j)(f).fold(u => WSeen.Utxo(seenOf(needed(j, eraUtxo(j)))(u)), WSeen.Own(_))

  def flatWSeenOf(f: PredicateFailure): WSeen = f match
    case PredicateFailure.Utxow(UtxowFailure.Utxo(_)) => WSeen.Utxo(flatSeenOf(f))
    case PredicateFailure.Utxow(own)                  => WSeen.Own(own)
    case other                                        => fail(s"not a failure of UTXOW: $other")

  /** An era failure of UTXOW as the flat failure the node's refusal encoder writes. */
  def flatWOf(j: Judged)(f: BabbageUtxowPredFailure[Babbage]): PredicateFailure =
    flatUtxowOf(j)(f).fold(flatOfWith(storedPurpose(j)), PredicateFailure.utxow)

  // ---- the judgments' inputs and the crafted cases' builders (`BabbageUtxoSuite`, `BabbageUtxowSuite`)

  def paramsOf(j: Judged): PParams[Babbage] =
    PParams[Babbage](right(s"${j.name} parameters")(BabbagePParams.fromStored(j.pp)))

  def eraUtxo(j: Judged): UTxO[Babbage] =
    right(s"${j.name} UTxO")(BabbageEraUTxO.fromStored(j.known))

  /** The time of slot 0 on the case's clock: the system start UTXO's forecast is taken from. */
  def systemStartOf(clock: PosixClock): xyz.kd5ujc.scarab.ledger.SystemStart =
    clock match
      case PosixClock.Forecast(start, _) => start
      case other =>
        xyz.kd5ujc.scarab.ledger.SystemStart(
          java.time.Instant.ofEpochMilli(right("the system start")(other.posix(0)).toLong)
        )

  /** UTXO's context for `j`: its network, its clock's system start and era history, the policy, and
    * the build's injection of Shelley's failures.
    */
  def contextOf(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): UtxoContext[Babbage] =
    UtxoContext[Babbage](
      j.globals.networkId,
      systemStartOf(j.clock),
      j.epochInfo,
      validation,
      BabbageUtxo.injectShelleyFailure(build)
    )

  /** A recorded case of the forecast-horizon corpora: the transaction, the state ticked to the slot
    * after the tip and the UTxO set, with the clock and era history of the cluster at the tip; and
    * the reference's refusal, if it refused.
    */
  lazy val horizon: Vector[(Judged, Option[Bytes])] =
    val root = Path.of("fixtures/reference/plutus-forecast-horizon")
    Vector("babbage-horizon", "babbage-known-horizon").flatMap { name =>
      val dir = root.resolve(name)
      if !Files.isDirectory(dir) then fail(s"missing committed fixture $dir")
      val setup = right(s"$name genesis")(
        NodeSetup.fromDirectory(ReferenceBuild.Default)(dir.resolve("genesis"))
      )
      val globals = Globals(setup.globals, setup.geometry)
      Files.list(dir.resolve("cases")).iterator.asScala.toVector.sorted.map { file =>
        val json = right(s"$file")(parse(Files.readString(file))).hcursor
        def text(k: String) = right(s"$file $k")(json.get[String](k))
        def bytes(k: String) = Bytes.fromArray(Files.readAllBytes(dir.resolve(text(k))))
        val label = s"$name/${text("label")}"
        val nes =
          right(s"$label state")(HaskellState.decode[Babbage](bytes("state")).leftMap(_.render))
        val known = right(s"$label UTxO")(UtxoCodecs.utxo.decodeBytes(bytes("utxo")))
        val tip = right(s"$label tip")(json.downField("tip").get[BigInt]("slot"))
        val funded = NewEpochState
          .ledger[Babbage]
          .modify(ls =>
            ls.copy[Babbage](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(known))))
          )(nes)
        val ticked =
          right(s"$label tick")(Sts(Tick.sts[Babbage])(globals, (), funded, slotNo(tip + 1)))
        val clock =
          PastHorizonReferenceSuite.clockAt(setup, ProtocolEra.Babbage, nes.epoch.toBigInt, tip)
        val epochInfo = clock match
          case PosixClock.Forecast(_, h) => h
          case other                     => fail(s"$label: not the era history's clock: $other")
        val raw = right(s"$label item")(LocalSubmission.unwrap(hex(text("item")))).raw
        val accepted = right(s"$label accepted")(json.get[Boolean]("accepted"))
        val ls = ticked.es.ls
        Judged(
          label,
          right(s"$label flat")(FlatTx.fromEnvelope(raw, ProtocolEra.Babbage)),
          right(s"$label typed")(BabbageTx.fromEnvelope(raw, StateLayout.Node11_1)),
          known,
          ls.utxo.gov.curPParams,
          ls.cert,
          ls.utxo,
          globals,
          tip + 1,
          clock,
          epochInfo,
          ticked.es.chainAccount
        ) -> Option.unless(accepted)(hex(text("reason")))
      }
    }

  /** A deterministic key's enterprise address, and a script's (`0x60`, `0x70`, network 0). */
  def keyAddress(b: Int, network: Int = 0): Address =
    right("address")(Address.decode(Bytes(((0x60 | network).toByte) +: Vector.fill(28)(b.toByte))))
  def scriptAddress(b: Int): Address =
    right("address")(Address.decode(Bytes(0x70.toByte +: Vector.fill(28)(b.toByte))))

  final case class Measured(
      name: String,
      network: Int,
      attributes: Boolean,
      addresses: Boolean,
      collateral: Boolean,
      body: Bytes
  )

  lazy val measured: Vector[Measured] =
    val path = Path.of("fixtures/reference/pre-conway-utxo/predicates.json")
    if !Files.isRegularFile(path) then fail(s"missing committed fixture $path")
    right("pre-conway-utxo")(parse(Files.readString(path))).asArray
      .getOrElse(fail("not an array"))
      .map(_.hcursor)
      .filter(c => right("major")(c.get[Int]("protocolMajor")) == 7)
      .map { c =>
        def accepted(k: String) = right(s"$k")(c.downField(k).get[Boolean]("accepted"))
        Measured(
          right("name")(c.get[String]("name")),
          right("network")(c.get[Int]("network")),
          accepted("attributes"),
          accepted("addresses"),
          accepted("collateral"),
          hex(right("body")(c.get[String]("body")))
        )
      }

  /** A measured body with no witnesses, judged at protocol 7 on the network it was measured on,
    * each input and collateral input held by a key's output that pays for every output and the fee.
    */
  def measuredJudged(m: Measured): Judged =
    val parts = Block.Transaction(m.body, hex("a0"), None, isValid = true)
    val flat = right(s"${m.name} flat")(FlatTx.fromBlock(parts, ProtocolEra.Babbage))
    val pp = TestLedger.params(7)
    val inputs = (flat.body.inputs ++ flat.body.collateral).distinct
    val total = flat.body.outputs.map(_.value.coin).sum + flat.body.fee
    val known = inputs.zipWithIndex.map { (in, i) =>
      in -> output(keyAddress(1), if i == 0 then total else BigInt(5000000))
    }.toMap
    val ls = Build.funded(Build.nes[Babbage](5, pp), known).es.ls
    val network = right("network")(
      xyz.kd5ujc.scarab.ledger.state.Network.of(BigInt(m.network)).toRight(m.network)
    )
    val globals =
      TestLedger.globals.copy(ledger = TestLedger.globals.ledger.copy(network = network))
    Judged(
      m.name,
      flat,
      right(s"${m.name} typed")(BabbageTx.decode(parts, StateLayout.Node11_1)),
      known,
      pp,
      ls.cert,
      ls.utxo,
      globals,
      TestLedger.env.slot,
      TestLedger.env.clock.getOrElse(fail("no clock")),
      covering(globals)
    )

  /** `j` with the UTxO set `known`, which both rules read: the flat one from the annotated
    * transaction, the era one from the state.
    */
  def withKnown(j: Judged, known: Map[TxIn, FlatTxOut]): Judged =
    val ls = Build.funded(Build.nes[Babbage](5, j.pp), known).es.ls
    j.copy(known = known, state = ls.utxo, cert = ls.cert)

  /** An output's bytes, the address and the coin with, if `asset`, one unit of an asset. */
  def output(address: Address, coin: BigInt, asset: Boolean = false): FlatTxOut =
    val value =
      if !asset then uint(coin)
      else
        val one = leaf(CborValue.Map(Vector(bytesOf(Bytes(Vector(1.toByte))) -> uint(1))))
        leaf(
          CborValue.Arr(
            Vector(
              uint(coin),
              leaf(CborValue.Map(Vector(bytesOf(Bytes(Vector.fill(28)(3.toByte))) -> one)))
            )
          )
        )
    val raw = right("output")(
      Cbor.encode(CborValue.Arr(Vector(bytesOf(address.raw), value)), Cbor.Limits.Unbounded)
    )
    right("output")(FlatTxOut.fromBytes(raw)(using xyz.kd5ujc.scarab.ledger.testByteStrings))

  /** A V1-context case with its parameters edited by `f`, both forms. */
  def withParams(j: Judged)(f: ProtocolParams => ProtocolParams): Judged =
    j.copy(pp = f(j.pp))

  /** A V1-context case's body with its fields edited by `f` and its flag `valid`, read both ways.
    * UTXO reads no witness, so a body its witnesses no longer sign still tells the rules apart.
    */
  def withBody(name: String, valid: Option[Boolean] = None)(
      f: Vector[(Node, Node)] => Vector[(Node, Node)]
  ): Judged = withTx(name, valid)(f)

  /** A V1-context case's transaction with its body's fields edited by `body`, its witnesses' by
    * `wits` (its bytes as they are without), its auxiliary data by `aux` and its flag `valid`, read
    * both ways.
    */
  def withTx(name: String, valid: Option[Boolean] = None)(
      body: Vector[(Node, Node)] => Vector[(Node, Node)],
      wits: Option[Vector[(Node, Node)] => Vector[(Node, Node)]] = None,
      aux: Option[Bytes] => Option[Bytes] = identity
  ): Judged =
    val c = caseNamed(name)
    val base = v1Judged(c)
    def edited(what: String, raw: Bytes)(f: Vector[(Node, Node)] => Vector[(Node, Node)]) =
      right(what)(Cbor.decode(raw)).value match
        case CborValue.Map(fields) =>
          right("re-encode")(Cbor.encode(CborValue.Map(f(fields)), Cbor.Limits.Unbounded))
        case other => fail(s"$what that is not a map: $other")
    val witnesses = c.tx.witnesses.raw.getOrElse(fail(s"${c.name}: no witness bytes"))
    val parts = Block.Transaction(
      edited("a body", c.tx.body.raw)(body),
      wits.fold(witnesses)(edited("a witness set", witnesses)),
      aux(c.tx.auxiliary),
      valid.getOrElse(c.tx.isValid)
    )
    base.copy(
      name = s"${c.name} edited",
      flat = right("flat")(FlatTx.fromBlock(parts, ProtocolEra.Babbage)),
      typed = right("typed")(BabbageTx.decode(parts, StateLayout.Node11_1))
    )

  def leaf(v: CborValue): Node = Node(v, Bytes.empty)
  def uint(n: BigInt): Node = leaf(CborValue.UInt(n))
  def bytesOf(b: Bytes): Node = leaf(CborValue.ByteString(b))
  def key(k: Int): Node = uint(k)
  def isKey(k: Int)(n: Node): Boolean = n.value == CborValue.UInt(k)
  def put(k: Int, v: Node)(fields: Vector[(Node, Node)]): Vector[(Node, Node)] =
    fields.filterNot(f => isKey(k)(f._1)) :+ (key(k) -> v)
  def field(fields: Vector[(Node, Node)], k: Int): Node =
    fields.find(f => isKey(k)(f._1)).map(_._2).getOrElse(fail(s"no field $k"))
