// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Eval, Monad}
import cats.data.{Chain, NonEmptyList, NonEmptyMap, NonEmptySet}
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import scala.annotation.unused
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Credential,
  Horizon,
  LedgerDefect,
  PosixClock,
  SystemStart,
  TxEnv,
  TxIn,
  Unsigned
}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W16
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts, Test}
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  CertState,
  Coin,
  Conway,
  DeltaCoin,
  EraTag,
  Mary,
  Shelley,
  SlotNo,
  UTxOState,
  UtxoTables,
  VocabError
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

// The predicates of UTXO as the reference writes them, each generic in its era and asking for the
// reference's classes (cardano-ledger f649f975, the `Rules/Utxo.hs` of each era), and the UTXO
// transitions of Shelley, Allegra (which Mary runs), Alonzo, Babbage and Conway, which run them and
// embed PPUP (to Mary) or UTXOS (from Alonzo). Each object is the module of the era that defines its
// functions, and each function has the reference's name and the constraints of its signature. A
// predicate reports the failure type of its era (`UtxoFailures.scala`), and the rule injects it into
// its own.

/** The network a body names, by its wire value (`Network`'s constructors in order,
  * `BaseTypes.hs:878-881`, cardano-ledger f649f975), as the failures carry it.
  */
private def wire(n: Network): Int = n.ordinal

/** `UtxoEnv` (`Shelley/Rules/Utxo.hs:107-111`, cardano-ledger f649f975): the slot, the protocol
  * parameters and the certificate state UTXO judges a transaction against.
  */
final case class UtxoEnv[E <: EraTag](slot: BigInt, pp: PParams[E], certState: CertState[E])

object InjectShelleyUtxoFailure:
  private[rules] def apply[E <: EraTag](
      inject: ShelleyUtxoPredFailure[E] => UtxoPredFailure[E]
  ): InjectShelleyUtxoFailure[E] = new InjectShelleyUtxoFailure[E](inject)

/** `InjectRuleFailure "UTXO" ShelleyUtxoPredFailure era` (`Core/Era.hs:120-126`, cardano-ledger
  * f649f975): era `E` 's injection of the failures of Shelley's UTXO predicates into its own, which
  * differs by reference build (Shelley's into Allegra's, [[AllegraUtxo]]). Only this package makes
  * one, for each era and reference build the reference has ([[ConwayUtxo]]), so a rule cannot be
  * given another era's or an arbitrary rewrite.
  */
final class InjectShelleyUtxoFailure[E <: EraTag] private[rules] (
    val injectFailure: ShelleyUtxoPredFailure[E] => UtxoPredFailure[E]
)

/** What the reference's UTXO reads besides its environment, gathered for the era-typed rule of era
  * `E`:
  *   - `netId`, `systemStart` and `epochInfo`, which it asks of `Globals` (`liftSTS $ asks`); the
  *     node's [[xyz.kd5ujc.scarab.ledger.rules.Globals]] has the geometry but not the era history
  *     at the tip, so `epochInfo` comes with the transaction, as the flat rule's clock does;
  *   - `validation`, the policy under which `runTestOnSignal` skips its tests;
  *   - `injectShelley`, the era's injection of the failures of Shelley's predicates, which differs
  *     by reference build ([[ConwayUtxo.injectShelleyFailure]]).
  *   - `languageViews`, how UTXOW's script integrity takes each language's view of the parameters
  *     ([[LanguageViews]]): encoded where asked, or once a block in Conway's run (#85).
  */
final case class UtxoContext[E <: EraTag](
    netId: Network,
    systemStart: SystemStart,
    epochInfo: Horizon,
    validation: TxEnv.Validation,
    injectShelley: InjectShelleyUtxoFailure[E],
    languageViews: LanguageViews[E] = LanguageViews.direct[E]
):
  /** `runTestOnSignal` (`Rules/ValidationMode.hs:88-89`, cardano-ledger f649f975): `test` when the
    * policy validates the signal, a pass otherwise.
    */
  def onSignal[A](test: => Test[A]): Test[A] = validation match
    case TxEnv.Validation.All       => test
    case TxEnv.Validation.NonStatic => Test.pass

  /** The injection `runTest` and `runTestOnSignal` apply to a test of Shelley's predicates
    * (`validateTrans injectFailure`, `Rules/ValidationMode.hs:85-89`, cardano-ledger f649f975).
    */
  private[rules] def shelley(test: Test[ShelleyUtxoPredFailure[E]]): Test[UtxoPredFailure[E]] =
    test.leftMap(_.map(injectShelley.injectFailure))

/** The injection of a test's failures into the rule's (`injectFailure`, as `runTest` applies it
  * through `validateTrans`, `Rules/ValidationMode.hs:85`, cardano-ledger f649f975).
  */
private[rules] def injected[F, E <: EraTag](test: Test[F])(using
    inject: InjectUtxoFailure[F, E]
): Test[UtxoPredFailure[E]] =
  test.leftMap(_.map(inject.injectFailure))

/** `data AlonzoUtxoEvent era` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:218-227`,
  * cardano-ledger f649f975): UTXO's events, Babbage's and Conway's too: UTXOS's, the change of the
  * deposits a valid transaction makes, by the hash of its body (`hashAnnotated`, its id), and the
  * outputs it spends and creates.
  */
enum AlonzoUtxoEvent[E <: EraTag]:
  case UtxosEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.UtxosEvent[E])
  case TotalDeposits(txBodyHash: Bytes, depositChange: Coin)
  case TxUTxODiff(consumed: UTxO[E], created: UTxO[E])

/** `data UtxoEvent era` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:146-155`,
  * cardano-ledger f649f975): the events of Shelley's UTXO, the change of the deposits a transaction
  * makes, by the hash of its body (`hashAnnotated`, its id), PPUP's, and the outputs it spends and
  * creates. Named for the era here, as [[UtxoEvent]] is the family of UTXO's events (`EraRuleEvent
  * "UTXO" era`).
  */
enum ShelleyUtxoEvent[E <: EraTag]:
  case TotalDeposits(txBodyHash: Bytes, depositChange: Coin)
  case UpdateEvent(event: PpupEvent[E])
  case TxUTxODiff(consumed: UTxO[E], created: UTxO[E])

/** `data AllegraUtxoEvent era` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:
  * 122-131`, cardano-ledger f649f975): the events of Allegra's UTXO, which Mary's is, Shelley's in
  * another order.
  */
enum AllegraUtxoEvent[E <: EraTag]:
  case UpdateEvent(event: PpupEvent[E])
  case TotalDeposits(txBodyHash: Bytes, depositChange: Coin)
  case TxUTxODiff(consumed: UTxO[E], created: UTxO[E])

/** Why the UTxO state could not be changed: what only a damaged store or an output the state's
  * vocabulary cannot hold gives, where the reference reads its own state with no refusal. Neither
  * is a verdict of the rules.
  */
enum UtxoStateDefect:
  /** A stored output the era does not read (design §3.6). */
  case StoredOutput(input: TxIn, error: EraTxError)

  /** An output's stake credential or lovelace outside the state's vocabulary ([[EraStake]]), or a
    * slot outside a `SlotNo` ([[BabbageUtxo.utxoTransition]]).
    */
  case Vocab(error: VocabError)

/** How the rules read stored outputs into era `E` ([[ShelleyUtxo.readStored]]): the first, in input
  * order, the era does not read raised. Reading a stored output is a function of the output alone,
  * so a run of the rules may keep what it read and give it again where the same stored output is
  * read again ([[ConwayBlockRun]]: a block's rules read a transaction's inputs at LEDGERS, LEDGER,
  * UTXOW, UTXO and the update of the set, #85); [[StoredOutputs.direct]] reads each where it is
  * asked.
  */
trait StoredOutputs[F[_], E <: EraTag]:
  def read(stored: Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut]): F[UTxO[E]]

  /** The outputs the stored set `utxo` holds at `keys`, read ([[ShelleyUtxo.restrictKeys]]). */
  def readAt(utxo: xyz.kd5ujc.scarab.ledger.Utxo, keys: Iterable[TxIn]): F[UTxO[E]] =
    read(ShelleyUtxo.restrictKeys(utxo, keys))

object StoredOutputs:
  /** Each stored output read where it is asked for. */
  given direct[F[_]: Monad, E <: EraTag](using
      StoredTxOut[E],
      Raise[F, UtxoStateDefect]
  ): StoredOutputs[F, E] = ShelleyUtxo.readStored[F, E](_)

/** Shelley's predicates of UTXO (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs`,
  * cardano-ledger f649f975).
  */
object ShelleyUtxo:
  /** `validateTimeToLive` (`Shelley/Rules/Utxo.hs:410-424`, cardano-ledger f649f975): the time to
    * live, the top of an open interval, at least the slot, of a body of Shelley alone (`ExactEra
    * ShelleyEra`); the failure with the time to live (supplied) and the slot (expected).
    */
  def validateTimeToLive[E <: EraTag](txb: TxBody[TxLevel.Top, E], slot: BigInt)(using
      b: ShelleyEraTxBodyExactShelley[E]
  ): Test[ShelleyUtxoPredFailure.ExpiredUTxO[E]] =
    val ttl = b.ttl(txb).toBigInt
    Test.failureUnless(
      ttl >= slot,
      new ShelleyUtxoPredFailure.ExpiredUTxO[E](Mismatch(ttl, slot))
    )

  /** `validateInputSetEmptyUTxO` (`Shelley/Rules/Utxo.hs:428-435`, cardano-ledger f649f975). */
  def validateInputSetEmptyUTxO[E <: EraTag, L <: TxLevel](body: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L]
  ): Test[ShelleyUtxoPredFailure.InputSetEmptyUTxO[E]] =
    Test.failureUnless(b.inputs(body).nonEmpty, new ShelleyUtxoPredFailure.InputSetEmptyUTxO[E]())

  /** `validateFeeTooSmallUTxO` (`Shelley/Rules/Utxo.hs:447-463`, cardano-ledger 9df9f98c): the fee
    * at least the minimum (`getMinFeeTxUtxo`), the failure with the fee (supplied) and the minimum
    * (expected). Dijkstra's UTXO runs it (`Dijkstra/Rules/Utxo.hs:357`, cardano-ledger 9df9f98c),
    * where Babbage's and Conway's run `feesOK`.
    */
  def validateFeeTooSmallUTxO[E <: EraTag](pp: PParams[E], tx: Tx[TxLevel.Top, E], utxo: UTxO[E])(
      using e: EraUTxO[E]
  ): Test[ShelleyUtxoPredFailure.FeeTooSmallUTxO[E]] =
    val minFee = e.getMinFeeTxUtxo[TxLevel.Top](pp, tx, utxo)(using e.txOf.bodyOf.top)
    val txFee = e.txOf.bodyOf.fee(e.txOf.body[TxLevel.Top](tx)(using e.txOf.bodyOf.top))
    Test.failureUnless(
      minFee.value <= txFee.value,
      new ShelleyUtxoPredFailure.FeeTooSmallUTxO[E](Mismatch(txFee, minFee))
    )

  /** `validateBadInputsUTxO` (`Shelley/Rules/Utxo.hs:461-469`, cardano-ledger f649f975): the inputs
    * the UTxO set does not hold.
    */
  def validateBadInputsUTxO[E <: EraTag](
      utxo: UTxO[E],
      inputs: Set[TxIn]
  ): Test[ShelleyUtxoPredFailure.BadInputsUTxO[E]] =
    Test.failureOnJust(NonEmptySet.fromSet(inputs.filterNot(utxo.unUTxO.contains).to(SortedSet)))(
      new ShelleyUtxoPredFailure.BadInputsUTxO[E](_)
    )

  /** `validateWrongNetwork` (`Shelley/Rules/Utxo.hs:474-485`, cardano-ledger f649f975): the
    * addresses of `outputs` on another network than `netId`, a bootstrap address's network taken
    * from its attributes (`getNetwork`).
    */
  def validateWrongNetwork[E <: EraTag](netId: Network, outputs: Vector[TxOut[E]])(using
      o: EraTxOut[E]
  ): Test[ShelleyUtxoPredFailure.WrongNetwork[E]] =
    val wrong = outputs
      .map(o.address)
      .filter(a => networkOf(a).exists(_ != wire(netId)))
    val wrongSet = SortedSet.from(wrong)(using addressOrder.toOrdering)
    Test.failureOnJust(NonEmptySet.fromSet(wrongSet))(
      new ShelleyUtxoPredFailure.WrongNetwork[E](netId, _)
    )

  /** `getNetwork` of an address: a Shelley address's header network, a bootstrap address's
    * attributes' network. A bootstrap address the node cannot read has none, as in the removed flat
    * check.
    */
  private def networkOf(a: Address): Option[Int] = a.kind match
    case Address.Kind.Shelley(n, _, _, _) => Some(n)
    case Address.Kind.Byron(_) =>
      xyz.kd5ujc.scarab.ledger.byron.ByronAddress.decode(a.raw).toOption.map(_.network)

  /** `validateWrongNetworkWithdrawal` (`Shelley/Rules/Utxo.hs:490-501`, cardano-ledger f649f975):
    * the withdrawals from accounts on another network than `netId`. It reports one constructor,
    * which its result type declares, so that Dijkstra's ENTITIES injects it alone
    * ([[ENTITIES.shelleyUtxoToDijkstraEntitiesPredFailure]]).
    */
  def validateWrongNetworkWithdrawal[E <: EraTag, L <: TxLevel](netId: Network, body: TxBody[L, E])(
      using
      b: EraTxBody[E],
      l: b.Level[L]
  ): Test[ShelleyUtxoPredFailure.WrongNetworkWithdrawal[E]] =
    val wrong = b.withdrawals(body).unWithdrawals.keySet.filter(_.networkId != netId)
    Test.failureOnJust(NonEmptySet.fromSet(wrong))(
      new ShelleyUtxoPredFailure.WrongNetworkWithdrawal[E](netId, _)
    )

  /** `validateMaxTxSizeUTxO` (`Shelley/Rules/Utxo.hs:563-577`, cardano-ledger f649f975): the
    * transaction's size (`sizeTxF`) at most `ppMaxTxSize`.
    */
  def validateMaxTxSizeUTxO[E <: EraTag, L <: TxLevel](pp: PParams[E], tx: Tx[L, E])(using
      t: EraTx[E],
      l: t.bodyOf.Level[L],
      p: EraPParams[E]
  ): Test[ShelleyUtxoPredFailure.MaxTxSizeUTxO[E]] =
    val txSize = BigInt(t.sizeTxF(tx))
    val maxTxSize = EraPParams.ppMaxTxSizeL[E].get(pp).value
    Test.failureUnless(
      txSize <= maxTxSize,
      new ShelleyUtxoPredFailure.MaxTxSizeUTxO[E](Mismatch(txSize, maxTxSize))
    )

  /** `validateValueNotConservedUTxO` (`Shelley/Rules/Utxo.hs:503-519`, cardano-ledger f649f975):
    * what the body consumes, the deposits refunded found in the state's accounts, equal to what it
    * produces, the pools registered found in the state's pools. The failure carries what is
    * consumed (supplied) and what is produced (expected).
    */
  def validateValueNotConservedUTxO[E <: EraTag](
      pp: PParams[E],
      utxo: UTxO[E],
      certState: CertState[E],
      txBody: TxBody[TxLevel.Top, E]
  )(using u: EraUTxO[E], c: EraCertState[E]): Test[ShelleyUtxoPredFailure[E]] =
    val accounts = c.certDStateL.get(certState).accounts
    val consumedValue =
      ShelleyUTxO.shelleyConsumed[E, TxLevel.Top](pp, accounts, utxo, txBody)(using
        u,
        c,
        u.txOf.bodyOf.top
      )
    val producedValue = ShelleyUTxO.produced(pp, c.certPStateL.get(certState), txBody)
    Test.failureUnless(
      u.txOf.bodyOf.outputsOf.valueOps.eqv(consumedValue, producedValue),
      ShelleyUtxoPredFailure.ValueNotConservedUTxO(Mismatch(consumedValue, producedValue))
    )

  /** `validateOutputTooSmallUTxO` (`Shelley/Rules/Utxo.hs:520-537`, cardano-ledger f649f975): the
    * outputs whose lovelace (`coinTxOutL`) is below their least (`getMinCoinTxOut`,
    * [[MinCoinTxOut]]), compared as coins, in their order.
    */
  def validateOutputTooSmallUTxO[E <: EraTag](pp: PParams[E], outputs: Vector[TxOut[E]])(using
      o: EraTxOut[E],
      m: MinCoinTxOut[E]
  ): Test[ShelleyUtxoPredFailure.OutputTooSmallUTxO[E]] =
    val outputsTooSmall = outputs.filter(txOut =>
      o.valueOps.coin(o.value(txOut)).value < m.getMinCoinTxOut(pp, txOut).value
    )
    Test.failureOnJust(NonEmptyList.fromList(outputsTooSmall.toList))(
      new ShelleyUtxoPredFailure.OutputTooSmallUTxO[E](_)
    )

  /** `validateOutputBootAddrAttrsTooBig` (`Shelley/Rules/Utxo.hs:544-558`, cardano-ledger
    * f649f975): the outputs to a bootstrap address whose attributes take more than 64 bytes. It
    * reports Shelley's own failure; each later era's UTXO injects it as its build has it, which the
    * era's rule does when it runs this. A bootstrap address the node cannot read has no attributes,
    * as in the removed flat check (a stored output's address was read when its output was).
    */
  def validateOutputBootAddrAttrsTooBig[E <: EraTag](outputs: Vector[TxOut[E]])(using
      o: EraTxOut[E]
  ): Test[ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig[E]] =
    val outputsAttrsTooBig = outputs.filter(out =>
      o.address(out).kind match
        case Address.Kind.Byron(_) =>
          xyz.kd5ujc.scarab.ledger.byron.ByronAddress
            .decode(o.address(out).raw)
            .toOption
            .exists(_.attributesSize > 64)
        case Address.Kind.Shelley(_, _, _, _) => false
    )
    Test.failureOnJust(NonEmptyList.fromList(outputsAttrsTooBig.toList))(
      new ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig[E](_)
    )

  /** `updateUTxOState` (`Shelley/Rules/Utxo.hs:584-600`, cardano-ledger f649f975): the deposits,
    * then the outputs and the instant stake, then the fee. `depositChangeEvent` and `utxoDiffEvent`
    * are told the change of the deposits and the outputs spent and created.
    */
  def updateUTxOState[F[_]: Monad, E <: EraTag](
      pp: PParams[E],
      txBody: TxBody[TxLevel.Top, E],
      certState: CertState[E],
      depositChangeEvent: Coin => F[Unit],
      utxoDiffEvent: (UTxO[E], UTxO[E]) => F[Unit],
      utxoState: UTxOState[E]
  )(using
      b: EraTxBody[E],
      c: EraCertState[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      raise: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[UTxOState[E]] =
    for
      withDeposits <- updateUTxOStateDeposits[F, E](
        pp,
        certState,
        txBody,
        depositChangeEvent,
        utxoState
      )
      withUtxo <- updateUTxOAndInstantStake[F, E, TxLevel.Top](txBody, utxoDiffEvent, withDeposits)(
        using
        summon[Monad[F]],
        b,
        b.top,
        k,
        s,
        raise,
        stored
      )
    yield withUtxo.copy(fees = Coin(withUtxo.fees.value + b.fee(txBody).value))

  /** `updateUTxOAndInstantStake` (`Shelley/Rules/Utxo.hs:602-628`, cardano-ledger f649f975): the
    * body's inputs taken out of the UTxO set and its outputs (`txouts`) put in, the set's own entry
    * kept where both have one (`Map.union` is left-biased), and the instant stake with the outputs
    * created added and then the outputs spent deleted. Each output spent is read from the store
    * into the era.
    */
  def updateUTxOAndInstantStake[F[_]: Monad, E <: EraTag, L <: TxLevel](
      txBody: TxBody[L, E],
      utxoDiffEvent: (UTxO[E], UTxO[E]) => F[Unit],
      utxoState: UTxOState[E]
  )(using
      b: EraTxBody[E],
      l: b.Level[L],
      k: EraStake[E],
      s: StoredTxOut[E],
      raise: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[UTxOState[E]] =
    val utxoAdd = UTxOs.txouts[E, L](txBody)
    val (utxoWithout, utxoDel) = extractKeys(utxoState.utxo.utxo, b.inputs[L](txBody))
    for
      deletedUtxo <- stored.read(utxoDel)
      newInstantStake <- vocab[F, xyz.kd5ujc.scarab.ledger.state.InstantStake[E]](
        k.addInstantStake(utxoAdd, utxoState.instantStake)
          .flatMap(k.deleteInstantStake(deletedUtxo, _))
      )
      _ <- utxoDiffEvent(deletedUtxo, utxoAdd)
    yield utxoState.copy(
      utxo = UtxoTables(union(utxoWithout, utxoAdd)),
      instantStake = newInstantStake
    )

  /** `updateUTxOStateDeposits` (`Shelley/Rules/Utxo.hs:630-647`, cardano-ledger f649f975): the
    * deposits the body pays less the refunds it collects, told and added to the deposit pot.
    */
  def updateUTxOStateDeposits[F[_]: Monad, E <: EraTag](
      pp: PParams[E],
      certState: CertState[E],
      txBody: TxBody[TxLevel.Top, E],
      depositChangeEvent: Coin => F[Unit],
      utxoState: UTxOState[E]
  )(using b: EraTxBody[E], c: EraCertState[E]): F[UTxOState[E]] =
    val totalDeposits = c.certsTotalDepositsTxBody(pp, certState, txBody)
    val totalRefunds = c.certsTotalRefundsTxBody[TxLevel.Top](
      pp,
      c.certDStateL.get(certState).accounts,
      txBody
    )(using b, b.top)
    val depositChange = Coin(totalDeposits.value - totalRefunds.value)
    depositChangeEvent(depositChange).as(
      utxoState.copy(deposited = Coin(utxoState.deposited.value + depositChange.value))
    )

  /** `instance InjectRuleFailure "UTXO" ShelleyUtxoPredFailure ShelleyEra`
    * (`Shelley/Rules/Utxo.hs:193`, cardano-ledger f649f975, the same at 9df9f98c): the identity,
    * under every build; Shelley's UTXO reports its own failures as they are.
    */
  def injectShelleyFailure(build: ReferenceBuild): InjectShelleyUtxoFailure[Shelley] =
    build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios |
          ReferenceBuild.Release12_0 =>
        InjectShelleyUtxoFailure[Shelley](identity)

  /** `utxoInductive` (`Shelley/Rules/Utxo.hs:336-404`, cardano-ledger f649f975; the same at
    * 9df9f98c), Shelley's UTXO, of a body of Shelley alone (`ExactEra ShelleyEra`, its time to
    * live): its predicates in the reference's order, each with `runTest`, so under either
    * validation policy, every failure recorded and injected as the era's (`context.injectShelley`,
    * the identity in Shelley, [[injectShelleyFailure]]); between them PPUP as a sub-rule (`trans`)
    * with the slot, the parameters and the genesis delegations of the certificate state, on the
    * governance state, its failures and events embedded in UTXO's ([[EmbedPpupInUtxo]]); then the
    * change of the state (`updateUTxOState`) from the state the transition was given, whatever was
    * recorded, its deposits and outputs told as UTXO's events.
    *
    * The governance state PPUP changes is the era's record ([[ShelleyGovState]]), held by the
    * caller (`gov`), who writes it back over the stored form (`ShelleyGovStateRecord.toStored`), so
    * the transition leaves the stored form in `state` as it was (the reference's `utxosGovStateL
    * .~`), as [[BabbageUtxo.utxoTransition]] does. The predicates before PPUP read the outputs of
    * the body's inputs from the store into the era, inside their validating part, which is all of
    * the UTxO set they read (`getMinFeeTxUtxo` reads none, `validateBadInputsUTxO` and the consumed
    * value only the inputs'); the change of the state reads what it spends. The slot is converted
    * to the `SlotNo` PPUP's environment holds before any predicate. A stored output the era does
    * not read, a change of the instant stake outside the state's vocabulary, a slot outside a
    * `SlotNo` ([[UtxoStateDefect]]) and an epoch outside an `EpochNo` (PPUP's, [[LedgerDefect]])
    * are raised: none is a verdict of the rules.
    */
  def utxoInductive[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      e: EraUTxO[E],
      b: ShelleyEraTxBodyExactShelley[E],
      c: EraCertState[E],
      p: EraPParamsToBabbage[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      m: MinCoinTxOut[E],
      embed: EmbedPpupInUtxo[E, ShelleyUtxoEvent[E]],
      ask: Ask[F, Globals],
      state: Stateful[F, UTxOState[E]],
      gov: Stateful[F, ShelleyGovState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[ShelleyUtxoEvent[E]]],
      ledgerDefect: Raise[F, LedgerDefect],
      defect: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val t = e.txOf
    val top = b.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    val outputs = b.outputs[TxLevel.Top](txBody)(using top)
    given EraTxOut[E] = b.outputsOf
    def beforePpup(utxo: UTxO[E]): Test[UtxoPredFailure[E]] =
      context.shelley(
        Test.all[ShelleyUtxoPredFailure[E]](
          validateTimeToLive(txBody, env.slot),
          validateInputSetEmptyUTxO[E, TxLevel.Top](txBody)(using b, top),
          validateFeeTooSmallUTxO(env.pp, tx, utxo),
          validateBadInputsUTxO(utxo, b.inputs[TxLevel.Top](txBody)(using top)),
          validateWrongNetwork(context.netId, outputs),
          validateWrongNetworkWithdrawal[E, TxLevel.Top](context.netId, txBody)(using b, top),
          validateValueNotConservedUTxO(env.pp, utxo, env.certState, txBody)
        )
      )
    // the predicates after PPUP, a value that is computed only when forced: `runTest`, which takes
    // its test by name, forces it only where the judgment checks predicates (`ValidateNone` skips
    // them, `Rules/ValidationMode.hs:85`, cardano-ledger f649f975)
    val afterPpup: Eval[Test[UtxoPredFailure[E]]] = Eval.later(
      context.shelley(
        Test.all[ShelleyUtxoPredFailure[E]](
          validateOutputTooSmallUTxO(env.pp, outputs),
          validateOutputBootAddrAttrsTooBig(outputs),
          validateMaxTxSizeUTxO[E, TxLevel.Top](env.pp, tx)(using t, t.bodyOf.top, p)
        )
      )
    )
    for
      slot <- vocab[F, SlotNo](SlotNo.fromBigInt(env.slot))
      utxoState <- state.get
      _ <- Sts.validating[F, UtxoPredFailure[E]](
        stored
          .readAt(utxoState.utxo.utxo, b.inputs[TxLevel.Top](txBody)(using top))
          .flatMap(utxo => Sts.runTest[F, UtxoPredFailure[E]](beforePpup(utxo)))
      )
      _ <- transPpup[F, E, ShelleyUtxoEvent[E]](slot, env, txBody)
      _ <- Sts.runTest[F, UtxoPredFailure[E]](afterPpup.value)
      next <- updateUTxOState[F, E](
        env.pp,
        txBody,
        env.certState,
        depositChange =>
          events.tell(
            Chain.one(
              ShelleyUtxoEvent.TotalDeposits(b.id[TxLevel.Top](txBody)(using top), depositChange)
            )
          ),
        (consumed, created) =>
          events.tell(Chain.one(ShelleyUtxoEvent.TxUTxODiff(consumed, created))),
        utxoState
      )
      _ <- state.set(next)
    yield ()

  /** PPUP as a sub-rule of UTXO (`trans @(EraRule "PPUP" era)`, `Shelley/Rules/Utxo.hs:389-391`,
    * `Allegra/Rules/Utxo.hs:198-200`, cardano-ledger f649f975) on the body's update proposal, with
    * the slot, the parameters and the genesis delegations of the certificate state (`certDStateL .
    * dsGenDelegsL`), its failures and events embedded in those of the UTXO that runs it, whose
    * events are `Ev` ([[EmbedPpupInUtxo]]). The proposal is read with the bytes the node keeps it
    * by ([[KeptUpdate]], the body's [[ShelleyEraTxBody.keptUpdate]]).
    */
  private[rules] def transPpup[F[_]: Monad, E <: EraTag, Ev](
      slot: SlotNo,
      env: UtxoEnv[E],
      txBody: TxBody[TxLevel.Top, E]
  )(using
      b: ShelleyEraTxBody[E],
      c: EraCertState[E],
      p: EraPParamsToBabbage[E],
      embed: EmbedPpupInUtxo[E, Ev],
      ask: Ask[F, Globals],
      gov: Stateful[F, ShelleyGovState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[Ev]],
      ledgerDefect: Raise[F, LedgerDefect]
  ): F[Unit] =
    val genDelegs = c.certDStateL.get(env.certState).genDelegs
    given Judge[F, ShelleyPpupPredFailure[E]] = judge.contramap(embed.wrapFailed)
    given Tell[F, Chain[ShelleyPpupEvent[E]]] = new Tell[F, Chain[ShelleyPpupEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[ShelleyPpupEvent[E]]): F[Unit] = events.tell(l.map(embed.wrapEvent))
    judge.nest(
      ShelleyPpup
        .ppupTransitionNonEmpty[F, E](PpupEnv[E](slot, env.pp, genDelegs), b.keptUpdate(txBody))
    )

  /** `extractKeys` (`Data.Map`): the stored set without `keys`, and its entries at `keys`. */
  private[rules] def extractKeys(
      utxo: xyz.kd5ujc.scarab.ledger.Utxo,
      keys: Iterable[TxIn]
  ): (xyz.kd5ujc.scarab.ledger.Utxo, Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut]) =
    (utxo -- keys, restrictKeys(utxo, keys))

  /** `restrictKeys` (`Data.Map`): the stored set's entries at `keys`, the second of
    * [[extractKeys]], for a rule that reads them and keeps the set: without the set less `keys`,
    * whose removal adjusts the stake and coin it tracks for each key (#85).
    */
  private[rules] def restrictKeys(
      utxo: xyz.kd5ujc.scarab.ledger.Utxo,
      keys: Iterable[TxIn]
  ): Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut] =
    keys.iterator.flatMap(in => utxo.get(in).map(in -> _)).toMap

  /** `Map.union` of the stored set and `added`, which is left-biased: the stored set's entry is
    * kept where both have one.
    */
  private[rules] def union[E <: EraTag](
      utxo: xyz.kd5ujc.scarab.ledger.Utxo,
      added: UTxO[E]
  )(using s: StoredTxOut[E]): xyz.kd5ujc.scarab.ledger.Utxo =
    utxo ++ added.unUTxO.toVector.sortBy(_._1).collect {
      case (in, out) if !utxo.contains(in) => in -> s.toStored(out)
    }

  /** The stored outputs `stored`, read into the era: the first, in input order, the era does not
    * read raised. They are read as a value and the result lifted once, not each read a step of the
    * rules' program (#85). A stored output held under several inputs, the very value, is read once
    * and its reading shared by each of them: a read copies the output's reference script out of its
    * bytes, so read for each input it cost a copy per input (#85). Outputs are told apart by
    * reference ([[Shared]]), so that no output is hashed or compared whole.
    */
  private[rules] def readStored[F[_], E <: EraTag](
      stored: Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut]
  )(using F: Monad[F], s: StoredTxOut[E], raise: Raise[F, UtxoStateDefect]): F[UTxO[E]] =
    stored.toVector
      .sortBy(_._1)
      .foldLeftM((Map.empty[Shared, TxOut[E]], Vector.empty[(TxIn, TxOut[E])])) {
        case ((seen, outs), (in, out)) =>
          val key = Shared(out)
          seen
            .get(key)
            .fold(
              s.fromStored(out)
                .bimap(UtxoStateDefect.StoredOutput(in, _), read => (seen.updated(key, read), read))
            )(read => Right((seen, read)))
            .map((next, read) => (next, outs :+ (in -> read)))
      }
      .fold(raise.raise[UtxoStateDefect, UTxO[E]], (_, outs) => F.pure(UTxO[E](outs.toMap)))

  /** The stored outputs `stored` read into era `E` by a run that read `known` before, in one pass
    * with no map of its own of those it knew and those it did not (#85): an input `known` holds
    * with the very output the set holds is given as it was read, the others read, each output once
    * however many inputs hold it, whether it reads or not ([[readStored]] shares the readings that
    * succeed). The `Left` is the first input, in input order, whose output the era does not read,
    * with that output's refusal, as [[readStored]] raises it: a reading is a function of the output
    * alone, so the first is the least of those that fail, whatever the order they are read in. The
    * `Right` is the outputs read and the readings `known` did not hold, each with the stored output
    * it read.
    */
  private[rules] def readKnown[E <: EraTag](
      known: Map[TxIn, (xyz.kd5ujc.scarab.ledger.TxOut, TxOut[E])],
      stored: Iterable[(TxIn, xyz.kd5ujc.scarab.ledger.TxOut)]
  )(using
      s: StoredTxOut[E]
  ): Either[UtxoStateDefect, (UTxO[E], Map[TxIn, (xyz.kd5ujc.scarab.ledger.TxOut, TxOut[E])])] =
    val order = summon[Ordering[TxIn]]
    val done = stored.foldLeft(Reading.empty[E]) { case (acc, (in, out)) =>
      known.get(in) match
        case Some((held, read)) if held eq out => acc.copy(outs = acc.outs.updated(in, read))
        case _ =>
          val key = Shared(out)
          val reading = acc.seen.getOrElse(key, s.fromStored(out))
          val seen = acc.seen.updated(key, reading)
          reading match
            case Right(read) =>
              acc.copy(
                outs = acc.outs.updated(in, read),
                fresh = acc.fresh.updated(in, (out, read)),
                seen = seen
              )
            case Left(error) =>
              if acc.failed.forall((first, _) => order.lt(in, first)) then
                acc.copy(failed = Some((in, error)), seen = seen)
              else acc.copy(seen = seen)
    }
    done.failed match
      case Some((in, error)) => Left(UtxoStateDefect.StoredOutput(in, error))
      case None              => Right((UTxO[E](done.outs), done.fresh))

  /** What [[readKnown]] has read so far: the outputs read, the readings new to the run, each output
    * it read by reference ([[Shared]]) with its reading or refusal, and the least input whose
    * output the era does not read.
    */
  private final case class Reading[E <: EraTag](
      outs: Map[TxIn, TxOut[E]],
      fresh: Map[TxIn, (xyz.kd5ujc.scarab.ledger.TxOut, TxOut[E])],
      seen: Map[Shared, Either[EraTxError, TxOut[E]]],
      failed: Option[(TxIn, EraTxError)]
  )

  private object Reading:
    def empty[E <: EraTag]: Reading[E] = Reading[E](Map.empty, Map.empty, Map.empty, None)

  /** A stored output as the very value the set holds, equal only to itself: a key of the outputs
    * [[readStored]] has read, which costs no hash of the output's bytes or its value.
    */
  private final class Shared(val out: xyz.kd5ujc.scarab.ledger.TxOut):
    override def equals(that: Any): Boolean = that match
      case other: Shared => other.out eq out
      case _             => false
    override def hashCode(): Int = System.identityHashCode(out)

  /** A change of the instant stake, or its refusal raised. */
  private[rules] def vocab[F[_], A](result: Either[VocabError, A])(using
      F: Monad[F],
      raise: Raise[F, UtxoStateDefect]
  ): F[A] =
    result.fold(e => raise.raise[UtxoStateDefect, A](UtxoStateDefect.Vocab(e)), F.pure)

/** Allegra's predicates of UTXO (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs`,
  * cardano-ledger f649f975).
  */
object AllegraUtxo:
  /** `shelleyToAllegraUtxoPredFailure` (`Allegra/Rules/Utxo.hs:374-387`, cardano-ledger f649f975,
    * the 11.1 build): each failure as Allegra's own, the time to live passed as the interval it
    * ends, and the bootstrap attributes' failure as `OutputTooBigUTxO`. PPUP's failure is carried
    * over as it is.
    */
  def shelleyToAllegraUtxoPredFailure11_1[E <: EraTag](
      failure: ShelleyUtxoPredFailure[E]
  ): AllegraUtxoPredFailure[E] =
    shelleyToAllegra(failure)(AllegraUtxoPredFailure.OutputTooBigUTxO(_))

  /** `shelleyToAllegraUtxoPredFailure` at cardano-ledger 29a7d656 (the 11.2 build) and 9df9f98c
    * (`Allegra/Rules/Utxo.hs:381-394` at 9df9f98c): the same, but the bootstrap attributes' failure
    * stays itself.
    */
  def shelleyToAllegraUtxoPredFailure11_2[E <: EraTag](
      failure: ShelleyUtxoPredFailure[E]
  ): AllegraUtxoPredFailure[E] =
    shelleyToAllegra(failure)(AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(_))

  /** Both builds' `shelleyToAllegraUtxoPredFailure`, which differ only in `bootAddrAttrsTooBig`,
    * the bootstrap attributes' failure as Allegra's.
    */
  private def shelleyToAllegra[E <: EraTag](failure: ShelleyUtxoPredFailure[E])(
      bootAddrAttrsTooBig: NonEmptyList[TxOut[E]] => AllegraUtxoPredFailure[E]
  ): AllegraUtxoPredFailure[E] = failure match
    case ShelleyUtxoPredFailure.BadInputsUTxO(ins) => AllegraUtxoPredFailure.BadInputsUTxO(ins)
    case ShelleyUtxoPredFailure.ExpiredUTxO(Mismatch(ttl, current)) =>
      AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(ValidityInterval(None, Some(ttl)), current)
    case ShelleyUtxoPredFailure.MaxTxSizeUTxO(m)    => AllegraUtxoPredFailure.MaxTxSizeUTxO(m)
    case ShelleyUtxoPredFailure.InputSetEmptyUTxO() => AllegraUtxoPredFailure.InputSetEmptyUTxO()
    case ShelleyUtxoPredFailure.FeeTooSmallUTxO(m)  => AllegraUtxoPredFailure.FeeTooSmallUTxO(m)
    case ShelleyUtxoPredFailure.ValueNotConservedUTxO(m) =>
      AllegraUtxoPredFailure.ValueNotConservedUTxO(m)
    case ShelleyUtxoPredFailure.WrongNetwork(n, as) => AllegraUtxoPredFailure.WrongNetwork(n, as)
    case ShelleyUtxoPredFailure.WrongNetworkWithdrawal(n, as) =>
      AllegraUtxoPredFailure.WrongNetworkWithdrawal(n, as)
    case ShelleyUtxoPredFailure.OutputTooSmallUTxO(x) =>
      AllegraUtxoPredFailure.OutputTooSmallUTxO(x)
    case ShelleyUtxoPredFailure.UpdateFailure(x) => AllegraUtxoPredFailure.UpdateFailure(x)
    case ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs) => bootAddrAttrsTooBig(outs)

  /** `injectFailure` of `InjectRuleFailure "UTXO" ShelleyUtxoPredFailure AllegraEra`
    * (`Allegra/Rules/Utxo.hs:97-98`, cardano-ledger f649f975): `shelleyToAllegraUtxoPredFailure`,
    * 11.1's ([[shelleyToAllegraUtxoPredFailure11_1]]).
    */
  val injectShelleyFailure11_1: InjectShelleyUtxoFailure[Allegra] =
    InjectShelleyUtxoFailure[Allegra](shelleyToAllegraUtxoPredFailure11_1[Allegra])

  /** The same injection at cardano-ledger 29a7d656 (the 11.2 build) and 9df9f98c (the Leios build)
    * (`Allegra/Rules/Utxo.hs:97-98` at 9df9f98c): those builds' `shelleyToAllegraUtxoPredFailure`
    * ([[shelleyToAllegraUtxoPredFailure11_2]]).
    */
  val injectShelleyFailure11_2: InjectShelleyUtxoFailure[Allegra] =
    InjectShelleyUtxoFailure[Allegra](shelleyToAllegraUtxoPredFailure11_2[Allegra])

  /** The injection of the build `build`, until the builds are types (`BuildRules`,
    * docs/design/reference-builds-as-types.md, #1063).
    */
  def injectShelleyFailure(build: ReferenceBuild): InjectShelleyUtxoFailure[Allegra] =
    build match
      case ReferenceBuild.Release11_1 => injectShelleyFailure11_1
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        injectShelleyFailure11_2

  /** `validateOutsideValidityIntervalUTxO` (`Allegra/Rules/Utxo.hs:230-237`, cardano-ledger
    * f649f975), with `inInterval` (`Allegra/Scripts.hs:504-509`): from `invalidBefore`, and before
    * `invalidHereafter`.
    */
  def validateOutsideValidityIntervalUTxO[E <: EraTag, L <: TxLevel](
      slot: BigInt,
      body: TxBody[L, E]
  )(using
      b: AllegraEraTxBody[E],
      l: b.Level[L]
  ): Test[AllegraUtxoPredFailure.OutsideValidityIntervalUTxO[E]] =
    val vi = b.vldt(body)
    Test.failureUnless(
      vi.invalidBefore.forall(_ <= slot) && vi.invalidHereafter.forall(slot < _),
      new AllegraUtxoPredFailure.OutsideValidityIntervalUTxO[E](vi, slot)
    )

  /** `validateOutputTooBigUTxO` (`Allegra/Rules/Utxo.hs:239-258`, cardano-ledger f649f975): the
    * outputs `txouts` creates whose value takes more than 4,000 bytes serialised, in the order of
    * the outputs (`Map.elems`, by their inputs). A value's serialised size is the size of the
    * encoding the node keeps of it (`Value.serializedSize`), the reference's at every major these
    * eras run at (`serialize version`, [[AlonzoUtxo.validateOutputTooBigUTxO]]), so the parameters
    * are not read here.
    */
  def validateOutputTooBigUTxO[E <: EraTag](@unused pp: PParams[E], outputs: UTxO[E])(using
      o: EraTxOut[E],
      s: StoredTxOut[E]
  ): Test[AllegraUtxoPredFailure.OutputTooBigUTxO[E]] =
    val outputsTooBig =
      elems(outputs).filter(out => BigInt(s.storedValue(o.value(out)).serializedSize) > MaxValSize)
    Test.failureOnJust(NonEmptyList.fromList(outputsTooBig.toList))(
      new AllegraUtxoPredFailure.OutputTooBigUTxO[E](_)
    )

  /** `maxValSize = 4000 :: Int64` (`Allegra/Rules/Utxo.hs:251`, cardano-ledger f649f975). */
  private val MaxValSize = BigInt(4000)

  /** `validateOutputTooSmallUTxO` (`Allegra/Rules/Utxo.hs:260-278`, cardano-ledger f649f975): the
    * outputs `txouts` creates whose value is pointwise below `inject` of their least lovelace
    * (`getMinCoinTxOut`, [[MinCoinTxOut]]), in the order of the outputs. Against `inject` of a coin
    * `pointwise (<)` is the lovelace below the least and every quantity below zero
    * ([[Val.pointwiseInject]]), so an output holding an asset is not too small, whatever its
    * lovelace.
    */
  def validateOutputTooSmallUTxO[E <: EraTag](pp: PParams[E], outputs: UTxO[E])(using
      o: EraTxOut[E],
      m: MinCoinTxOut[E]
  ): Test[AllegraUtxoPredFailure.OutputTooSmallUTxO[E]] =
    val outputsTooSmall = elems(outputs).filter(txOut =>
      o.valueOps.pointwiseInject(_ < _, o.value(txOut), m.getMinCoinTxOut(pp, txOut))
    )
    Test.failureOnJust(NonEmptyList.fromList(outputsTooSmall.toList))(
      new AllegraUtxoPredFailure.OutputTooSmallUTxO[E](_)
    )

  /** `Map.elems` of a set of outputs: its outputs in the order of their inputs. */
  private def elems[E <: EraTag](utxo: UTxO[E]): Vector[TxOut[E]] =
    utxo.unUTxO.toVector.sortBy(_._1).map(_._2)

  /** `utxoTransition` (`Allegra/Rules/Utxo.hs:148-225`, cardano-ledger f649f975; the same at
    * 9df9f98c, `:155-232`), Allegra's UTXO, which Mary runs (`EraRule "UTXO" MaryEra = Allegra.UTXO
    * MaryEra`, `Mary/Era.hs:71`): its predicates in the reference's order, each with `runTest`, so
    * under either validation policy, every failure recorded, Shelley's injected as the era's by
    * build (`context.injectShelley`, [[injectShelleyFailure]], [[MaryUtxo.injectShelleyFailure]]);
    * between them PPUP as a sub-rule (`trans`), its failures and events embedded in UTXO's
    * ([[EmbedPpupInUtxo]]); then the change of the state (`Shelley.updateUTxOState`) from the state
    * the transition was given, whatever was recorded, its deposits and outputs told as UTXO's
    * events.
    *
    * Shelley's predicates but the time to live, which the validity interval replaces, and the
    * outputs' sizes, which Allegra adds. The networks are checked on the body's outputs, the sizes,
    * the least lovelace and the bootstrap attributes on those `txouts` creates, in the order of
    * their inputs, which is the outputs' order. The governance state, the reads of stored outputs,
    * the slot and the defects are as in Shelley's ([[ShelleyUtxo.utxoInductive]]).
    */
  def utxoTransition[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      e: EraUTxO[E],
      b: AllegraEraTxBody[E] & ShelleyEraTxBody[E],
      c: EraCertState[E],
      p: EraPParamsToBabbage[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      m: MinCoinTxOut[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      embed: EmbedPpupInUtxo[E, AllegraUtxoEvent[E]],
      ask: Ask[F, Globals],
      state: Stateful[F, UTxOState[E]],
      gov: Stateful[F, ShelleyGovState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[AllegraUtxoEvent[E]]],
      ledgerDefect: Raise[F, LedgerDefect],
      defect: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val t = e.txOf
    val top = b.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    val inputs = b.inputs[TxLevel.Top](txBody)(using top)
    given EraTxOut[E] = b.outputsOf
    def beforePpup(utxo: UTxO[E]): Test[UtxoPredFailure[E]] =
      Test.all(
        injected(
          validateOutsideValidityIntervalUTxO[E, TxLevel.Top](env.slot, txBody)(using b, b.top)
        ),
        context.shelley(
          Test.all[ShelleyUtxoPredFailure[E]](
            ShelleyUtxo.validateInputSetEmptyUTxO[E, TxLevel.Top](txBody)(using b, top),
            ShelleyUtxo.validateFeeTooSmallUTxO(env.pp, tx, utxo),
            ShelleyUtxo.validateBadInputsUTxO(utxo, inputs),
            ShelleyUtxo.validateWrongNetwork(
              context.netId,
              b.outputs[TxLevel.Top](txBody)(using top)
            ),
            ShelleyUtxo.validateWrongNetworkWithdrawal[E, TxLevel.Top](context.netId, txBody)(using
              b,
              top
            ),
            ShelleyUtxo.validateValueNotConservedUTxO(env.pp, utxo, env.certState, txBody)
          )
        )
      )
    // the predicates after PPUP and the outputs they read (`txouts`), a value that is computed only
    // when forced, as in Shelley's ([[ShelleyUtxo.utxoInductive]])
    val afterPpup: Eval[Test[UtxoPredFailure[E]]] = Eval.later {
      val outputs = UTxOs.txouts[E, TxLevel.Top](txBody)(using b, top)
      Test.all(
        injected(validateOutputTooSmallUTxO(env.pp, outputs)),
        injected(validateOutputTooBigUTxO(env.pp, outputs)),
        context.shelley(
          Test.all[ShelleyUtxoPredFailure[E]](
            ShelleyUtxo.validateOutputBootAddrAttrsTooBig(elems(outputs)),
            ShelleyUtxo.validateMaxTxSizeUTxO[E, TxLevel.Top](env.pp, tx)(using t, t.bodyOf.top, p)
          )
        )
      )
    }
    for
      slot <- ShelleyUtxo.vocab[F, SlotNo](SlotNo.fromBigInt(env.slot))
      utxoState <- state.get
      _ <- Sts.validating[F, UtxoPredFailure[E]](
        stored
          .readAt(utxoState.utxo.utxo, inputs)
          .flatMap(utxo => Sts.runTest[F, UtxoPredFailure[E]](beforePpup(utxo)))
      )
      _ <- ShelleyUtxo.transPpup[F, E, AllegraUtxoEvent[E]](slot, env, txBody)
      _ <- Sts.runTest[F, UtxoPredFailure[E]](afterPpup.value)
      next <- ShelleyUtxo.updateUTxOState[F, E](
        env.pp,
        txBody,
        env.certState,
        depositChange =>
          events.tell(
            Chain.one(
              AllegraUtxoEvent.TotalDeposits(b.id[TxLevel.Top](txBody)(using top), depositChange)
            )
          ),
        (consumed, created) =>
          events.tell(Chain.one(AllegraUtxoEvent.TxUTxODiff(consumed, created))),
        utxoState
      )
      _ <- state.set(next)
    yield ()

/** Mary's UTXO, which is Allegra's (`Mary/Rules/Utxo.hs`, cardano-ledger f649f975: instances only;
  * [[AllegraUtxo.utxoTransition]]).
  */
object MaryUtxo:
  /** `injectFailure` of `InjectRuleFailure "UTXO" Shelley.ShelleyUtxoPredFailure MaryEra`
    * (`Mary/Rules/Utxo.hs:18-19`, cardano-ledger f649f975): Allegra's
    * `shelleyToAllegraUtxoPredFailure`, 11.1's
    * ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1]]).
    */
  val injectShelleyFailure11_1: InjectShelleyUtxoFailure[Mary] =
    InjectShelleyUtxoFailure[Mary](AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1[Mary])

  /** The same injection at cardano-ledger 29a7d656 and 9df9f98c (`Mary/Rules/Utxo.hs:18-19` at
    * 9df9f98c), those builds' ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2]]).
    */
  val injectShelleyFailure11_2: InjectShelleyUtxoFailure[Mary] =
    InjectShelleyUtxoFailure[Mary](AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2[Mary])

  /** The injection of the build `build`, until the builds are types (`BuildRules`,
    * docs/design/reference-builds-as-types.md, #1063).
    */
  def injectShelleyFailure(build: ReferenceBuild): InjectShelleyUtxoFailure[Mary] =
    build match
      case ReferenceBuild.Release11_1 => injectShelleyFailure11_1
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        injectShelleyFailure11_2

/** Whether Alonzo's UTXO counts the collateral inputs of a transaction
  * (`validateTooManyCollateralInputs`): 12.0 does, after the execution units and before UTXOS
  * (`Alonzo/Rules/Utxo.hs:575`, cardano-ledger 89d02d31); 11.1 and 11.2 have only its comment there
  * (`:570`, cardano-ledger f649f975), and the Leios build is kept as it was at its earlier pin
  * (`:581`, cardano-ledger 9df9f98c), though its pin of rc-2026w51 counts them too (`:575`,
  * cardano-ledger 8261c3ff).
  */
private[rules] enum CollateralCount derives CanEqual:
  case Unchecked, Checked

private[rules] object CollateralCount:
  /** What the build `build` does. */
  def of(build: ReferenceBuild): CollateralCount = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => Unchecked
    case ReferenceBuild.Release12_0                                                     => Checked

/** Alonzo's predicates of UTXO (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs`,
  * cardano-ledger f649f975).
  */
object AlonzoUtxo:
  /** `allegraToAlonzoUtxoPredFailure` (`Alonzo/Rules/Utxo.hs:730-750`, cardano-ledger f649f975):
    * each failure as Alonzo's own; PPUP's made UTXOS's by the era's injection (`injectFailure
    * @"UTXOS"`,
    *   [[InjectUtxosFailure]]) and wrapped as `UtxosFailure`; Allegra's outputs too big given the
    *   sizes 0 and 0.
    */
  def allegraToAlonzoUtxoPredFailure[E <: EraTag](failure: AllegraUtxoPredFailure[E])(using
      inject: InjectUtxosFailure[PpupPredFailure[E], E]
  ): AlonzoUtxoPredFailure[E] = failure match
    case AllegraUtxoPredFailure.BadInputsUTxO(x) => AlonzoUtxoPredFailure.BadInputsUTxO(x)
    case AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slotNo) =>
      AlonzoUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slotNo)
    case AllegraUtxoPredFailure.MaxTxSizeUTxO(m)    => AlonzoUtxoPredFailure.MaxTxSizeUTxO(m)
    case AllegraUtxoPredFailure.InputSetEmptyUTxO() => AlonzoUtxoPredFailure.InputSetEmptyUTxO()
    case AllegraUtxoPredFailure.FeeTooSmallUTxO(m)  => AlonzoUtxoPredFailure.FeeTooSmallUTxO(m)
    case AllegraUtxoPredFailure.ValueNotConservedUTxO(m) =>
      AlonzoUtxoPredFailure.ValueNotConservedUTxO(m)
    case AllegraUtxoPredFailure.WrongNetwork(x, y) => AlonzoUtxoPredFailure.WrongNetwork(x, y)
    case AllegraUtxoPredFailure.WrongNetworkWithdrawal(x, y) =>
      AlonzoUtxoPredFailure.WrongNetworkWithdrawal(x, y)
    case AllegraUtxoPredFailure.OutputTooSmallUTxO(x) => AlonzoUtxoPredFailure.OutputTooSmallUTxO(x)
    case AllegraUtxoPredFailure.UpdateFailure(x) =>
      AlonzoUtxoPredFailure.UtxosFailure(inject.injectFailure(x))
    case AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(xs) =>
      AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(xs)
    case AllegraUtxoPredFailure.OutputTooBigUTxO(xs) =>
      AlonzoUtxoPredFailure.OutputTooBigUTxO(xs.map((0, 0, _)))

  /** `feesOK` (`Alonzo/Rules/Utxo.hs:278-302`, cardano-ledger f649f975): the fee at least the
    * minimum (`getMinFeeTxUtxo`), and the collateral of a transaction with redeemers
    * ([[validateCollateral]]), Alonzo's, which has no return.
    */
  def feesOK[E <: EraTag](pp: PParams[E], tx: Tx[TxLevel.Top, E], u: UTxO[E])(using
      e: EraUTxO[E],
      b: AlonzoEraTxBody[E],
      w: AlonzoEraTxWits[E],
      p: AlonzoEraPParams[E]
  ): Test[AlonzoUtxoPredFailure[E]] =
    val txBody = e.txOf.body[TxLevel.Top](tx)(using e.txOf.bodyOf.top)
    val collateral = b.collateralInputs(txBody)
    val utxoCollateral = u.unUTxO.filter((in, _) => collateral.contains(in))
    val theFee = b.fee(txBody)
    val minFee = e.getMinFeeTxUtxo[TxLevel.Top](pp, tx, u)(using e.txOf.bodyOf.top)
    Test.all[AlonzoUtxoPredFailure[E]](
      Test.failureUnless(
        minFee.value <= theFee.value,
        AlonzoUtxoPredFailure.FeeTooSmallUTxO(Mismatch(theFee, minFee))
      ),
      if w.rdmrsTxWits(e.txOf.wits[TxLevel.Top](tx)(using e.txOf.bodyOf.top)).entries.isEmpty
      then Test.pass
      else validateCollateral(pp, txBody, utxoCollateral)
    )

  /** `validateCollateral` (`Alonzo/Rules/Utxo.hs:304-324`, cardano-ledger f649f975): the collateral
    * locked by keys, enough, ada only and not empty, in that order (Babbage's checks the assets
    * before the balance, [[BabbageUtxo.validateTotalCollateral]]); the balance is the collateral
    * outputs' lovelace added up as `sumAllCoin` adds it.
    */
  def validateCollateral[E <: EraTag](
      pp: PParams[E],
      txb: TxBody[TxLevel.Top, E],
      utxoCollateral: Map[TxIn, TxOut[E]]
  )(using b: EraTxBody[E], p: AlonzoEraPParams[E]): Test[AlonzoUtxoPredFailure[E]] =
    given EraTxOut[E] = b.outputsOf
    val bal = sumAllCoin(utxoCollateral.values)
    Test.all[AlonzoUtxoPredFailure[E]](
      validateScriptsNotPaidUTxO(utxoCollateral),
      validateInsufficientCollateral(pp, txb, bal),
      validateCollateralContainsNonADA(utxoCollateral.values),
      Test.failureUnless(utxoCollateral.nonEmpty, new AlonzoUtxoPredFailure.NoCollateralInputs[E]())
    )

  /** `validateCollateralContainsNonADA` (`Alonzo/Rules/Utxo.hs:353-359`, cardano-ledger f649f975):
    * every collateral output ada only; the failure names their balance (`sumAllValue`).
    */
  def validateCollateralContainsNonADA[E <: EraTag](collateralTxOuts: Iterable[TxOut[E]])(using
      o: EraTxOut[E]
  ): Test[AlonzoUtxoPredFailure.CollateralContainsNonADA[E]] =
    Test.failureUnless(
      collateralTxOuts.forall(out => o.valueOps.isAdaOnly(o.value(out))),
      new AlonzoUtxoPredFailure.CollateralContainsNonADA[E](UTxOs.sumAllValue(collateralTxOuts))
    )

  /** `validateOutputTooSmallUTxO` (`Alonzo/Rules/Utxo.hs:390-405`, cardano-ledger f649f975): the
    * outputs whose value is not pointwise at least `inject` of their least lovelace
    * (`getMinCoinTxOut`, Alonzo's by the words of the entry, [[AlonzoTxOuts.getMinCoinTxOut]]), in
    * their order. Against `inject` of a coin `pointwise (>=)` is the coin at least the least
    * lovelace and every quantity at least zero, as in [[BabbageUtxo.validateOutputTooSmallUTxO]].
    */
  def validateOutputTooSmallUTxO[E <: EraTag](pp: PParams[E], outputs: Vector[TxOut[E]])(using
      o: AlonzoEraTxOut[E],
      p: AlonzoEraPParamsExactAlonzo[E],
      v: Value[E] =:= MultiAssetValue
  ): Test[AlonzoUtxoPredFailure.OutputTooSmallUTxO[E]] =
    val outputsTooSmall = outputs.filterNot { txOut =>
      val value = v(o.value(txOut))
      value.lovelace >= AlonzoTxOuts.getMinCoinTxOut(pp, txOut).value &&
      value.assets.valuesIterator.forall(_.valuesIterator.forall(_ >= 0))
    }
    Test.failureOnJust(NonEmptyList.fromList(outputsTooSmall.toList))(
      new AlonzoUtxoPredFailure.OutputTooSmallUTxO[E](_)
    )

  /** `validateWrongNetworkInTxBody` (`Alonzo/Rules/Utxo.hs:436-446`, cardano-ledger f649f975). */
  def validateWrongNetworkInTxBody[E <: EraTag, L <: TxLevel](netId: Network, body: TxBody[L, E])(
      using
      b: AlonzoEraTxBody[E],
      l: b.Level[L]
  ): Test[AlonzoUtxoPredFailure.WrongNetworkInTxBody[E]] =
    b.networkId(body)
      .fold(Test.pass[AlonzoUtxoPredFailure.WrongNetworkInTxBody[E]])(bid =>
        Test.failureUnless(
          bid == netId,
          new AlonzoUtxoPredFailure.WrongNetworkInTxBody[E](Mismatch(bid, netId))
        )
      )

  /** `validateTooManyCollateralInputs` (`Alonzo/Rules/Utxo.hs:470-481`, cardano-ledger f649f975):
    * at most `ppMaxCollateralInputs` collateral inputs, counted as a set and the count narrowed to
    * a `Word16`, as the reference compares it.
    */
  def validateTooManyCollateralInputs[E <: EraTag](pp: PParams[E], body: TxBody[TxLevel.Top, E])(
      using
      b: AlonzoEraTxBody[E],
      p: AlonzoEraPParams[E]
  ): Test[AlonzoUtxoPredFailure.TooManyCollateralInputs[E]] =
    val maxColl = PParams.lensHKD[E].andThen(p.hkdMaxCollateralInputsL[Identity]).get(pp)
    // `fromIntegral . Set.size`: the size narrowed to a `Word16`, so modulo 2^16
    val numColl = Unsigned.wrapping[W16](BigInt(b.collateralInputs(body).size))
    Test.failureUnless(
      numColl.value <= maxColl.value,
      new AlonzoUtxoPredFailure.TooManyCollateralInputs[E](Mismatch(numColl, maxColl))
    )

  /** `isKeyHashAddr` and `vKeyLocked` (`Alonzo/Rules/Utxo.hs:252-266`, cardano-ledger f649f975): an
    * output locked by a key, a bootstrap address's included.
    */
  def vKeyLocked[E <: EraTag](out: TxOut[E])(using o: EraTxOut[E]): Boolean =
    o.address(out).kind match
      case Address.Kind.Shelley(_, Credential.Key(_), _, _)    => true
      case Address.Kind.Shelley(_, Credential.Script(_), _, _) => false
      case Address.Kind.Byron(_)                               => true

  /** `validateScriptsNotPaidUTxO` (`Alonzo/Rules/Utxo.hs:327-332`, cardano-ledger f649f975): the
    * collateral outputs not locked by a key.
    */
  def validateScriptsNotPaidUTxO[E <: EraTag](utxoCollateral: Map[TxIn, TxOut[E]])(using
      o: EraTxOut[E]
  ): Test[AlonzoUtxoPredFailure.ScriptsNotPaidUTxO[E]] =
    Test.failureOnJust(
      NonEmptyMap.fromMap(SortedMap.from(utxoCollateral.filterNot((_, out) => vKeyLocked(out))))
    )(new AlonzoUtxoPredFailure.ScriptsNotPaidUTxO[E](_))

  /** `validateInsufficientCollateral` (`Alonzo/Rules/Utxo.hs:335-350`, cardano-ledger f649f975): a
    * hundred times the balance at least the fee times `ppCollateralPercentage`; the failure names
    * the least balance, rounded up.
    */
  def validateInsufficientCollateral[E <: EraTag](
      pp: PParams[E],
      body: TxBody[TxLevel.Top, E],
      bal: BigInt
  )(using
      b: EraTxBody[E],
      p: AlonzoEraPParams[E]
  ): Test[AlonzoUtxoPredFailure.InsufficientCollateral[E]] =
    val txfee = b.fee(body).value
    val collPerc = AlonzoEraPParams.ppCollateralPercentageL[E].get(pp).value
    Test.failureUnless(
      bal * 100 >= collPerc * txfee,
      new AlonzoUtxoPredFailure.InsufficientCollateral[E](
        DeltaCoin(bal),
        Coin(Rational(collPerc * txfee, 100).ceil)
      )
    )

  /** `validateExUnitsTooBigUTxO` (`Alonzo/Rules/Utxo.hs:451-465`, cardano-ledger f649f975;
    * `:464-476` at 9df9f98c): the transaction's units (`getTotalExUnits`, at f649f975 `totExUnits`)
    * pointwise at most `ppMaxTxExUnits`.
    */
  def validateExUnitsTooBigUTxO[E <: EraTag, L <: TxLevel](pp: PParams[E], tx: Tx[L, E])(using
      t: AlonzoEraTx[E],
      l: t.bodyOf.Level[L],
      p: AlonzoEraPParams[E]
  ): Test[AlonzoUtxoPredFailure.ExUnitsTooBigUTxO[E]] =
    val maxTxExUnits = AlonzoEraPParams.ppMaxTxExUnitsL[E].get(pp).units
    val totalExUnits = t.getTotalExUnits[L](tx)
    Test.failureUnless(
      totalExUnits.fits(maxTxExUnits),
      new AlonzoUtxoPredFailure.ExUnitsTooBigUTxO[E](Mismatch(totalExUnits, maxTxExUnits))
    )

  /** `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:362-385`, cardano-ledger f649f975): the end
    * of the validity interval of a transaction with redeemers translates to a time, through the
    * epoch information `ei` (the era history, from the ledger's system start `sysSt`) extended
    * linearly from the current slot (`unsafeLinearExtendEpochInfo`, cardano-base 060819b5
    * `cardano-slotting/src/Cardano/Slotting/EpochInfo/Extend.hs:23-77`,
    * [[xyz.kd5ujc.scarab.ledger.PosixClock.Extended]]). The extension fails only where the current
    * slot is past `ei`, so an end past the horizon alone passes.
    */
  def validateOutsideForecast[E <: EraTag, L <: TxLevel](
      ei: Horizon,
      slotNo: BigInt,
      sysSt: SystemStart,
      tx: Tx[L, E]
  )(using
      t: AlonzoEraTx[E],
      l: t.bodyOf.Level[L]
  ): Test[AlonzoUtxoPredFailure.OutsideForecast[E]] =
    t.bodyOf.vldt(t.body(tx)).invalidHereafter match
      case Some(ifj) if t.witsOf.rdmrsTxWits(t.wits(tx)).entries.nonEmpty =>
        val extended = PosixClock.Extended(slotNo, PosixClock.Forecast(sysSt, ei))
        Test.failureUnless(
          extended.posix(ifj).isRight,
          new AlonzoUtxoPredFailure.OutsideForecast[E](ifj)
        )
      case _ => Test.pass

  /** `validateOutputTooBigUTxO` (`Alonzo/Rules/Utxo.hs:412-431`, cardano-ledger f649f975): the
    * outputs whose value takes more than `ppMaxValSize` bytes serialised, collected by a left fold
    * that puts each one in front, so the last first. A value's serialised size is the size of the
    * encoding the node keeps of it (`Value.serializedSize`), which is the encoding of `MaryValue`
    * (`Mary/Value.hs:342-350`, cardano-ledger f649f975) from protocol major 2, where a map of more
    * than 23 entries is indefinite (cardano-ledger-binary `Encoding/Encoder.hs:402-407`,
    * cardano-ledger f649f975); every major an era with this check runs at is 5 or more.
    */
  def validateOutputTooBigUTxO[E <: EraTag](pp: PParams[E], outputs: Vector[TxOut[E]])(using
      o: EraTxOut[E],
      p: AlonzoEraPParams[E],
      s: StoredTxOut[E]
  ): Test[AlonzoUtxoPredFailure.OutputTooBigUTxO[E]] =
    val maxValSize = AlonzoEraPParams.ppMaxValSizeL[E].get(pp).value
    val outputsTooBig = outputs.foldLeft(List.empty[(Int, Int, TxOut[E])]) { (ans, txOut) =>
      val serSize = s.storedValue(o.value(txOut)).serializedSize
      if BigInt(serSize) > maxValSize then (serSize, maxValSize.toInt, txOut) :: ans
      else ans
    }
    Test.failureOnJust(NonEmptyList.fromList(outputsTooBig))(
      new AlonzoUtxoPredFailure.OutputTooBigUTxO[E](_)
    )

  /** `updateUTxOState` (`Alonzo/Rules/Utxo.hs:751-784`, cardano-ledger f649f975): a transaction
    * flagged valid changes the state as Shelley's does, its deposits and outputs told as UTXO's
    * events; one flagged invalid spends its collateral inputs the set holds and pays their lovelace
    * as fees (`sumAllCoin`), and their stake is deleted. Alonzo has no collateral return.
    */
  def updateUTxOState[F[_]: Monad, E <: EraTag](
      pp: PParams[E],
      certState: CertState[E],
      tx: Tx[TxLevel.Top, E],
      utxoState: UTxOState[E]
  )(using
      t: AlonzoEraTx[E],
      b: AlonzoEraTxBody[E],
      c: EraCertState[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      events: Tell[F, Chain[AlonzoUtxoEvent[E]]],
      raise: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[UTxOState[E]] =
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    t.isValid(tx) match
      case IsPhase2Valid.Phase2Valid =>
        ShelleyUtxo.updateUTxOState[F, E](
          pp,
          txBody,
          certState,
          depositChange =>
            events.tell(
              Chain.one(
                AlonzoUtxoEvent.TotalDeposits(b.id[TxLevel.Top](txBody)(using b.top), depositChange)
              )
            ),
          (consumed, created) =>
            events.tell(Chain.one(AlonzoUtxoEvent.TxUTxODiff(consumed, created))),
          utxoState
        )
      case IsPhase2Valid.Phase2Invalid =>
        val (utxoKeep, utxoDel) =
          ShelleyUtxo.extractKeys(utxoState.utxo.utxo, b.collateralInputs(txBody))
        for
          deleted <- stored.read(utxoDel)
          instantStake <- ShelleyUtxo.vocab[F, xyz.kd5ujc.scarab.ledger.state.InstantStake[E]](
            k.deleteInstantStake(deleted, utxoState.instantStake)
          )
        yield utxoState.copy(
          utxo = UtxoTables(utxoKeep),
          fees =
            Coin(utxoState.fees.value + sumAllCoin[E](deleted.unUTxO.values)(using b.outputsOf)),
          instantStake = instantStake
        )

  /** `sumAllCoin` (`libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:207-212`,
    * cardano-ledger f649f975): the outputs' lovelace added up in a `Word64` that wraps (`foldMap'
    * getCoinWord64`).
    */
  def sumAllCoin[E <: EraTag](outs: Iterable[TxOut[E]])(using o: EraTxOut[E]): BigInt =
    outs.iterator.map(out => o.valueOps.coin(o.value(out)).value).sum % (BigInt(1) << 64)

  /** `injectFailure` of `InjectRuleFailure "UTXO" ShelleyUtxoPredFailure AlonzoEra`
    * (`Alonzo/Rules/Utxo.hs:183-184`, cardano-ledger f649f975): `allegraToAlonzoUtxoPredFailure .
    * shelleyToAllegraUtxoPredFailure`, with Allegra's injection of 11.1
    * ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1]]).
    */
  val injectShelleyFailure11_1: InjectShelleyUtxoFailure[Alonzo] =
    InjectShelleyUtxoFailure[Alonzo](f =>
      allegraToAlonzoUtxoPredFailure[Alonzo](AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1(f))
    )

  /** The same injection at cardano-ledger 29a7d656 (the 11.2 build) and 9df9f98c (the Leios build)
    * (`Alonzo/Rules/Utxo.hs:188-189` at 9df9f98c), with Allegra's injection of those builds
    * ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2]]).
    */
  val injectShelleyFailure11_2: InjectShelleyUtxoFailure[Alonzo] =
    InjectShelleyUtxoFailure[Alonzo](f =>
      allegraToAlonzoUtxoPredFailure[Alonzo](AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2(f))
    )

  /** The injection of the build `build`, until the builds are types (`BuildRules`,
    * docs/design/reference-builds-as-types.md, #1063).
    */
  def injectShelleyFailure(build: ReferenceBuild): InjectShelleyUtxoFailure[Alonzo] =
    build match
      case ReferenceBuild.Release11_1 => injectShelleyFailure11_1
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        injectShelleyFailure11_2

  /** `utxoTransition` (`Alonzo/Rules/Utxo.hs:486-576`, cardano-ledger f649f975; the same at
    * 9df9f98c, `:497-587`): UTXO's predicates in the reference's order, every failure recorded,
    * those it runs with `runTestOnSignal` only when the policy validates the signal, Shelley's
    * failures the era's injection of them by build and the others' the era's injections; then UTXOS
    * as a sub-rule (`trans`) with the slot, the parameters and the certificate state, on the
    * governance state, its failures and events embedded in UTXO's ([[EmbedUtxosInUtxo]]); then the
    * change of the state (`updateUTxOState`) from the state the transition was given, whatever was
    * recorded, as the reference's does.
    *
    * Alonzo's predicates are not Babbage's (`babbageUtxoValidation`,
    * `Babbage/Rules/Utxo.hs:325-412`, cardano-ledger f649f975): no inputs are also reference inputs
    * to refuse, the inputs the set must hold are the spent and collateral ones, the collateral has
    * no return and its checks are Alonzo's ([[feesOK]]), the least lovelace of an output is by the
    * words of its entry and is checked of the outputs alone, as is their size, and the number of
    * collateral inputs is checked by 12.0 alone ([[CollateralCount]]).
    *
    * The governance state, the reads of stored outputs and the defects are as in Babbage's
    * ([[BabbageUtxo.utxoTransition]]): the slot is converted to the `SlotNo` UTXOS's environment
    * holds before any predicate, and the outputs of the spent and collateral inputs are read from
    * the store into the era for the predicates only, inside their validating part.
    */
  def utxoTransition[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: AlonzoEraTxBody[E],
      sb: ShelleyEraTxBody[E],
      c: EraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      px: AlonzoEraPParamsExactAlonzo[E],
      p: EraPParamsToBabbage[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      u: AlonzoEraUTxO[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      utxos: InjectAlonzoUtxos[E],
      ppup: EmbedPpupInUtxos[E],
      embed: EmbedUtxosInUtxo[E],
      ask: Ask[F, Globals],
      state: Stateful[F, UTxOState[E]],
      gov: Stateful[F, ShelleyGovState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[AlonzoUtxoEvent[E]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      ledgerDefect: Raise[F, LedgerDefect],
      deferral: Phase2Deferral[F, E],
      defect: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E],
      alonzoContext: ContextError[E] =:= AlonzoContextError[E]
  ): F[Unit] =
    val top = b.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    val inputsAndCollateral = b.inputs[TxLevel.Top](txBody)(using top) ++ b.collateralInputs(txBody)
    val outputs = b.outputs[TxLevel.Top](txBody)(using top)
    given AlonzoEraTxOut[E] = b.outputsOf
    given Judge[F, UtxosPredFailure[E]] = judge.contramap(embed.wrapFailed)
    given Tell[F, Chain[UtxosEvent[E]]] = new Tell[F, Chain[UtxosEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[UtxosEvent[E]]): F[Unit] = events.tell(l.map(embed.wrapEvent))
    def predicates(utxo: UTxO[E], count: CollateralCount): Test[UtxoPredFailure[E]] =
      Test.all(
        injected(
          AllegraUtxo.validateOutsideValidityIntervalUTxO[E, TxLevel.Top](env.slot, txBody)(using
            b,
            top
          )
        ),
        injected(
          validateOutsideForecast[E, TxLevel.Top](
            context.epochInfo,
            env.slot,
            context.systemStart,
            tx
          )(using t, t.bodyOf.top)
        ),
        context.onSignal(
          context.shelley(
            ShelleyUtxo.validateInputSetEmptyUTxO[E, TxLevel.Top](txBody)(using b, top)
          )
        ),
        injected(feesOK(env.pp, tx, utxo)),
        context.shelley(ShelleyUtxo.validateBadInputsUTxO(utxo, inputsAndCollateral)),
        context.shelley(
          ShelleyUtxo.validateValueNotConservedUTxO(env.pp, utxo, env.certState, txBody)
        ),
        injected(validateOutputTooSmallUTxO(env.pp, outputs)),
        injected(validateOutputTooBigUTxO(env.pp, outputs)),
        context.onSignal(context.shelley(ShelleyUtxo.validateOutputBootAddrAttrsTooBig(outputs))),
        context.onSignal(context.shelley(ShelleyUtxo.validateWrongNetwork(context.netId, outputs))),
        context.onSignal(
          context.shelley(
            ShelleyUtxo.validateWrongNetworkWithdrawal[E, TxLevel.Top](context.netId, txBody)(using
              b,
              top
            )
          )
        ),
        context.onSignal(
          injected(
            validateWrongNetworkInTxBody[E, TxLevel.Top](context.netId, txBody)(using b, top)
          )
        ),
        context.onSignal(
          context.shelley(
            ShelleyUtxo.validateMaxTxSizeUTxO[E, TxLevel.Top](env.pp, tx)(using
              t,
              t.bodyOf.top,
              pa
            )
          )
        ),
        injected(validateExUnitsTooBigUTxO[E, TxLevel.Top](env.pp, tx)(using t, t.bodyOf.top)),
        count match
          case CollateralCount.Unchecked => Test.pass
          case CollateralCount.Checked =>
            injected(validateTooManyCollateralInputs(env.pp, txBody))
      )
    for
      globals <- ask.ask[Globals]
      // the slot UTXOS's environment holds, before any predicate, so that a slot outside a `SlotNo`
      // is raised whatever the judgment records first
      slot <- ShelleyUtxo.vocab[F, SlotNo](SlotNo.fromBigInt(env.slot))
      utxoState <- state.get
      // the outputs of the spent and collateral inputs are read only for the predicates
      // (`ValidateNone`); the change of the state reads those it spends itself
      _ <- Sts.validating[F, UtxoPredFailure[E]](
        stored
          .readAt(utxoState.utxo.utxo, inputsAndCollateral)
          .flatMap(utxo =>
            Sts.runTest[F, UtxoPredFailure[E]](
              predicates(utxo, CollateralCount.of(globals.ledger.referenceBuild))
            )
          )
      )
      _ <- judge.nest(
        AlonzoUtxos.utxosTransition[F, E](
          UtxosEnv[E](slot, env.pp, env.certState),
          stAnnTx,
          context.validation
        )
      )
      next <- updateUTxOState[F, E](env.pp, env.certState, tx, utxoState)
      _ <- state.set(next)
    yield ()

/** The failures of Alonzo's type that Babbage's `validateTotalCollateral` reports, each predicate
  * it runs declaring its own: the injection it asks for need only take these.
  */
type CollateralFailure[E <: EraTag] = AlonzoUtxoPredFailure.ScriptsNotPaidUTxO[E] |
  AlonzoUtxoPredFailure.CollateralContainsNonADA[E] |
  AlonzoUtxoPredFailure.InsufficientCollateral[E] | AlonzoUtxoPredFailure.NoCollateralInputs[E]

/** Babbage's predicates of UTXO (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs`,
  * cardano-ledger f649f975).
  */
object BabbageUtxo:
  /** `disjointRefInputs` (`Babbage/Rules/Utxo.hs:200-214`, cardano-ledger f649f975): the inputs
    * that are also reference inputs, refused above Babbage's highest version and below 11, so at 9
    * and 10.
    */
  def disjointRefInputs[E <: EraTag](
      pp: PParams[E],
      inputs: Set[TxIn],
      refInputs: Set[TxIn]
  )(using p: EraPParams[E]): Test[BabbageUtxoPredFailure[E]] =
    val major = p.ppProtocolVersionL.get(pp).pvMajor.value
    if major > BabbageProtVerHigh && major < 11 then
      Test.failureOnJust(NonEmptyList.fromList(inputs.intersect(refInputs).toList.sorted))(
        BabbageUtxoPredFailure.BabbageNonDisjointRefInputs(_)
      )
    else Test.pass

  /** `eraProtVerHigh @BabbageEra` (`type ProtVerHigh BabbageEra = 8`,
    * `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:125`,
    * cardano-ledger f649f975).
    */
  private val BabbageProtVerHigh = 8

  /** The number of values of a `Word64`, by which `sumAllCoin` 's sum wraps. */
  private val Word64Values = BigInt(1) << 64

  /** `feesOK` (`Babbage/Rules/Utxo.hs:168-197`, cardano-ledger f649f975): the fee at least the
    * minimum (`getMinFeeTxUtxo`), and the collateral of a transaction with redeemers.
    */
  def feesOK[E <: EraTag](pp: PParams[E], tx: Tx[TxLevel.Top, E], u: UTxO[E])(using
      e: EraUTxO[E],
      b: BabbageEraTxBody[E],
      w: AlonzoEraTxWits[E],
      p: AlonzoEraPParams[E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E]
  ): Test[UtxoPredFailure[E]] =
    val txBody = e.txOf.body[TxLevel.Top](tx)(using e.txOf.bodyOf.top)
    val collateral = b.collateralInputs(txBody)
    val utxoCollateral = u.unUTxO.filter((in, _) => collateral.contains(in))
    val theFee = b.fee(txBody)
    val minFee = e.getMinFeeTxUtxo[TxLevel.Top](pp, tx, u)(using e.txOf.bodyOf.top)
    Test.all(
      Test.failureUnless(
        minFee.value <= theFee.value,
        alonzo.injectFailure(AlonzoUtxoPredFailure.FeeTooSmallUTxO(Mismatch(theFee, minFee)))
      ),
      if w.rdmrsTxWits(e.txOf.wits[TxLevel.Top](tx)(using e.txOf.bodyOf.top)).entries.isEmpty
      then Test.pass
      else validateTotalCollateral(pp, txBody, utxoCollateral)
    )

  /** `validateTotalCollateral` (`Babbage/Rules/Utxo.hs:216-241`, cardano-ledger f649f975): the
    * collateral locked by keys, ada only once the return is taken off, enough, equal to the
    * declared total if there is one, and not empty.
    */
  def validateTotalCollateral[E <: EraTag](
      pp: PParams[E],
      txBody: TxBody[TxLevel.Top, E],
      utxoCollateral: Map[TxIn, TxOut[E]]
  )(using
      b: BabbageEraTxBody[E],
      p: AlonzoEraPParams[E],
      alonzo: InjectUtxoFailure[CollateralFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure.IncorrectTotalCollateralField[E], E]
  ): Test[UtxoPredFailure[E]] =
    given EraTxOut[E] = b.outputsOf
    val bal = collAdaBalance(txBody, utxoCollateral)
    Test.all(
      injected(AlonzoUtxo.validateScriptsNotPaidUTxO(utxoCollateral)),
      injected(validateCollateralContainsNonADA(txBody, utxoCollateral)),
      injected(AlonzoUtxo.validateInsufficientCollateral(pp, txBody, bal)),
      injected(validateCollateralEqBalance[E](bal, b.totalCollateral(txBody))),
      injected(
        Test.failureUnless(
          utxoCollateral.nonEmpty,
          new AlonzoUtxoPredFailure.NoCollateralInputs[E]()
        )
      )
    )

  /** `validateCollateralContainsNonADA` (`Babbage/Rules/Utxo.hs:253-292`, cardano-ledger f649f975):
    * the collateral ada only, or its assets all sent to the return; the failure names the return's
    * value if the collateral outputs are ada only, else their balance.
    */
  def validateCollateralContainsNonADA[E <: EraTag](
      txBody: TxBody[TxLevel.Top, E],
      utxoCollateral: Map[TxIn, TxOut[E]]
  )(using b: BabbageEraTxBody[E]): Test[AlonzoUtxoPredFailure.CollateralContainsNonADA[E]] =
    val o = b.outputsOf
    val v = o.valueOps
    given EraTxOut[E] = o
    val ret = b.sizedCollateralReturn(txBody).map(_.value)
    def areAllAdaOnly(outs: Iterable[TxOut[E]]) = outs.forall(out => v.isAdaOnly(o.value(out)))
    val utxoCollateralHasOnlyAda = areAllAdaOnly(utxoCollateral.values)
    val collateralBalance = UTxOs.sumAllValue(utxoCollateral.values)
    val totalCollateralBalance =
      ret.fold(collateralBalance)(r => v.minus(collateralBalance, o.value(r)))
    val onlyAdaInCollateral =
      (utxoCollateralHasOnlyAda && areAllAdaOnly(ret)) || v.isAdaOnly(totalCollateralBalance)
    val valueWithNonAda = ret match
      case Some(r) if utxoCollateralHasOnlyAda => o.value(r)
      case _                                   => collateralBalance
    Test.failureUnless(
      onlyAdaInCollateral,
      new AlonzoUtxoPredFailure.CollateralContainsNonADA[E](valueWithNonAda)
    )

  /** `validateCollateralEqBalance` (`Babbage/Rules/Utxo.hs:294-300`, cardano-ledger f649f975): the
    * balance equal to the declared total collateral, if the body declares one.
    */
  def validateCollateralEqBalance[E <: EraTag](
      bal: BigInt,
      txcoll: Option[Coin]
  ): Test[BabbageUtxoPredFailure.IncorrectTotalCollateralField[E]] =
    txcoll.fold(Test.pass[BabbageUtxoPredFailure.IncorrectTotalCollateralField[E]])(tc =>
      Test.failureUnless(
        bal == tc.value,
        new BabbageUtxoPredFailure.IncorrectTotalCollateralField[E](DeltaCoin(bal), tc)
      )
    )

  /** `collAdaBalance` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:30-41`,
    * cardano-ledger f649f975): the lovelace of the collateral outputs less the return's, a
    * `DeltaCoin`. The outputs' lovelace is added up as `sumAllCoin` adds it, in a `Word64` that
    * wraps (`State/UTxO.hs:207-212`, cardano-ledger f649f975). Collateral outputs are distinct
    * entries of the UTxO set, so their sum is at most the supply, far below 2^64, and no reachable
    * input wraps.
    */
  def collAdaBalance[E <: EraTag](
      txBody: TxBody[TxLevel.Top, E],
      utxoCollateral: Map[TxIn, TxOut[E]]
  )(using b: BabbageEraTxBody[E]): BigInt =
    val o = b.outputsOf
    val colbal =
      utxoCollateral.valuesIterator.map(out => o.valueOps.coin(o.value(out)).value).sum %
        Word64Values
    b.sizedCollateralReturn(txBody)
      .fold(colbal)(r => colbal - o.valueOps.coin(o.value(r.value)).value)

  /** `babbageUtxoValidation` (`Babbage/Rules/Utxo.hs:325-412`, cardano-ledger f649f975): UTXO's
    * predicates in the reference's order, every failure accumulated. The tests the reference runs
    * with `runTestOnSignal` run only when the policy validates the signal, and the failures of
    * Shelley's predicates are the era's injection of them and the others' the era's injections
    * (`InjectRuleFailure "UTXO"`). The reference reads the transaction of its signal, the annotated
    * transaction ([[ConwayUtxo.conwayUtxoTransition]]); it is given here.
    */
  def babbageUtxoValidation[E <: EraTag](
      env: UtxoEnv[E],
      utxo: UTxO[E],
      tx: Tx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: BabbageEraTxBody[E],
      c: EraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      pb: BabbageEraPParams[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E]
  ): Test[UtxoPredFailure[E]] =
    val top = b.top
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    val allSizedOutputs = b.allSizedOutputs[TxLevel.Top](txBody)(using top)
    val allOutputs = allSizedOutputs.map(_.value)
    given EraTxOut[E] = b.outputsOf
    Test.all(
      injected(
        disjointRefInputs(
          env.pp,
          b.inputs[TxLevel.Top](txBody)(using top),
          b.referenceInputs[TxLevel.Top](txBody)(using top)
        )
      ),
      injected(
        AllegraUtxo.validateOutsideValidityIntervalUTxO[E, TxLevel.Top](env.slot, txBody)(using
          b,
          top
        )
      ),
      injected(
        AlonzoUtxo.validateOutsideForecast[E, TxLevel.Top](
          context.epochInfo,
          env.slot,
          context.systemStart,
          tx
        )(using t, t.bodyOf.top)
      ),
      context.onSignal(
        context.shelley(
          ShelleyUtxo.validateInputSetEmptyUTxO[E, TxLevel.Top](txBody)(using b, top)
        )
      ),
      feesOK(env.pp, tx, utxo),
      context.shelley(ShelleyUtxo.validateBadInputsUTxO(utxo, b.allInputs(txBody))),
      context.shelley(
        ShelleyUtxo.validateValueNotConservedUTxO(env.pp, utxo, env.certState, txBody)
      ),
      injected(validateOutputTooSmallUTxO(env.pp, allSizedOutputs)),
      injected(AlonzoUtxo.validateOutputTooBigUTxO(env.pp, allOutputs)),
      context.onSignal(context.shelley(ShelleyUtxo.validateOutputBootAddrAttrsTooBig(allOutputs))),
      context.onSignal(
        context.shelley(ShelleyUtxo.validateWrongNetwork(context.netId, allOutputs))
      ),
      context.onSignal(
        context.shelley(
          ShelleyUtxo.validateWrongNetworkWithdrawal[E, TxLevel.Top](context.netId, txBody)(using
            b,
            top
          )
        )
      ),
      context.onSignal(
        injected(
          AlonzoUtxo.validateWrongNetworkInTxBody[E, TxLevel.Top](context.netId, txBody)(using
            b,
            top
          )
        )
      ),
      context.onSignal(
        context.shelley(
          ShelleyUtxo.validateMaxTxSizeUTxO[E, TxLevel.Top](env.pp, tx)(using t, t.bodyOf.top)
        )
      ),
      injected(
        AlonzoUtxo.validateExUnitsTooBigUTxO[E, TxLevel.Top](env.pp, tx)(using t, t.bodyOf.top)
      ),
      injected(AlonzoUtxo.validateTooManyCollateralInputs(env.pp, txBody))
    )

  /** `validateOutputTooSmallUTxO` (`Babbage/Rules/Utxo.hs:302-323`, cardano-ledger f649f975): the
    * outputs whose value is not pointwise at least `inject` of their least lovelace
    * (`getMinCoinSizedTxOut`, Babbage's [[BabbageTxOuts.babbageMinUTxOValue]]), with that least
    * lovelace. Against `inject` of a coin, whose asset map is empty, `pointwise (>=)` is the coin
    * at least the least lovelace and every quantity at least zero: `pointWise` of a map against an
    * empty one tests each value against zero (`Data/CanonicalMaps.hs:104-106`, cardano-ledger
    * f649f975), so the order of the maps' trees does not enter.
    */
  def validateOutputTooSmallUTxO[E <: EraTag](pp: PParams[E], outs: Vector[Sized[TxOut[E]]])(using
      o: EraTxOut[E],
      p: BabbageEraPParams[E],
      v: Value[E] =:= MultiAssetValue
  ): Test[BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO[E]] =
    val outsWithMin = outs.map(out => (out.value, BabbageTxOuts.babbageMinUTxOValue(pp, out)))
    val outputsTooSmall = outsWithMin.filterNot { (out, minSize) =>
      val value = v(o.value(out))
      value.lovelace >= minSize.value && value.assets.valuesIterator.forall(
        _.valuesIterator.forall(_ >= 0)
      )
    }
    Test.failureOnJust(NonEmptyList.fromList(outputsTooSmall.toList))(
      new BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO[E](_)
    )

  /** `collOuts` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:43-50`, cardano-ledger
    * f649f975): the collateral return, if the body has one, at [[mkCollateralTxIn]], as
    * [[xyz.kd5ujc.scarab.ledger.TxIn.collOuts]] places it.
    */
  def collOuts[E <: EraTag](txBody: TxBody[TxLevel.Top, E])(using
      b: BabbageEraTxBody[E]
  ): UTxO[E] =
    UTxO(
      TxIn
        .collOuts(
          b.id[TxLevel.Top](txBody)(using b.top),
          b.outputs[TxLevel.Top](txBody)(using b.top).length,
          b.sizedCollateralReturn(txBody).map(_.value)
        )
        .toMap
    )

  /** `mkCollateralTxIn` (`Babbage/Collateral.hs:52-60`, cardano-ledger f649f975): the body's id at
    * the index after its outputs, `maxBound` (65,535) where that index is not a `TxIx`
    * ([[xyz.kd5ujc.scarab.ledger.TxIn.mkCollateralTxIn]]).
    */
  def mkCollateralTxIn[E <: EraTag, L <: TxLevel](txBody: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L]
  ): TxIn =
    TxIn.mkCollateralTxIn(b.id[L](txBody), b.outputs[L](txBody).length)

  /** `updateUTxOState` (`Babbage/Rules/Utxo.hs:449-486`, cardano-ledger f649f975): a transaction
    * flagged valid changes the state as Shelley's does, its deposits and outputs told as UTXO's
    * events; one flagged invalid spends its collateral inputs the set holds, creates its collateral
    * return ([[collOuts]]), pays their lovelace less the return's as fees ([[collAdaBalance]]), and
    * changes the instant stake by the return added and then the collateral deleted.
    */
  def updateUTxOState[F[_]: Monad, E <: EraTag](
      pp: PParams[E],
      certState: CertState[E],
      tx: Tx[TxLevel.Top, E],
      utxoState: UTxOState[E]
  )(using
      t: AlonzoEraTx[E],
      b: BabbageEraTxBody[E],
      c: EraCertState[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      events: Tell[F, Chain[AlonzoUtxoEvent[E]]],
      raise: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[UTxOState[E]] =
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    t.isValid(tx) match
      case IsPhase2Valid.Phase2Valid =>
        ShelleyUtxo.updateUTxOState[F, E](
          pp,
          txBody,
          certState,
          depositChange =>
            events.tell(
              Chain.one(
                AlonzoUtxoEvent.TotalDeposits(b.id[TxLevel.Top](txBody)(using b.top), depositChange)
              )
            ),
          (consumed, created) =>
            events.tell(Chain.one(AlonzoUtxoEvent.TxUTxODiff(consumed, created))),
          utxoState
        )
      case IsPhase2Valid.Phase2Invalid =>
        val (utxoKeep, utxoDel) =
          ShelleyUtxo.extractKeys(utxoState.utxo.utxo, b.collateralInputs(txBody))
        val collouts = collOuts(txBody)
        for
          deleted <- stored.read(utxoDel)
          collateralFees = collAdaBalance(txBody, deleted.unUTxO)
          instantStake <- ShelleyUtxo.vocab[F, xyz.kd5ujc.scarab.ledger.state.InstantStake[E]](
            k.addInstantStake(collouts, utxoState.instantStake)
              .flatMap(k.deleteInstantStake(deleted, _))
          )
        yield utxoState.copy(
          utxo = UtxoTables(ShelleyUtxo.union(utxoKeep, collouts)),
          fees = Coin(utxoState.fees.value + collateralFees),
          instantStake = instantStake
        )

  /** `injectFailure` of `InjectRuleFailure "UTXO" ShelleyUtxoPredFailure BabbageEra`
    * (`Babbage/Rules/Utxo.hs:110-114`, cardano-ledger f649f975): `AlonzoInBabbageUtxoPredFailure .
    * allegraToAlonzoUtxoPredFailure . shelleyToAllegraUtxoPredFailure`, with Allegra's injection of
    * 11.1 ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1]]).
    */
  val injectShelleyFailure11_1: InjectShelleyUtxoFailure[Babbage] =
    InjectShelleyUtxoFailure[Babbage](f =>
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
        AlonzoUtxo.allegraToAlonzoUtxoPredFailure[Babbage](
          AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1(f)
        )
      )
    )

  /** The same injection at cardano-ledger 29a7d656 (the 11.2 build) and 9df9f98c (the Leios build)
    * (`Babbage/Rules/Utxo.hs:115-119` at 9df9f98c), with Allegra's injection of those builds
    * ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2]]).
    */
  val injectShelleyFailure11_2: InjectShelleyUtxoFailure[Babbage] =
    InjectShelleyUtxoFailure[Babbage](f =>
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
        AlonzoUtxo.allegraToAlonzoUtxoPredFailure[Babbage](
          AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2(f)
        )
      )
    )

  /** The injection of the build `build`, until the builds are types (`BuildRules`,
    * docs/design/reference-builds-as-types.md, #1063).
    */
  def injectShelleyFailure(build: ReferenceBuild): InjectShelleyUtxoFailure[Babbage] =
    build match
      case ReferenceBuild.Release11_1 => injectShelleyFailure11_1
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        injectShelleyFailure11_2

  /** `utxoTransition` (`Babbage/Rules/Utxo.hs:415-447`, cardano-ledger f649f975; the same at
    * 9df9f98c, `:430-462`): UTXO's predicates (`babbageUtxoValidation`), every failure recorded;
    * then UTXOS as a sub-rule (`trans`) with the slot, the parameters and the certificate state, on
    * the governance state, its failures and events embedded in UTXO's ([[EmbedUtxosInUtxo]]); then
    * the change of the state (`updateUTxOState`) from the state the transition was given. The state
    * changes whatever was recorded, as the reference's does: a refused transaction's state is the
    * caller's to drop.
    *
    * The governance state UTXOS changes is the era's record ([[ShelleyGovState]]), where the node's
    * UTxO state keeps it in its stored form: the caller holds the era's record (`gov`) and writes
    * it back over the stored one (`ShelleyGovStateRecord.toStored`), so the transition leaves the
    * stored form in `state` as it was (the reference's `utxosGovStateL .~`). As in Conway's UTXO,
    * only the outputs of the body's inputs, collateral inputs and reference inputs are read from
    * the store into the era for the predicates, inside their validating part, as Dijkstra's UTXO
    * reads its, so a judgment of `ValidateNone` skips that read; the state update reads what it
    * spends (a valid transaction's inputs, an invalid one's collateral). A stored output the era
    * does not read, a change of the instant stake outside the state's vocabulary and a slot outside
    * a `SlotNo`, converted before any predicate, are raised ([[UtxoStateDefect]]), as is a script
    * the evaluator gives no verdict for ([[ScriptVerdictUnavailable]]): none is a verdict of the
    * rules.
    */
  def utxoTransition[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: BabbageEraTxBody[E],
      sb: ShelleyEraTxBody[E],
      c: EraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      pb: BabbageEraPParams[E],
      p: EraPParamsToBabbage[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      u: AlonzoEraUTxO[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E],
      utxos: InjectAlonzoUtxos[E],
      ppup: EmbedPpupInUtxos[E],
      embed: EmbedUtxosInUtxo[E],
      ask: Ask[F, Globals],
      state: Stateful[F, UTxOState[E]],
      gov: Stateful[F, ShelleyGovState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[AlonzoUtxoEvent[E]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      ledgerDefect: Raise[F, LedgerDefect],
      deferral: Phase2Deferral[F, E],
      defect: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    given Judge[F, UtxosPredFailure[E]] = judge.contramap(embed.wrapFailed)
    given Tell[F, Chain[UtxosEvent[E]]] = new Tell[F, Chain[UtxosEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[UtxosEvent[E]]): F[Unit] = events.tell(l.map(embed.wrapEvent))
    for
      // the slot UTXOS's environment holds, before any predicate, so that a slot outside a `SlotNo`
      // is raised whatever the judgment records first
      slot <- ShelleyUtxo.vocab[F, SlotNo](SlotNo.fromBigInt(env.slot))
      utxoState <- state.get
      // the outputs of every input are read only for the predicates (`ValidateNone`); the change of
      // the state reads those it spends itself
      _ <- Sts.validating[F, UtxoPredFailure[E]](
        stored
          .readAt(utxoState.utxo.utxo, b.allInputs(txBody))
          .flatMap(utxo =>
            Sts.runTest[F, UtxoPredFailure[E]](babbageUtxoValidation[E](env, utxo, tx, context))
          )
      )
      _ <- judge.nest(
        BabbageUtxos.utxosTransition[F, E](
          UtxosEnv[E](slot, env.pp, env.certState),
          stAnnTx,
          context.validation
        )
      )
      next <- updateUTxOState[F, E](env.pp, env.certState, tx, utxoState)
      _ <- state.set(next)
    yield ()

/** Conway's functions of UTXO (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs`). */
object ConwayUtxo:
  /** `injectFailure` of `InjectRuleFailure "UTXO" ShelleyUtxoPredFailure ConwayEra`
    * (`Conway/Rules/Utxo.hs:158-161`, cardano-ledger f649f975): `allegraToConwayUtxoPredFailure .
    * shelleyToAllegraUtxoPredFailure`, with Allegra's injection of 11.1
    * ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1]]).
    */
  val injectShelleyFailure11_1: InjectShelleyUtxoFailure[Conway] =
    InjectShelleyUtxoFailure[Conway](f =>
      allegraToConwayUtxoPredFailure[Conway](AllegraUtxo.shelleyToAllegraUtxoPredFailure11_1(f))
    )

  /** The same injection at cardano-ledger 29a7d656 (the 11.2 build) and 9df9f98c (the Leios build)
    * (`Conway/Rules/Utxo.hs:163-166`), with Allegra's injection of those builds
    * ([[AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2]]), through the same
    * `allegraToConwayUtxoPredFailure` (`Conway/Rules/Utxo.hs:424-441` at both).
    */
  val injectShelleyFailure11_2: InjectShelleyUtxoFailure[Conway] =
    InjectShelleyUtxoFailure[Conway](f =>
      allegraToConwayUtxoPredFailure[Conway](AllegraUtxo.shelleyToAllegraUtxoPredFailure11_2(f))
    )

  /** The injection of the build `build`, until the builds are types (`BuildRules`,
    * docs/design/reference-builds-as-types.md, #1063).
    */
  def injectShelleyFailure(build: ReferenceBuild): InjectShelleyUtxoFailure[Conway] =
    build match
      case ReferenceBuild.Release11_1 => injectShelleyFailure11_1
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        injectShelleyFailure11_2

  /** `babbageToConwayUtxoPredFailure` (`Conway/Rules/Utxo.hs:373-381`, cardano-ledger f649f975). */
  def babbageToConwayUtxoPredFailure[E <: EraTag](
      failure: BabbageUtxoPredFailure[E]
  ): ConwayUtxoPredFailure[E] = failure match
    case BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(a) =>
      alonzoToConwayUtxoPredFailure(a)
    case BabbageUtxoPredFailure.IncorrectTotalCollateralField(c1, c2) =>
      ConwayUtxoPredFailure.IncorrectTotalCollateralField(c1, c2)
    case BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO(ts) =>
      ConwayUtxoPredFailure.BabbageOutputTooSmallUTxO(ts)
    case BabbageUtxoPredFailure.BabbageNonDisjointRefInputs(ts) =>
      ConwayUtxoPredFailure.BabbageNonDisjointRefInputs(ts)

  /** `alonzoToConwayUtxoPredFailure` (`Conway/Rules/Utxo.hs:383-407`, cardano-ledger f649f975). */
  def alonzoToConwayUtxoPredFailure[E <: EraTag](
      failure: AlonzoUtxoPredFailure[E]
  ): ConwayUtxoPredFailure[E] = failure match
    case AlonzoUtxoPredFailure.BadInputsUTxO(x) => ConwayUtxoPredFailure.BadInputsUTxO(x)
    case AlonzoUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slotNo) =>
      ConwayUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slotNo)
    case AlonzoUtxoPredFailure.MaxTxSizeUTxO(m)    => ConwayUtxoPredFailure.MaxTxSizeUTxO(m)
    case AlonzoUtxoPredFailure.InputSetEmptyUTxO() => ConwayUtxoPredFailure.InputSetEmptyUTxO()
    case AlonzoUtxoPredFailure.FeeTooSmallUTxO(m)  => ConwayUtxoPredFailure.FeeTooSmallUTxO(m)
    case AlonzoUtxoPredFailure.ValueNotConservedUTxO(m) =>
      ConwayUtxoPredFailure.ValueNotConservedUTxO(m)
    case AlonzoUtxoPredFailure.WrongNetwork(x, y) => ConwayUtxoPredFailure.WrongNetwork(x, y)
    case AlonzoUtxoPredFailure.WrongNetworkWithdrawal(x, y) =>
      ConwayUtxoPredFailure.WrongNetworkWithdrawal(x, y)
    case AlonzoUtxoPredFailure.OutputTooSmallUTxO(x) => ConwayUtxoPredFailure.OutputTooSmallUTxO(x)
    case AlonzoUtxoPredFailure.UtxosFailure(x)       => ConwayUtxoPredFailure.UtxosFailure(x)
    case AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(xs) =>
      ConwayUtxoPredFailure.OutputBootAddrAttrsTooBig(xs)
    case AlonzoUtxoPredFailure.OutputTooBigUTxO(xs) => ConwayUtxoPredFailure.OutputTooBigUTxO(xs)
    case AlonzoUtxoPredFailure.InsufficientCollateral(c1, c2) =>
      ConwayUtxoPredFailure.InsufficientCollateral(c1, c2)
    case AlonzoUtxoPredFailure.ScriptsNotPaidUTxO(u) => ConwayUtxoPredFailure.ScriptsNotPaidUTxO(u)
    case AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(m)  => ConwayUtxoPredFailure.ExUnitsTooBigUTxO(m)
    case AlonzoUtxoPredFailure.CollateralContainsNonADA(v) =>
      ConwayUtxoPredFailure.CollateralContainsNonADA(v)
    case AlonzoUtxoPredFailure.WrongNetworkInTxBody(m) =>
      ConwayUtxoPredFailure.WrongNetworkInTxBody(m)
    case AlonzoUtxoPredFailure.OutsideForecast(sno) => ConwayUtxoPredFailure.OutsideForecast(sno)
    case AlonzoUtxoPredFailure.TooManyCollateralInputs(m) =>
      ConwayUtxoPredFailure.TooManyCollateralInputs(m)
    case AlonzoUtxoPredFailure.NoCollateralInputs() => ConwayUtxoPredFailure.NoCollateralInputs()

  /** `allegraToConwayUtxoPredFailure` (`Conway/Rules/Utxo.hs:409-426`, cardano-ledger f649f975):
    * PPUP's failure has no value where the era has no PPUP (`absurdEraRule`), which `void`
    * witnesses, and Allegra's outputs too big are given the sizes 0 and 0.
    */
  def allegraToConwayUtxoPredFailure[E <: EraTag](failure: AllegraUtxoPredFailure[E])(using
      void: PpupPredFailure[E] =:= Nothing
  ): ConwayUtxoPredFailure[E] = failure match
    case AllegraUtxoPredFailure.BadInputsUTxO(x) => ConwayUtxoPredFailure.BadInputsUTxO(x)
    case AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slotNo) =>
      ConwayUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slotNo)
    case AllegraUtxoPredFailure.MaxTxSizeUTxO(m)    => ConwayUtxoPredFailure.MaxTxSizeUTxO(m)
    case AllegraUtxoPredFailure.InputSetEmptyUTxO() => ConwayUtxoPredFailure.InputSetEmptyUTxO()
    case AllegraUtxoPredFailure.FeeTooSmallUTxO(m)  => ConwayUtxoPredFailure.FeeTooSmallUTxO(m)
    case AllegraUtxoPredFailure.ValueNotConservedUTxO(m) =>
      ConwayUtxoPredFailure.ValueNotConservedUTxO(m)
    case AllegraUtxoPredFailure.WrongNetwork(x, y) => ConwayUtxoPredFailure.WrongNetwork(x, y)
    case AllegraUtxoPredFailure.WrongNetworkWithdrawal(x, y) =>
      ConwayUtxoPredFailure.WrongNetworkWithdrawal(x, y)
    case AllegraUtxoPredFailure.OutputTooSmallUTxO(x) =>
      ConwayUtxoPredFailure.OutputTooSmallUTxO(x)
    case AllegraUtxoPredFailure.UpdateFailure(x) => void(x)
    case AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(xs) =>
      ConwayUtxoPredFailure.OutputBootAddrAttrsTooBig(xs)
    case AllegraUtxoPredFailure.OutputTooBigUTxO(xs) =>
      ConwayUtxoPredFailure.OutputTooBigUTxO(xs.map((0, 0, _)))

  /** `updateTreasuryDonation` (`Conway/Rules/Utxo.hs:200-209`, cardano-ledger f649f975): the
    * donation of a transaction flagged valid added to the state's.
    */
  def updateTreasuryDonation[E <: EraTag](tx: Tx[TxLevel.Top, E], utxos: UTxOState[E])(using
      t: AlonzoEraTx[E],
      b: ConwayEraTxBody[E]
  ): UTxOState[E] =
    t.isValid(tx) match
      case IsPhase2Valid.Phase2Valid =>
        utxos.copy(donation =
          Coin(
            utxos.donation.value + b
              .treasuryDonation[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
                b.top
              )
              .value
          )
        )
      case IsPhase2Valid.Phase2Invalid => utxos

  /** `conwayUtxoTransition` (`Conway/Rules/Utxo.hs:211-244`, cardano-ledger f649f975; the same at
    * 29a7d656 and 9df9f98c): UTXO's predicates (`babbageUtxoValidation`), every failure recorded;
    * then UTXOS as a sub-rule (`trans`), its failures and events embedded in UTXO's
    * ([[EmbedUtxosInUtxo]]); then the change of the state (Babbage's `updateUTxOState`) after the
    * donation of a valid transaction (`updateTreasuryDonation`), from the state the transition was
    * given. The state changes whatever was recorded, as the reference's does: a refused
    * transaction's state is the caller's to drop.
    *
    * The reference reads the whole UTxO set; every predicate reads only the outputs of the body's
    * inputs, collateral inputs and reference inputs (`allInputsTxBodyF`), so those are read from
    * the store into the era, which the state keeps in its stored form (design §3.6). A stored
    * output the era does not read, and a change of the instant stake outside the state's
    * vocabulary, are raised ([[UtxoStateDefect]]), as is a script the evaluator gives no verdict
    * for ([[ScriptVerdictUnavailable]]): none is a verdict of the rules.
    */
  def conwayUtxoTransition[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: ConwayEraTxBody[E],
      c: EraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      pb: BabbageEraPParams[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      u: AlonzoEraUTxO[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E],
      utxos: InjectAlonzoUtxos[E],
      embed: EmbedUtxosInUtxo[E],
      state: Stateful[F, UTxOState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[AlonzoUtxoEvent[E]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, E],
      defect: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    given Judge[F, UtxosPredFailure[E]] = judge.contramap(embed.wrapFailed)
    given Tell[F, Chain[UtxosEvent[E]]] = new Tell[F, Chain[UtxosEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[UtxosEvent[E]]): F[Unit] = events.tell(l.map(embed.wrapEvent))
    for
      utxoState <- state.get
      utxo <- stored.readAt(utxoState.utxo.utxo, b.allInputs(txBody))
      _ <- Sts.runTest[F, UtxoPredFailure[E]](
        BabbageUtxo.babbageUtxoValidation[E](env, utxo, tx, context)
      )
      _ <- judge.nest(ConwayUtxos.utxosTransition[F, E](stAnnTx, context.validation))
      next <- BabbageUtxo.updateUTxOState[F, E](
        env.pp,
        env.certState,
        tx,
        updateTreasuryDonation(tx, utxoState)
      )
      _ <- state.set(next)
    yield ()

/** `EraRule "UTXO" era` as UTXOW runs it (`trans @(EraRule "UTXO" era)`,
  * `Shelley/Rules/Utxow.hs:326`, `Babbage/Rules/Utxow.hs:391`, `Alonzo/Rules/Utxow.hs:374`,
  * cardano-ledger f649f975; `:406` and `:386` at 9df9f98c): the UTXO transition of era `E`, for a
  * UTXOW written once over the eras (Shelley's, which Allegra's and Mary's run too,
  * [[ShelleyUtxow.transitionRulesUTXOW]]; Babbage's, which Conway's runs too,
  * [[BabbageUtxow.babbageUtxowTransition]]). What one era's UTXO alone reads is given where the
  * rule is made: the governance state of the eras before Conway, which their PPUP changes, and
  * `Globals`. What UTXOW embeds UTXO through is given by UTXOW at the call (`Embed (EraRule "UTXO"
  * era) (EraRule "UTXOW" era)`): the UTxO state, the judgment of UTXO's failures and the record of
  * its events, each wrapped in UTXOW's. The events are the era's (`Event (EraRule "UTXO" era)`,
  * [[UtxoEvent]]): Shelley's own, Allegra's in Allegra and Mary, Alonzo's from Alonzo. The effect
  * is fixed when the rule is made, as the capabilities it is made with are of that effect.
  */
trait UtxoRule[F[_], E <: EraTag]:
  def utxoTransition(
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  )(using
      state: Stateful[F, UTxOState[E]],
      judge: Judge[F, UtxoPredFailure[E]],
      events: Tell[F, Chain[UtxoEvent[E]]]
  ): F[Unit]

object UtxoRule:
  /** Conway's UTXO ([[ConwayUtxo.conwayUtxoTransition]]) for an era whose UTXO is Conway's, whose
    * events are Alonzo's (`type Event (UTXO era) = AlonzoUtxoEvent era`,
    * `Conway/Rules/Utxo.hs:278`, cardano-ledger f649f975): `event` is that equation of the era's
    * UTXO event (`EraRule "UTXO" era ~ ConwayUTXO era`).
    */
  def conway[F[_]: Monad, E <: EraTag](using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: ConwayEraTxBody[E],
      c: EraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      pb: BabbageEraPParams[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      u: AlonzoEraUTxO[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E],
      utxos: InjectAlonzoUtxos[E],
      embed: EmbedUtxosInUtxo[E],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, E],
      defect: Raise[F, UtxoStateDefect],
      stored: StoredOutputs[F, E],
      event: UtxoEvent[E] =:= AlonzoUtxoEvent[E]
  ): UtxoRule[F, E] = new UtxoRule[F, E]:
    override def utxoTransition(
        env: UtxoEnv[E],
        stAnnTx: StAnnTx[TxLevel.Top, E],
        context: UtxoContext[E]
    )(using
        state: Stateful[F, UTxOState[E]],
        judge: Judge[F, UtxoPredFailure[E]],
        events: Tell[F, Chain[UtxoEvent[E]]]
    ): F[Unit] =
      given Tell[F, Chain[AlonzoUtxoEvent[E]]] =
        event.liftCo[[ev] =>> Tell[F, Chain[ev]]](events)
      ConwayUtxo.conwayUtxoTransition[F, E](env, stAnnTx, context)

  /** `type instance EraRule "UTXO" ConwayEra = UTXO ConwayEra` (`Conway/Era.hs:216`, cardano-ledger
    * f649f975).
    */
  given conwayEra[F[_]: Monad](using
      ScriptEvaluator[F],
      Raise[F, ScriptVerdictUnavailable],
      Phase2Deferral[F, Conway],
      Raise[F, UtxoStateDefect],
      StoredOutputs[F, Conway]
  ): UtxoRule[F, Conway] = conway[F, Conway]

  /** `type instance EraRule "UTXO" BabbageEra = UTXO BabbageEra` (`Babbage/Era.hs:60`,
    * cardano-ledger f649f975): Babbage's UTXO ([[BabbageUtxo.utxoTransition]]) on the governance
    * state `gov`.
    */
  given babbageEra[F[_]: Monad](using
      Ask[F, Globals],
      Stateful[F, ShelleyGovState[Babbage]],
      ScriptEvaluator[F],
      Raise[F, ScriptVerdictUnavailable],
      Raise[F, LedgerDefect],
      Phase2Deferral[F, Babbage],
      Raise[F, UtxoStateDefect],
      StoredOutputs[F, Babbage]
  ): UtxoRule[F, Babbage] = new UtxoRule[F, Babbage]:
    override def utxoTransition(
        env: UtxoEnv[Babbage],
        stAnnTx: StAnnTx[TxLevel.Top, Babbage],
        context: UtxoContext[Babbage]
    )(using
        state: Stateful[F, UTxOState[Babbage]],
        judge: Judge[F, UtxoPredFailure[Babbage]],
        events: Tell[F, Chain[UtxoEvent[Babbage]]]
    ): F[Unit] = BabbageUtxo.utxoTransition[F, Babbage](env, stAnnTx, context)

  /** `type instance EraRule "UTXO" AlonzoEra = UTXO AlonzoEra` (`Alonzo/Era.hs:63`, cardano-ledger
    * f649f975): Alonzo's UTXO ([[AlonzoUtxo.utxoTransition]]) on the governance state `gov`.
    */
  given alonzoEra[F[_]: Monad](using
      Ask[F, Globals],
      Stateful[F, ShelleyGovState[Alonzo]],
      ScriptEvaluator[F],
      Raise[F, ScriptVerdictUnavailable],
      Raise[F, LedgerDefect],
      Phase2Deferral[F, Alonzo],
      Raise[F, UtxoStateDefect],
      StoredOutputs[F, Alonzo]
  ): UtxoRule[F, Alonzo] = new UtxoRule[F, Alonzo]:
    override def utxoTransition(
        env: UtxoEnv[Alonzo],
        stAnnTx: StAnnTx[TxLevel.Top, Alonzo],
        context: UtxoContext[Alonzo]
    )(using
        state: Stateful[F, UTxOState[Alonzo]],
        judge: Judge[F, UtxoPredFailure[Alonzo]],
        events: Tell[F, Chain[UtxoEvent[Alonzo]]]
    ): F[Unit] = AlonzoUtxo.utxoTransition[F, Alonzo](env, stAnnTx, context)

  /** `type instance EraRule "UTXO" ShelleyEra = UTXO ShelleyEra` (`Shelley/Era.hs:227`,
    * cardano-ledger f649f975): Shelley's UTXO ([[ShelleyUtxo.utxoInductive]]) on the governance
    * state `gov`.
    */
  given shelleyEra[F[_]: Monad](using
      Ask[F, Globals],
      Stateful[F, ShelleyGovState[Shelley]],
      Raise[F, LedgerDefect],
      Raise[F, UtxoStateDefect],
      StoredOutputs[F, Shelley]
  ): UtxoRule[F, Shelley] = new UtxoRule[F, Shelley]:
    override def utxoTransition(
        env: UtxoEnv[Shelley],
        stAnnTx: StAnnTx[TxLevel.Top, Shelley],
        context: UtxoContext[Shelley]
    )(using
        state: Stateful[F, UTxOState[Shelley]],
        judge: Judge[F, UtxoPredFailure[Shelley]],
        events: Tell[F, Chain[UtxoEvent[Shelley]]]
    ): F[Unit] = ShelleyUtxo.utxoInductive[F, Shelley](env, stAnnTx, context)

  /** `type instance EraRule "UTXO" AllegraEra = UTXO AllegraEra` (`Allegra/Era.hs:89`,
    * cardano-ledger f649f975): Allegra's UTXO ([[AllegraUtxo.utxoTransition]]) on the governance
    * state `gov`.
    */
  given allegraEra[F[_]: Monad](using
      Ask[F, Globals],
      Stateful[F, ShelleyGovState[Allegra]],
      Raise[F, LedgerDefect],
      Raise[F, UtxoStateDefect],
      StoredOutputs[F, Allegra]
  ): UtxoRule[F, Allegra] = new UtxoRule[F, Allegra]:
    override def utxoTransition(
        env: UtxoEnv[Allegra],
        stAnnTx: StAnnTx[TxLevel.Top, Allegra],
        context: UtxoContext[Allegra]
    )(using
        state: Stateful[F, UTxOState[Allegra]],
        judge: Judge[F, UtxoPredFailure[Allegra]],
        events: Tell[F, Chain[UtxoEvent[Allegra]]]
    ): F[Unit] = AllegraUtxo.utxoTransition[F, Allegra](env, stAnnTx, context)

  /** `type instance EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra` (`Mary/Era.hs:71`,
    * cardano-ledger f649f975): Allegra's UTXO ([[AllegraUtxo.utxoTransition]]) at Mary on the
    * governance state `gov`.
    */
  given maryEra[F[_]: Monad](using
      Ask[F, Globals],
      Stateful[F, ShelleyGovState[Mary]],
      Raise[F, LedgerDefect],
      Raise[F, UtxoStateDefect],
      StoredOutputs[F, Mary]
  ): UtxoRule[F, Mary] = new UtxoRule[F, Mary]:
    override def utxoTransition(
        env: UtxoEnv[Mary],
        stAnnTx: StAnnTx[TxLevel.Top, Mary],
        context: UtxoContext[Mary]
    )(using
        state: Stateful[F, UTxOState[Mary]],
        judge: Judge[F, UtxoPredFailure[Mary]],
        events: Tell[F, Chain[UtxoEvent[Mary]]]
    ): F[Unit] = AllegraUtxo.utxoTransition[F, Mary](env, stAnnTx, context)
