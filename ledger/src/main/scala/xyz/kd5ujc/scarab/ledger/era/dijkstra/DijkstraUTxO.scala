// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import cats.data.NonEmptyList
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.Semantic
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoScriptsNeeded,
  AlonzoUTxO,
  AsItem,
  AsIxItem,
  BabbageUTxO,
  BothLevels,
  CollectError,
  Data,
  DijkstraEraUTxO,
  EraScript,
  EraTx,
  EraTxBody,
  MaryUTxO,
  MultiAssetValue,
  PParams,
  PlutusWithContext,
  Script,
  ScriptsProvided,
  SubOnly,
  Tx,
  TxBody,
  TxLevel,
  UTxO,
  UTxOs,
  Val
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayUTxO
import xyz.kd5ujc.scarab.ledger.state.{
  Coin,
  ConwayCertState,
  Credential,
  Dijkstra,
  Guard,
  KeyHash,
  Network,
  PState,
  StakePool,
  StakePoolParams,
  StakePoolState,
  Staking,
  VRFVerKeyHash
}
import xyz.kd5ujc.scarab.plutus.PlutusData
import xyz.kd5ujc.scarab.plutus.PlutusLanguage as Lang

/** Dijkstra's functions of the UTxO set and its instances of the UTxO classes
  * (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs`, cardano-ledger 9df9f98c). The
  * reference writes them for any era with Dijkstra's classes whose levels are both (`STxLevel l era
  * ~ STxBothLevels l era`); here they are written for Dijkstra, as Conway's `conwayProducedValue`
  * is for Conway, and call the shared functions of the earlier eras.
  */
object DijkstraUTxO:
  /** `poolOwnersWitnessRequired` (`UTxO.hs:181-203`, cardano-ledger 2db03976, 7ec62bae0): whether
    * the owners a pool registration names must witness the transaction. They need not where the
    * certificate re-registers a registered pool with the parameters it has, its waiting ones if any
    * or else its active ones, but for the voting key: an update of the voting key alone, a
    * re-registration that changes nothing and a pool's un-retirement need no owner. The active
    * parameters are read back from the pool's state on the certificate's network
    * (`stakePoolStateToStakePoolParams`, `State/StakePool.hs:335-350`), so the account's network of
    * the active parameters always matches; the waiting parameters keep their own. The fields are
    * compared as the reference's derived `Eq` compares them: the relays and the metadata by what
    * they mean ([[StakePoolParams]]).
    */
  def poolOwnersWitnessRequired(pState: PState)(params: StakePoolParams): Boolean =
    pState.stakePools.get(params.id) match
      // a new pool
      case None => true
      case Some(state) =>
        val latest = pState.future.get(params.id) match
          case Some(future) => OwnersView.of(future)
          case None         => OwnersView.of(params.accountAddress.networkId, state)
        OwnersView.of(params) != latest

  /** The fields of `StakePoolParams` but its voting key (`withoutBlsKey`), as the reference's
    * derived `Eq` compares them; the pool id is the certificate's on both sides.
    */
  private final case class OwnersView(
      vrf: VRFVerKeyHash,
      pledge: Coin,
      cost: Coin,
      margin: Rational,
      network: Network,
      account: Credential[Staking],
      owners: SortedSet[KeyHash[Staking]],
      relays: Semantic,
      metadata: Option[Semantic]
  )

  private object OwnersView:
    def of(p: StakePoolParams): OwnersView =
      OwnersView(
        p.vrf,
        p.pledge,
        p.cost,
        p.margin.rational,
        p.accountAddress.networkId,
        p.accountAddress.id.credential,
        p.owners,
        Semantic.ofBytes(p.relays),
        p.metadata.map(m => Semantic.ofBytes(m.bytes))
      )

    def of(network: Network, s: StakePoolState): OwnersView =
      OwnersView(
        s.vrf,
        s.pledge,
        s.cost,
        s.margin,
        network,
        s.accountId,
        s.owners,
        Semantic.ofBytes(s.relays),
        s.metadata.map(Semantic.ofBytes)
      )

  private val t = EraTx.dijkstra
  private val b = EraTxBody.dijkstra
  private given BothLevels[TxLevel.Top] = BothLevels.Top
  private val ops = summon[Val[MultiAssetValue]]

  private def subBodies(top: TxBody[TxLevel.Top, Dijkstra]): Vector[TxBody[TxLevel.Sub, Dijkstra]] =
    b.subTransactions(top).toVector.map(_.body)

  /** `dijkstraConsumed` (`UTxO.hs:68-77`, cardano-ledger 9df9f98c): what the body consumes with no
    * account's deposit looked up, as Dijkstra's refunds are the ones its certificates declare.
    */
  def dijkstraConsumed[L <: TxLevel](
      pp: PParams[Dijkstra],
      utxo: UTxO[Dijkstra],
      body: TxBody[L, Dijkstra]
  )(using l: BothLevels[L]): MultiAssetValue =
    instance.getConsumedValue[L](pp, _ => None, utxo, body)

  /** `getConsumedDijkstraValue` (`UTxO.hs:79-104`, cardano-ledger 9df9f98c): Mary's consumed value
    * of the body, and at the top level each sub-transaction's consumed value added.
    */
  def getConsumedDijkstraValue[L <: TxLevel](
      pp: PParams[Dijkstra],
      lookupStakingDeposit: Credential[Staking] => Option[Coin],
      utxo: UTxO[Dijkstra],
      body: TxBody[L, Dijkstra]
  )(using l: BothLevels[L]): MultiAssetValue =
    l match
      case BothLevels.Top => ops.sumAll(consumedValues(pp, lookupStakingDeposit, utxo, body))
      case BothLevels.Sub =>
        MaryUTxO.getConsumedMaryValue[Dijkstra, TxLevel.Sub](pp, lookupStakingDeposit, utxo, body)(
          using b
        )

  /** What each body of the batch consumes, the top level's first and then each sub-transaction's in
    * order, each worked out when it is asked for: the sum holds one of them at a time, as the
    * reference's `foldMap'` does (`UTxO.hs:100-113`, cardano-ledger 89d02d31), and not the assets
    * of the whole batch.
    */
  private[dijkstra] def consumedValues(
      pp: PParams[Dijkstra],
      lookupStakingDeposit: Credential[Staking] => Option[Coin],
      utxo: UTxO[Dijkstra],
      body: TxBody[TxLevel.Top, Dijkstra]
  ): Iterator[MultiAssetValue] =
    Iterator(body).map(
      MaryUTxO.getConsumedMaryValue[Dijkstra, TxLevel.Top](pp, lookupStakingDeposit, utxo, _)(using
        b
      )
    ) ++ subBodies(body).iterator.map(
      instance.getConsumedValue[TxLevel.Sub](pp, lookupStakingDeposit, utxo, _)(using
        BothLevels.Sub
      )
    )

  /** `localProducedValue` (`UTxO.hs:130-146`, cardano-ledger 9df9f98c): what one body of a batch
    * produces that is its own, the fee and the certificates' deposits aside: its outputs, its
    * treasury donation, its proposals' deposits, the assets it burns and its direct deposits. The
    * sums here are [[Val.sumAll]], in sorted maps as the reference's: from 12.0 no bound of the
    * decoder limits how many names of an output or a mint share a hash code
    * ([[xyz.kd5ujc.scarab.ledger.Value.CompactBound]]).
    */
  def localProducedValue[L <: TxLevel](pp: PParams[Dijkstra], txBody: TxBody[L, Dijkstra])(using
      l: BothLevels[L]
  ): MultiAssetValue =
    given xyz.kd5ujc.scarab.ledger.era.EraTxOut[Dijkstra] = b.outputsOf
    ops.sumAll(
      Vector(
        UTxOs.sumAllValue(b.outputs[L](txBody)),
        ops.inject(b.treasuryDonation[L](txBody)),
        ops.inject(b.conwayProposalsDeposits[L](pp, txBody)),
        MaryUTxO.burnedMultiAssets[Dijkstra, L](txBody)(using b),
        ops.inject(Coin(b.directDeposits[L](txBody).valuesIterator.map(_.value).sum))
      )
    )

  /** `dijkstraProducedValue` (`UTxO.hs:106-128`, cardano-ledger 9df9f98c): each body's own produced
    * value, the fee, and the deposits of the batch's certificates, the sub-transactions' first and
    * then the top level's, counted together so that a pool registered earlier in the batch pays no
    * deposit again.
    */
  def dijkstraProducedValue(
      pp: PParams[Dijkstra],
      isRegPoolId: KeyHash[StakePool] => Boolean,
      topTxBody: TxBody[TxLevel.Top, Dijkstra]
  ): MultiAssetValue =
    val subs = subBodies(topTxBody)
    val batchTxCerts =
      subs.flatMap(b.certs[TxLevel.Sub](_)(using BothLevels.Sub)) ++ b.certs[TxLevel.Top](topTxBody)
    ops.sumAll(
      Vector(
        localProducedValue[TxLevel.Top](pp, topTxBody),
        ops.sumAll(subs.iterator.map(localProducedValue[TxLevel.Sub](pp, _)(using BothLevels.Sub))),
        ops.inject(b.fee(topTxBody)),
        ops.inject(b.certsOf.getTotalDepositsTxCerts(pp, isRegPoolId, batchTxCerts))
      )
    )

  /** [[dijkstraConsumed]] of a top-level body with its sub-transactions taken out (`txBody &
    * subTransactionsTxBodyL .~ mempty`, as Dijkstra's UTXO and UTXOW read it in the legacy mode,
    * `Dijkstra/Rules/Utxo.hs:380-387` and `Utxow.hs:281-285`, cardano-ledger 9df9f98c): Mary's
    * consumed value of the top level alone. The value reads no id and no bytes of the body, so the
    * body is not made again.
    */
  def dijkstraConsumedWithoutSubTransactions(
      pp: PParams[Dijkstra],
      utxo: UTxO[Dijkstra],
      body: TxBody[TxLevel.Top, Dijkstra]
  ): MultiAssetValue =
    MaryUTxO.getConsumedMaryValue[Dijkstra, TxLevel.Top](pp, _ => None, utxo, body)(using b)

  /** [[dijkstraProducedValue]] of a top-level body with its sub-transactions taken out, as
    * [[dijkstraConsumedWithoutSubTransactions]]: the top level's own produced value, the fee and
    * its certificates' deposits.
    */
  def dijkstraProducedValueWithoutSubTransactions(
      pp: PParams[Dijkstra],
      isRegPoolId: KeyHash[StakePool] => Boolean,
      topTxBody: TxBody[TxLevel.Top, Dijkstra]
  ): MultiAssetValue =
    ops.sumAll(
      Vector(
        localProducedValue[TxLevel.Top](pp, topTxBody),
        ops.inject(b.fee(topTxBody)),
        ops.inject(
          b.certsOf.getTotalDepositsTxCerts(pp, isRegPoolId, b.certs[TxLevel.Top](topTxBody))
        )
      )
    )

  /** [[getDijkstraSupplementalDataHashes]] of a top-level body with its sub-transactions taken out,
    * as [[dijkstraConsumedWithoutSubTransactions]]: Babbage's of the top level alone.
    */
  def getDijkstraSupplementalDataHashesWithoutSubTransactions(
      utxo: UTxO[Dijkstra],
      txBody: TxBody[TxLevel.Top, Dijkstra]
  ): Set[Bytes] =
    BabbageUTxO.getBabbageSupplementalDataHashes[Dijkstra, TxLevel.Top](utxo, txBody)(using b)

  /** `getDijkstraScriptsProvided` (`UTxO.hs:205-219`, cardano-ledger 2db03976, commits 50b641b55
    * and 8ad70261c): of a top-level transaction, the reference scripts of the outputs the batch
    * creates ([[getRefScriptsFromCreatedTxOuts]], CIP-0172), then Babbage's scripts provided of the
    * top level, then each sub-transaction's, the first kept where several have a hash
    * (`Map.unions`). A sub-transaction uses the scripts of its batch.
    */
  def getDijkstraScriptsProvided(
      utxo: UTxO[Dijkstra],
      tx: Tx[TxLevel.Top, Dijkstra]
  ): ScriptsProvided[Dijkstra] =
    def babbage[M <: TxLevel](x: Tx[M, Dijkstra])(using m: BothLevels[M]) =
      BabbageUTxO.getBabbageScriptsProvided[Dijkstra, M](utxo, x)(using t, b, m, m, b.outputsOf)
    val levels =
      getRefScriptsFromCreatedTxOuts(tx.body) +: babbage[TxLevel.Top](tx).unScriptsProvided +:
        b.subTransactions(tx.body)
          .toVector
          .map(sub => babbage[TxLevel.Sub](sub)(using BothLevels.Sub).unScriptsProvided)
    ScriptsProvided(levels.foldLeft(Map.empty[Bytes, Script[Dijkstra]])((all, one) => one ++ all))

  /** `getRefScriptsFromCreatedTxOuts` (`UTxO.hs:221-233`, cardano-ledger 2db03976, commit
    * 8ad70261c): the reference scripts of the outputs the batch creates, which any transaction of
    * the batch can use (CIP-0172): the top level's outputs, its collateral return (its script is
    * part of the transaction whether the output is created or not) and each sub-transaction's
    * outputs, a later one of a hash kept within each and the earlier group kept across them (`<>`
    * of maps).
    */
  def getRefScriptsFromCreatedTxOuts(
      txBody: TxBody[TxLevel.Top, Dijkstra]
  ): Map[Bytes, Script[Dijkstra]] =
    given xyz.kd5ujc.scarab.ledger.era.BabbageEraTxOut[Dijkstra] = b.outputsOf
    val groups =
      BabbageUTxO.getTxOutsReferenceScripts[Dijkstra](b.outputs[TxLevel.Top](txBody)) +:
        BabbageUTxO.getTxOutsReferenceScripts[Dijkstra](b.collateralReturn(txBody).toVector) +:
        subBodies(txBody).map(sub =>
          BabbageUTxO.getTxOutsReferenceScripts[Dijkstra](
            b.outputs[TxLevel.Sub](sub)(using BothLevels.Sub)
          )
        )
    groups.foldLeft(Map.empty[Bytes, Script[Dijkstra]])((all, one) => one ++ all)

  /** `getDijkstraMinFeeTxUtxo` (`UTxO.hs:350-368`, cardano-ledger 2db03976, commit 0e6935f37): the
    * minimum fee of a transaction, the reference scripts of a top-level transaction counted across
    * its batch ([[batchNonDistinctRefScriptsSize]]), a sub-transaction's its own.
    */
  def getDijkstraMinFeeTxUtxo[L <: TxLevel](
      pp: PParams[Dijkstra],
      tx: Tx[L, Dijkstra],
      utxo: UTxO[Dijkstra]
  )(using l: BothLevels[L]): Coin =
    val refScriptsSize = l match
      case BothLevels.Top => batchNonDistinctRefScriptsSize(utxo, tx)
      case BothLevels.Sub =>
        ConwayUTxO.txNonDistinctRefScriptsSize[Dijkstra, TxLevel.Sub](utxo, tx)(using
          t,
          b,
          BothLevels.Sub,
          BothLevels.Sub
        )
    t.getMinFeeTx[L](pp, tx, refScriptsSize)

  /** `getDijkstraScriptsNeeded` (`UTxO.hs:188-198`, cardano-ledger 9df9f98c): Conway's scripts
    * needed, then each guard that is a script, by its position among the guards.
    */
  def getDijkstraScriptsNeeded[L <: TxLevel](utxo: UTxO[Dijkstra], txb: TxBody[L, Dijkstra])(using
      l: BothLevels[L]
  ): AlonzoScriptsNeeded[Dijkstra] =
    val s = EraScript.dijkstra
    val guardingScriptsNeeded = AlonzoScriptsNeeded[Dijkstra](
      AlonzoUTxO
        .zipAsIxItem(b.guards[L](txb).toVector) { case AsIxItem(idx, cred) =>
          credScriptHash(cred).map(sh => (s.mkGuardingPurpose(AsIxItem(idx, sh)), sh.bytes))
        }
        .flatten
    )
    ConwayUTxO.getConwayScriptsNeeded[Dijkstra, L](utxo, txb)(using
      b,
      l,
      s
    ) ++ guardingScriptsNeeded

  private def credScriptHash(c: Credential[Guard]) = c match
    case Credential.ScriptHashObj(h) => Some(h)
    case Credential.KeyHashObj(_)    => None

  /** `getDijkstraSupplementalDataHashes` (`UTxO.hs:213-230`, cardano-ledger 9df9f98c): Babbage's
    * supplemental datums, and at the top level each sub-transaction's too.
    */
  def getDijkstraSupplementalDataHashes[L <: TxLevel](
      utxo: UTxO[Dijkstra],
      txBody: TxBody[L, Dijkstra]
  )(using l: BothLevels[L]): Set[Bytes] =
    l match
      case BothLevels.Top =>
        subBodies(txBody).foldLeft(
          BabbageUTxO.getBabbageSupplementalDataHashes[Dijkstra, TxLevel.Top](utxo, txBody)(using b)
        )((all, sub) =>
          all ++ BabbageUTxO.getBabbageSupplementalDataHashes[Dijkstra, TxLevel.Sub](utxo, sub)(
            using
            b,
            BothLevels.Sub
          )
        )
      case BothLevels.Sub =>
        BabbageUTxO.getBabbageSupplementalDataHashes[Dijkstra, TxLevel.Sub](utxo, txBody)(using b)

  /** `batchNonDistinctRefScriptsSize` (`UTxO.hs:300-314`, cardano-ledger 9df9f98c): the size of the
    * reference scripts of a top-level transaction and of each of its sub-transactions, added up.
    */
  def batchNonDistinctRefScriptsSize(utxo: UTxO[Dijkstra], tx: Tx[TxLevel.Top, Dijkstra]): Long =
    b.subTransactions(tx.body)
      .toVector
      .map(sub =>
        ConwayUTxO.txNonDistinctRefScriptsSize[Dijkstra, TxLevel.Sub](utxo, sub)(using
          t,
          b,
          BothLevels.Sub,
          BothLevels.Sub
        )
      )
      .foldLeft(
        ConwayUTxO.txNonDistinctRefScriptsSize[Dijkstra, TxLevel.Top](utxo, tx)(using t, b)
      )(
        _ + _
      )

  /** `instance EraUTxO DijkstraEra`, `instance AlonzoEraUTxO DijkstraEra` and `instance
    * DijkstraEraUTxO DijkstraEra` (`UTxO.hs:148-163, 200-211, 291-298`, cardano-ledger 9df9f98c).
    */
  lazy val instance: DijkstraEraUTxO[Dijkstra] { val txOf: EraTx.dijkstra.type } =
    new DijkstraEraUTxO[Dijkstra]:
      override val txOf: EraTx.dijkstra.type = EraTx.dijkstra
      // `getConsumedValue = getConsumedDijkstraValue`, `UTxO.hs:151`, cardano-ledger 9df9f98c
      override def getConsumedValue[L <: TxLevel](
          pp: PParams[Dijkstra],
          lookupStakingDeposit: Credential[Staking] => Option[Coin],
          utxo: UTxO[Dijkstra],
          body: TxBody[L, Dijkstra]
      )(using l: BothLevels[L]): MultiAssetValue =
        getConsumedDijkstraValue[L](pp, lookupStakingDeposit, utxo, body)
      // `getProducedValue = dijkstraProducedValue`, `UTxO.hs:153`, cardano-ledger 9df9f98c
      override def getProducedValue(
          pp: PParams[Dijkstra],
          isPoolRegistered: KeyHash[StakePool] => Boolean,
          body: TxBody[TxLevel.Top, Dijkstra]
      ): MultiAssetValue = dijkstraProducedValue(pp, isPoolRegistered, body)
      // `getScriptsProvided = getDijkstraScriptsProvided`, `UTxO.hs:164`, cardano-ledger 2db03976
      override def getScriptsProvided(
          utxo: UTxO[Dijkstra],
          tx: Tx[TxLevel.Top, Dijkstra]
      ): ScriptsProvided[Dijkstra] = getDijkstraScriptsProvided(utxo, tx)
      // `getScriptsNeeded = getDijkstraScriptsNeeded`, `UTxO.hs:157`, cardano-ledger 9df9f98c
      override def getScriptsNeeded[L <: TxLevel](utxo: UTxO[Dijkstra], body: TxBody[L, Dijkstra])(
          using l: BothLevels[L]
      ): AlonzoScriptsNeeded[Dijkstra] = getDijkstraScriptsNeeded[L](utxo, body)
      // `getScriptsHashesNeeded = getAlonzoScriptsHashesNeeded`, `UTxO.hs:159`, cardano-ledger 9df9f98c
      override def getScriptsHashesNeeded(
          scriptsNeeded: AlonzoScriptsNeeded[Dijkstra]
      ): Set[Bytes] =
        AlonzoUTxO.getAlonzoScriptsHashesNeeded(scriptsNeeded)
      // `getWitsVKeyNeeded certState = getConwayWitsVKeyNeededWith (poolOwnersWitnessRequired
      // (certState ^. certPStateL))`, `UTxO.hs:170-171`, cardano-ledger 2db03976 (7ec62bae0)
      override def getWitsVKeyNeeded[L <: TxLevel](
          certState: ConwayCertState,
          utxo: UTxO[Dijkstra],
          body: TxBody[L, Dijkstra]
      )(using l: BothLevels[L]): Set[Bytes] =
        ConwayUTxO.getConwayWitsVKeyNeededWith[Dijkstra, L](
          poolOwnersWitnessRequired(certState.pState)
        )(utxo, body)(using b, l)
      // `getMinFeeTxUtxo = getDijkstraMinFeeTxUtxo`, `UTxO.hs:173`, cardano-ledger 2db03976; the
      // memoized `calcMinFeeStAnnTx` (`:175-179`) asserts it agrees with this and is not kept
      override def getMinFeeTxUtxo[L <: TxLevel](
          pp: PParams[Dijkstra],
          tx: Tx[L, Dijkstra],
          utxo: UTxO[Dijkstra]
      )(using l: BothLevels[L]): Coin = getDijkstraMinFeeTxUtxo[L](pp, tx, utxo)
      // `getSupplementalDataHashes = getDijkstraSupplementalDataHashes`, `UTxO.hs:201`, cardano-ledger 9df9f98c
      override def getSupplementalDataHashes[L <: TxLevel](
          utxo: UTxO[Dijkstra],
          txBody: TxBody[L, Dijkstra]
      )(using l: BothLevels[L]): Set[Bytes] = getDijkstraSupplementalDataHashes[L](utxo, txBody)
      // `getSpendingDatum = getBabbageSpendingDatum`, `UTxO.hs:203`, cardano-ledger 9df9f98c
      override def getSpendingDatum[L <: TxLevel](
          utxo: UTxO[Dijkstra],
          tx: Tx[L, Dijkstra],
          sp: DijkstraPlutusPurpose[AsItem]
      )(using l: BothLevels[L]): Either[PlutusData.DecodeError, Option[Data]] =
        BabbageUTxO.getBabbageSpendingDatum[Dijkstra, L](utxo, tx, sp)(using
          t,
          l,
          b.outputsOf,
          EraScript.dijkstra
        )
      // the annotated transaction's four, `UTxO.hs:205-211, 232-289`, cardano-ledger 9df9f98c
      override def scriptsProvidedStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          BothLevels[L]
      ): ScriptsProvided[Dijkstra] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx => s.dsattScriptsProvided.value
        case s: DijkstraStAnnTx.SubTx => s.dsastScriptsProvided.value
      override def scriptsNeededStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          BothLevels[L]
      ): AlonzoScriptsNeeded[Dijkstra] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx => s.dsattScriptsNeeded.value
        case s: DijkstraStAnnTx.SubTx => s.dsastScriptsNeeded.value
      // the top level's with each sub-transaction's, the batch's together (`UTxO.hs:258-276`, cardano-ledger 9df9f98c)
      override def plutusScriptsWithContextStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          BothLevels[L]
      ): Either[NonEmptyList[CollectError[Dijkstra]], List[PlutusWithContext]] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx =>
          // `concat <$> sequence`: the top level's first, a sub-transaction's read only while every
          // one before it was collected, as the reference's lazy list is forced
          s.dsattSubTransactions.value.foldLeft(s.dsattPlutusScriptsWithContext.value)(
            (collected, sub) =>
              collected.flatMap(pwcs =>
                plutusScriptsWithContextStAnnTx[TxLevel.Sub](sub)(using BothLevels.Sub)
                  .map(pwcs ++ _)
              )
          )
        case s: DijkstraStAnnTx.SubTx => s.dsastPlutusScriptsWithContext.value
      override def plutusLanguagesUsedStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          BothLevels[L]
      ): Set[Lang] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx => s.dsattPlutusLanguagesUsed.value
        case s: DijkstraStAnnTx.SubTx => s.dsastPlutusLanguagesUsed.value
      // `instance DijkstraEraUTxO DijkstraEra`, `UTxO.hs:291-298`, cardano-ledger 9df9f98c
      override def subTransactionsStAnnTx(
          stAnnTx: DijkstraStAnnTx[TxLevel.Top]
      ): List[DijkstraStAnnTx[TxLevel.Sub]] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx => s.dsattSubTransactions.value
      override def plutusLegacyModeStAnnTx(
          stAnnTx: DijkstraStAnnTx[TxLevel.Top]
      ): PlutusLegacyMode =
        stAnnTx match
          case s: DijkstraStAnnTx.TopTx => s.dsattPlutusLegacyMode.value
      override def scriptsHashesNeededStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          l: SubOnly[L]
      ): Set[Bytes] =
        l match
          case SubOnly.Sub =>
            stAnnTx match
              case s: DijkstraStAnnTx.SubTx => s.dsastScriptsHashesNeeded.value
