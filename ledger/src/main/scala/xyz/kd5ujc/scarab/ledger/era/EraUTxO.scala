// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Address, GenDelegPair, TxIn, Unsigned}
import xyz.kd5ujc.scarab.plutus.PlutusData
import xyz.kd5ujc.scarab.ledger.state.{
  Accounts,
  Allegra,
  Alonzo,
  Babbage,
  CertState,
  Coin,
  Conway,
  Credential,
  Dijkstra,
  EraTag,
  Genesis,
  KeyHash,
  Mary,
  PState,
  Shelley,
  StakePool,
  StakePoolParams,
  Staking
}

/** What a transaction of era `E` consumes and produces, and its minimum fee given the UTxO set
  * (`class EraTx era => EraUTxO era`, cardano-ledger f649f975
  * `libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:242-285`). The superclass `EraTx era`
  * is a member ([[txOf]]), as the other classes' superclasses of other families are.
  */
trait EraUTxO[E <: EraTag]:
  /** The transactions' class (the superclass `EraTx era`). */
  val txOf: EraTx[E]

  /** `getConsumedValue`: what the body consumes, given the deposit of a registered staking
    * credential.
    */
  def getConsumedValue[L <: TxLevel](
      pp: PParams[E],
      lookupStakingDeposit: Credential[Staking] => Option[Coin],
      utxo: UTxO[E],
      body: TxBody[L, E]
  )(using txOf.bodyOf.Level[L]): Value[E]

  /** `getProducedValue`: what a top-level body produces, given whether a pool is registered. */
  def getProducedValue(
      pp: PParams[E],
      isPoolRegistered: KeyHash[StakePool] => Boolean,
      body: TxBody[TxLevel.Top, E]
  ): Value[E]

  /** `getScriptsProvided`: the scripts a top-level transaction provides, from its witnesses and,
    * from Babbage, the outputs of its inputs the UTxO set holds; a sub-transaction uses the scripts
    * of its batch (`Tx TopTx era`, `State/UTxO.hs:265-271`, cardano-ledger 2db03976, commit
    * 50b641b55).
    */
  def getScriptsProvided(utxo: UTxO[E], tx: Tx[TxLevel.Top, E]): ScriptsProvided[E]

  /** `getScriptsNeeded`: what finds the scripts the body needs, by purpose. */
  def getScriptsNeeded[L <: TxLevel](utxo: UTxO[E], body: TxBody[L, E])(using
      txOf.bodyOf.Level[L]
  ): ScriptsNeeded[E]

  /** `getScriptsHashesNeeded`: the hashes of the scripts needed. */
  def getScriptsHashesNeeded(scriptsNeeded: ScriptsNeeded[E]): Set[Bytes]

  /** `getWitsVKeyNeeded`: the hashes of the keys that must sign the body. */
  def getWitsVKeyNeeded[L <: TxLevel](certState: CertState[E], utxo: UTxO[E], body: TxBody[L, E])(
      using txOf.bodyOf.Level[L]
  ): Set[Bytes]

  /** `getMinFeeTxUtxo`: the minimum fee, its witnesses excluded, the reference scripts the UTxO set
    * gives it counted.
    */
  def getMinFeeTxUtxo[L <: TxLevel](pp: PParams[E], tx: Tx[L, E], utxo: UTxO[E])(using
      txOf.bodyOf.Level[L]
  ): Coin

/** The datums of a transaction of era `E` from Alonzo, and what its annotated form holds (`class
  * EraUTxO era => AlonzoEraUTxO era`, cardano-ledger f649f975
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:129-162`).
  */
trait AlonzoEraUTxO[E <: EraTag] extends EraUTxO[E]:
  /** `getSupplementalDataHashes`: the hashes of the datums a witness set may carry that no spent
    * input requires.
    */
  def getSupplementalDataHashes[L <: TxLevel](utxo: UTxO[E], txBody: TxBody[L, E])(using
      txOf.bodyOf.Level[L]
  ): Set[Bytes]

  /** `getSpendingDatum`: the datum a spending purpose's input needs; none for another purpose. An
    * inline datum is read as data here ([[BabbageEraTxOut.data]]), and the failure of one taken
    * unread ([[BabbageTxOutRep.fromStored]]) returned, where the reference raises `error`.
    */
  def getSpendingDatum[L <: TxLevel](utxo: UTxO[E], tx: Tx[L, E], sp: PlutusPurpose[AsItem, E])(
      using txOf.bodyOf.Level[L]
  ): Either[PlutusData.DecodeError, Option[Data]]

  /** `scriptsProvidedStAnnTx`: the scripts the annotated transaction provides. */
  def scriptsProvidedStAnnTx[L <: TxLevel](stAnnTx: StAnnTx[L, E])(using
      txOf.bodyOf.Level[L]
  ): ScriptsProvided[E]

  /** `scriptsNeededStAnnTx`: the scripts the annotated transaction needs. */
  def scriptsNeededStAnnTx[L <: TxLevel](stAnnTx: StAnnTx[L, E])(using
      txOf.bodyOf.Level[L]
  ): ScriptsNeeded[E]

  /** `plutusScriptsWithContextStAnnTx`: its Plutus scripts with their contexts, or why they cannot
    * be collected.
    */
  def plutusScriptsWithContextStAnnTx[L <: TxLevel](stAnnTx: StAnnTx[L, E])(using
      txOf.bodyOf.Level[L]
  ): Either[cats.data.NonEmptyList[CollectError[E]], List[PlutusWithContext]]

  /** `plutusLanguagesUsedStAnnTx`: the languages of the Plutus scripts it uses. */
  def plutusLanguagesUsedStAnnTx[L <: TxLevel](stAnnTx: StAnnTx[L, E])(using
      txOf.bodyOf.Level[L]
  ): Set[xyz.kd5ujc.scarab.plutus.PlutusLanguage]

/** What only a Dijkstra transaction's annotated form holds (`class AlonzoEraUTxO era =>
  * DijkstraEraUTxO era`, cardano-ledger 9df9f98c
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:63-66`): its sub-transactions annotated,
  * whether its scripts run in the legacy mode, and a sub-transaction's script hashes needed.
  */
trait DijkstraEraUTxO[E <: EraTag] extends AlonzoEraUTxO[E]:
  /** `subTransactionsStAnnTx`. */
  def subTransactionsStAnnTx(stAnnTx: StAnnTx[TxLevel.Top, E]): List[StAnnTx[TxLevel.Sub, E]]

  /** `plutusLegacyModeStAnnTxG`: the reference's `Bool` as an enum (TYP-4). */
  def plutusLegacyModeStAnnTx(stAnnTx: StAnnTx[TxLevel.Top, E]): dijkstra.PlutusLegacyMode

  /** `scriptsHashesNeededStAnnTx`, of a sub-transaction's annotated form ([[SubOnly]]). */
  def scriptsHashesNeededStAnnTx[L <: TxLevel](stAnnTx: StAnnTx[L, E])(using SubOnly[L]): Set[Bytes]

/** `ScriptsProvided` (`State/UTxO.hs:229-232`, cardano-ledger f649f975): the scripts a transaction
  * provides, by hash. Each key is its script's hash (`getScriptsProvided` makes it so); the map's
  * readers trust it, as the reference's do, and the constructor does not check it.
  */
final case class ScriptsProvided[E <: EraTag](unScriptsProvided: Map[Bytes, Script[E]])

/** `AlonzoScriptsNeeded` (`Alonzo/UTxO.hs:102-104`, cardano-ledger f649f975): each script needed
  * with the purpose that needs it, in the reference's order; a script may be needed for several
  * purposes.
  */
final case class AlonzoScriptsNeeded[E <: EraTag](
    unAlonzoScriptsNeeded: Vector[(PlutusPurpose[AsIxItem, E], Bytes)]
):
  /** The derived `Semigroup` (`Alonzo/UTxO.hs:104`, cardano-ledger f649f975): both, in order. */
  def ++(that: AlonzoScriptsNeeded[E]): AlonzoScriptsNeeded[E] =
    AlonzoScriptsNeeded(unAlonzoScriptsNeeded ++ that.unAlonzoScriptsNeeded)

/** `ShelleyScriptsNeeded` (`Shelley/UTxO.hs:161-162`, cardano-ledger f649f975): the hashes of the
  * scripts a transaction of Shelley, Allegra or Mary must run, Allegra's and Mary's the same
  * (`Allegra/UTxO.hs:24`, `Mary/UTxO.hs:40`).
  */
final case class ShelleyScriptsNeeded[E <: EraTag](scriptHashes: Set[Bytes])

/** Alonzo's functions of the UTxO set (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs`,
  * cardano-ledger f649f975, the same at 9df9f98c). Each purpose is built through the era's script
  * class (`SpendingPurpose` and the rest, [[AlonzoEraScript]]).
  */
object AlonzoUTxO:
  private type Ix = Unsigned[Unsigned.Width.W32]

  /** `zipAsIxItem` (`Alonzo/UTxO.hs:364-368`, cardano-ledger f649f975): each item with its
    * position, the `Int` narrowed to a `Word32` (`fromIntegral`).
    */
  def zipAsIxItem[A, C](items: Iterable[A])(f: AsIxItem[Ix, A] => C): Vector[C] =
    items.iterator.zipWithIndex
      .map((item, ix) => f(AsIxItem(Unsigned.wrapping[Unsigned.Width.W32](BigInt(ix)), item)))
      .toVector

  /** The script hash of a credential (`credScriptHash`). */
  private def credScriptHash(credential: xyz.kd5ujc.scarab.ledger.Credential): Option[Bytes] =
    credential match
      case xyz.kd5ujc.scarab.ledger.Credential.Script(h) => Some(h)
      case xyz.kd5ujc.scarab.ledger.Credential.Key(_)    => None

  /** `getSpendingScriptsNeeded` (`Alonzo/UTxO.hs:370-383`, cardano-ledger f649f975): each input, by
    * its position among the inputs, whose output the UTxO set holds at a script's payment address
    * (`getScriptHash`).
    */
  def getSpendingScriptsNeeded[E <: EraTag, L <: TxLevel](utxo: UTxO[E], body: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L],
      s: AlonzoEraScript[E]
  ): AlonzoScriptsNeeded[E] =
    val o = b.outputsOf
    AlonzoScriptsNeeded(
      zipAsIxItem(b.inputs[L](body)) { asIxItem =>
        for
          out <- utxo.unUTxO.get(asIxItem.item)
          hash <- o.address(out).kind match
            case Address.Kind.Shelley(_, payment, _, _) => credScriptHash(payment)
            case Address.Kind.Byron(_)                  => None
        yield (s.mkSpendingPurpose(asIxItem), hash)
      }.flatten
    )

  /** `getWithdrawingScriptsNeeded` (`Alonzo/UTxO.hs:385-394`, cardano-ledger f649f975): each
    * withdrawal from a script's account, by its position in the withdrawals' order (`Map.keys` of
    * the accounts).
    */
  def getWithdrawingScriptsNeeded[E <: EraTag, L <: TxLevel](body: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L],
      s: AlonzoEraScript[E]
  ): AlonzoScriptsNeeded[E] =
    AlonzoScriptsNeeded(
      zipAsIxItem(b.withdrawals[L](body).unWithdrawals.keys.toVector) { asIxItem =>
        asIxItem.item.id.credential match
          case Credential.ScriptHashObj(hash) =>
            Some((s.mkWithdrawingPurpose(asIxItem), hash.bytes))
          case Credential.KeyHashObj(_) => None
      }.flatten
    )

  /** `getMintingScriptsNeeded` (`Alonzo/UTxO.hs:403-411`, cardano-ledger f649f975): each policy the
    * body mints or burns, by its position in the policies' order (`mintedTxBodyF`, a set).
    */
  def getMintingScriptsNeeded[E <: EraTag, L <: TxLevel](body: TxBody[L, E])(using
      b: MaryEraTxBody[E],
      l: b.Level[L],
      s: AlonzoEraScript[E]
  ): AlonzoScriptsNeeded[E] =
    AlonzoScriptsNeeded(
      zipAsIxItem(b.mint[L](body).keys.toVector.sorted) { asIxItem =>
        (s.mkMintingPurpose(asIxItem), asIxItem.item)
      }
    )

  /** `getInputDataHashesTxBody` (`Alonzo/UTxO.hs:250-279`, cardano-ledger f649f975): of the spent
    * outputs the UTxO set holds at a Plutus script's payment address (`getScriptHash`, the script
    * among `scriptsProvided`), the hashes of their datums, and the inputs of those with no datum
    * whose language is before Plutus V3 (CIP-69). An inline datum, and a datum at a native script's
    * address, count for neither.
    */
  def getInputDataHashesTxBody[E <: EraTag, L <: TxLevel](
      utxo: UTxO[E],
      txBody: TxBody[L, E],
      scriptsProvided: ScriptsProvided[E]
  )(using
      b: EraTxBody[E],
      l: b.Level[L],
      o: AlonzoEraTxOut[E],
      s: AlonzoEraScript[E]
  ): (Set[Bytes], Set[TxIn]) =
    def spendingPlutusScriptLanguage(addr: Address) =
      for
        scriptHash <- getScriptHash(addr)
        plutusScript <- AlonzoScripts.lookupPlutusScript(
          scriptHash,
          scriptsProvided.unScriptsProvided
        )
      yield AlonzoScripts.plutusScriptLanguage(plutusScript)
    def isSpendingPlutusScript(addr: Address) = spendingPlutusScriptLanguage(addr).isDefined
    val spendInputs = b.inputs[L](txBody)
    val spendUTxO = UTxOs.txInsFilter(utxo, spendInputs).unUTxO
    spendUTxO.foldLeft((Set.empty[Bytes], Set.empty[TxIn])) {
      case (ans @ (hashSet, inputSet), (txIn, txOut)) =>
        val addr = o.address(txOut)
        o.datum(txOut) match
          case Datum.NoDatum
              if spendingPlutusScriptLanguage(addr)
                .exists(_.id < xyz.kd5ujc.scarab.plutus.PlutusLanguage.V3.id) =>
            (hashSet, inputSet + txIn)
          case Datum.DatumHash(dataHash) if isSpendingPlutusScript(addr) =>
            (hashSet + dataHash, inputSet)
          case _ => ans
    }

  /** `getScriptHash` (`State/UTxO.hs:222-224`, cardano-ledger f649f975): the script of an address's
    * payment credential, none for a key's or a bootstrap address.
    */
  private def getScriptHash(addr: Address): Option[Bytes] = addr.kind match
    case Address.Kind.Shelley(_, payment, _, _) => credScriptHash(payment)
    case Address.Kind.Byron(_)                  => None

  /** `getAlonzoScriptsNeeded` (`Alonzo/UTxO.hs:313-362`, cardano-ledger f649f975, the same at
    * 9df9f98c), the scripts needed of Alonzo and Babbage: the spending, withdrawing, certifying and
    * minting needs. A certificate a script witnesses takes the index of its first occurrence when
    * it occurs again (equal as the reference's derived `Ord` compares it), keeping its own place in
    * the sequence; the index goes on counting every certificate.
    */
  def getAlonzoScriptsNeeded[E <: EraTag, L <: TxLevel](utxo: UTxO[E], body: TxBody[L, E])(using
      b: MaryEraTxBody[E],
      l: b.Level[L],
      s: AlonzoEraScript[E]
  ): AlonzoScriptsNeeded[E] =
    type Seen = (Map[TxCert[E], Ix], Long, List[(PlutusPurpose[AsIxItem, E], Bytes)])
    val (_, _, certPurposes) = b
      .certs[L](body)
      .foldLeft[Seen]((Map.empty, 0L, Nil)) { case ((seenTxCerts, ix, purposes), txCert) =>
        b.certsOf.getScriptWitnessTxCert(txCert) match
          case None => (seenTxCerts, ix + 1, purposes)
          case Some(scriptHash) =>
            seenTxCerts.get(txCert) match
              case None =>
                val index = Unsigned.wrapping[Unsigned.Width.W32](BigInt(ix))
                val purpose = s.mkCertifyingPurpose(AsIxItem(index, txCert))
                (seenTxCerts.updated(txCert, index), ix + 1, (purpose, scriptHash) :: purposes)
              case Some(first) =>
                val purpose = s.mkCertifyingPurpose(AsIxItem(first, txCert))
                (seenTxCerts, ix + 1, (purpose, scriptHash) :: purposes)
      }
    getSpendingScriptsNeeded[E, L](utxo, body) ++
      getWithdrawingScriptsNeeded[E, L](body) ++
      AlonzoScriptsNeeded(certPurposes.reverse.toVector) ++
      getMintingScriptsNeeded[E, L](body)

  /** `getAlonzoWitsVKeyNeeded` (`Alonzo/UTxO.hs:413-429`, cardano-ledger f649f975): Shelley's keys,
    * the genesis delegates of the body's update among them, and the required signers.
    */
  def getAlonzoWitsVKeyNeeded[E <: EraTag](
      genDelegs: Map[KeyHash[Genesis], GenDelegPair],
      utxo: UTxO[E],
      body: TxBody[TxLevel.Top, E]
  )(using b: ShelleyEraTxBody[E] & AlonzoEraTxBody[E]): Set[Bytes] =
    ShelleyUTxO.getShelleyWitsVKeyNeeded[E](genDelegs, utxo, body) ++
      b.reqSignerHashes[TxLevel.Top](body)(using b.top)

  /** `getAlonzoScriptsHashesNeeded` (`Alonzo/UTxO.hs:241-242`, cardano-ledger f649f975). */
  def getAlonzoScriptsHashesNeeded[E <: EraTag](scriptsNeeded: AlonzoScriptsNeeded[E]): Set[Bytes] =
    scriptsNeeded.unAlonzoScriptsNeeded.map(_._2).toSet

  /** `getAlonzoSupplementalDataHashes` (`Alonzo/UTxO.hs:216-224`, cardano-ledger f649f975): the
    * hashes of the datums of the body's outputs; Alonzo has no reference input and no collateral
    * return.
    */
  def getAlonzoSupplementalDataHashes[E <: EraTag, L <: TxLevel](txBody: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L],
      o: AlonzoEraTxOut[E]
  ): Set[Bytes] =
    b.outputs[L](txBody).flatMap(o.dataHash).toSet

  /** `getAlonzoSpendingDatum` (`Alonzo/UTxO.hs:227-239`, cardano-ledger f649f975): of a spending
    * purpose whose input the UTxO set holds, the witnesses' datum of the output's datum hash; none
    * for another purpose. Alonzo's output has no inline datum, so nothing is read here and the
    * answer never fails.
    */
  def getAlonzoSpendingDatum[E <: EraTag, L <: TxLevel](
      utxo: UTxO[E],
      tx: Tx[L, E],
      sp: PlutusPurpose[AsItem, E]
  )(using
      t: AlonzoEraTx[E],
      l: t.bodyOf.Level[L],
      o: AlonzoEraTxOut[E],
      s: AlonzoEraScript[E]
  ): Option[Data] =
    for
      AsItem(txIn) <- s.toSpendingPurpose(sp)
      txOut <- utxo.unUTxO.get(txIn)
      hash <- o.dataHash(txOut)
      data <- t.witsOf.datsTxWits(t.wits[L](tx)).datums.get(hash)
    yield data

/** The core's functions of the UTxO set (`State/UTxO.hs`, cardano-ledger f649f975). */
object UTxOs:
  /** `txouts` (`State/UTxO.hs:146-158`, cardano-ledger f649f975): the outputs a body creates, each
    * at its index, as [[xyz.kd5ujc.scarab.ledger.TxIn.txouts]] numbers them (no output past index
    * 65,535).
    */
  def txouts[E <: EraTag, L <: TxLevel](txBody: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L]
  ): UTxO[E] =
    UTxO(TxIn.txouts(b.id[L](txBody), b.outputs[L](txBody)).toMap)

  /** Outputs as the node stores them, read as outputs of era `E` ([[StoredTxOut]]): the first that
    * does not read, which only a damaged store holds, is the `Left`.
    */
  def fromStored[E <: EraTag](stored: Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut])(using
      s: StoredTxOut[E]
  ): Either[EraTxError, UTxO[E]] =
    stored.toVector
      .traverse((in, out) => s.fromStored(out).map(in -> _))
      .map(outs => UTxO[E](outs.toMap))

  /** `txInsFilter` (`State/UTxO.hs:168-174`, cardano-ledger f649f975): the outputs of `txIns`. The
    * reference restricts the map to the inputs (`Map.restrictKeys`, in time of the smaller of the
    * two); so here, each input looked up where they are fewer than the set's entries, which a
    * block's growing set of outputs is (`totalRefScriptSizeInBlock`, #85). The same entries either
    * way.
    */
  def txInsFilter[E <: EraTag](utxo: UTxO[E], txIns: Set[TxIn]): UTxO[E] =
    val entries = utxo.unUTxO
    if txIns.sizeIs < entries.size then
      UTxO(txIns.iterator.flatMap(in => entries.get(in).map(in -> _)).toMap)
    else UTxO(entries.filter((in, _) => txIns.contains(in)))

  /** `sumAllValue` (`State/UTxO.hs:199-200`, cardano-ledger f649f975): `foldMap`, the values'
    * `mconcat` ([[Val.sumAll]]).
    */
  def sumAllValue[E <: EraTag](outs: Iterable[TxOut[E]])(using o: EraTxOut[E]): Value[E] =
    o.valueOps.sumAll(outs.iterator.map(o.value))

  /** `sumUTxO` (`State/UTxO.hs:185-186`, cardano-ledger f649f975). */
  def sumUTxO[E <: EraTag](utxo: UTxO[E])(using EraTxOut[E]): Value[E] =
    sumAllValue(utxo.unUTxO.values)

/** Shelley's functions of the UTxO set (`eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs`,
  * cardano-ledger f649f975).
  */
object ShelleyUTxO:
  /** `getShelleyMinFeeTxUtxo` (`Shelley/UTxO.hs:181-183`, cardano-ledger f649f975): the minimum fee
    * with no reference scripts counted, as before Conway.
    */
  def getShelleyMinFeeTxUtxo[E <: EraTag, L <: TxLevel](pp: PParams[E], tx: Tx[L, E])(using
      t: EraTx[E],
      l: t.bodyOf.Level[L]
  ): Coin =
    t.getMinFeeTx[L](pp, tx, 0L)

  /** `witsVKeyNeededGenDelegs` (`Shelley/UTxO.hs:188-201`, cardano-ledger f649f975): the delegate
    * of each genesis key whose update the body proposes, of the genesis delegations `genDelegs`
    * (`Map.intersection`).
    */
  def witsVKeyNeededGenDelegs[E <: EraTag](
      body: TxBody[TxLevel.Top, E],
      genDelegs: Map[KeyHash[Genesis], GenDelegPair]
  )(using b: ShelleyEraTxBody[E]): Set[Bytes] =
    b.update(body)
      .fold(Set.empty[Bytes])(
        _.proposals.updates.keySet.flatMap(genesis => genDelegs.get(genesis).map(_.delegate))
      )

  /** `getShelleyWitsVKeyNeeded` (`Shelley/UTxO.hs:253-263`, cardano-ledger f649f975), of a
    * top-level body: the keys without the governance ones, and the genesis delegates of its update.
    * The genesis delegations are the certificate state's (`dsGenDelegs (certState ^.
    * certDStateL)`), which the caller reads.
    */
  def getShelleyWitsVKeyNeeded[E <: EraTag](
      genDelegs: Map[KeyHash[Genesis], GenDelegPair],
      utxo: UTxO[E],
      body: TxBody[TxLevel.Top, E]
  )(using b: ShelleyEraTxBody[E]): Set[Bytes] =
    getShelleyWitsVKeyNeededNoGov[E, TxLevel.Top](utxo, body)(using b, b.top) ++
      witsVKeyNeededGenDelegs[E](body, genDelegs)

  /** `getShelleyWitsVKeyNeededNoGov` (`Shelley/UTxO.hs:203-251`, cardano-ledger f649f975): the keys
    * of the certificates that a key must witness, of the outputs the spendable inputs spend (a
    * key's payment address, or a bootstrap address's root, `bootstrapKeyHash`), of the owners of
    * each pool the body registers, and of the accounts it withdraws from that a key holds; the
    * governance keys aside.
    */
  def getShelleyWitsVKeyNeededNoGov[E <: EraTag, L <: TxLevel](utxo: UTxO[E], body: TxBody[L, E])(
      using
      b: EraTxBody[E],
      l: b.Level[L]
  ): Set[Bytes] =
    getShelleyWitsVKeyNeededNoGovWith[E, L](_ => true)(utxo, body)

  /** `getShelleyWitsVKeyNeededNoGovWith` (`Shelley/UTxO.hs:215-265`, cardano-ledger 2db03976,
    * 7ec62bae0): [[getShelleyWitsVKeyNeededNoGov]], the owners of a pool the body registers needed
    * only where `ownersWitnessRequired` holds of its parameters; the reference's
    * `getShelleyWitsVKeyNeededNoGov` is this with `const True`.
    */
  def getShelleyWitsVKeyNeededNoGovWith[E <: EraTag, L <: TxLevel](
      ownersWitnessRequired: StakePoolParams => Boolean
  )(utxo: UTxO[E], body: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L]
  ): Set[Bytes] =
    val o = b.outputsOf
    val certs = b.certs[L](body)
    val inputAuthors = b
      .spendableInputs[L](body)
      .flatMap(in =>
        utxo.unUTxO
          .get(in)
          .flatMap(out =>
            o.address(out).kind match
              case Address.Kind.Shelley(_, xyz.kd5ujc.scarab.ledger.Credential.Key(pay), _, _) =>
                Some(pay)
              case Address.Kind.Byron(root)         => Some(root)
              case Address.Kind.Shelley(_, _, _, _) => None
          )
      )
    val wdrlAuthors = b
      .withdrawals[L](body)
      .unWithdrawals
      .keySet
      .flatMap(account =>
        account.id.credential match
          case Credential.KeyHashObj(h)    => Some(h.bytes)
          case Credential.ScriptHashObj(_) => None
      )
    val owners = certs
      .flatMap(
        b.certsOf
          .getRegPoolTxCert(_)
          .filter(ownersWitnessRequired)
          .toVector
          .flatMap(_.owners.toVector.map(_.bytes))
      )
      .toSet
    val certAuthors = certs.flatMap(b.certsOf.getVKeyWitnessTxCert).toSet
    certAuthors ++ inputAuthors ++ owners ++ wdrlAuthors

  /** `txinsScriptHashes` (`Shelley/UTxO.hs:74-89`, cardano-ledger f649f975): the hashes of the
    * scripts that lock the outputs of `txIns` the UTxO set holds, by their payment credential.
    */
  def txinsScriptHashes[E <: EraTag](txIns: Set[TxIn], utxo: UTxO[E])(using
      o: EraTxOut[E]
  ): Set[Bytes] =
    txIns.flatMap(in =>
      utxo.unUTxO
        .get(in)
        .flatMap(out =>
          o.address(out).kind match
            case Address.Kind.Shelley(_, xyz.kd5ujc.scarab.ledger.Credential.Script(h), _, _) =>
              Some(h)
            case Address.Kind.Shelley(_, _, _, _) | Address.Kind.Byron(_) => None
        )
    )

  /** `getShelleyScriptsNeeded` (`Shelley/UTxO.hs:91-106`, cardano-ledger f649f975): the scripts
    * locking the spent outputs, those of the accounts withdrawn from, and those witnessing the
    * certificates.
    */
  def getShelleyScriptsNeeded[E <: EraTag, L <: TxLevel](utxo: UTxO[E], body: TxBody[L, E])(using
      b: EraTxBody[E],
      l: b.Level[L]
  ): ShelleyScriptsNeeded[E] =
    val withdrawals = b
      .withdrawals[L](body)
      .unWithdrawals
      .keySet
      .flatMap(account =>
        account.id.credential match
          case Credential.ScriptHashObj(h) => Some(h.bytes)
          case Credential.KeyHashObj(_)    => None
      )
    val certificates = b.certs[L](body).flatMap(b.certsOf.getScriptWitnessTxCert).toSet
    ShelleyScriptsNeeded(
      txinsScriptHashes[E](b.inputs[L](body), utxo)(using
        b.outputsOf
      ) ++ withdrawals ++ certificates
    )

  /** `getConsumedCoin` (`Shelley/UTxO.hs:145-159`, cardano-ledger f649f975): the lovelace of the
    * spent outputs, summed as a `Word64` that wraps, then the refunds and the withdrawals.
    */
  def getConsumedCoin[E <: EraTag, L <: TxLevel](
      pp: PParams[E],
      lookupRefund: Credential[Staking] => Option[Coin],
      utxo: UTxO[E],
      body: TxBody[L, E]
  )(using b: EraTxBody[E], l: b.Level[L]): Coin =
    // `sumCoinUTxO` (`State/UTxO.hs:194-196`, cardano-ledger f649f975): the spent outputs' lovelace
    // added up in a `Word64` that wraps (`sumAllCoin`), before the refunds and the withdrawals are
    // added as `Coin`
    val spent = xyz.kd5ujc.scarab.ledger.era.rules.AlonzoUtxo
      .sumAllCoin[E](UTxOs.txInsFilter(utxo, b.inputs[L](body)).unUTxO.values)(using b.outputsOf)
    val refunds = b.getTotalRefundsTxBody(pp, lookupRefund, body)
    val withdrawals = b.withdrawals[L](body).unWithdrawals.valuesIterator.map(_.value).sum
    Coin(spent + refunds.value + withdrawals)

  /** `shelleyConsumed` (`Shelley/UTxO.hs:109-118`, cardano-ledger f649f975): what the body
    * consumes, each refunded credential's deposit looked up in `accounts`.
    */
  def shelleyConsumed[E <: EraTag, L <: TxLevel](
      pp: PParams[E],
      accounts: Accounts[E],
      utxo: UTxO[E],
      body: TxBody[L, E]
  )(using u: EraUTxO[E], c: EraCertState[E], l: u.txOf.bodyOf.Level[L]): Value[E] =
    u.getConsumedValue(
      pp,
      EraAccounts.lookupAccountDeposit[E](_, accounts)(using c.accountsOf),
      utxo,
      body
    )

  /** `produced` (`Shelley/UTxO.hs:120-129`, cardano-ledger f649f975): what the body produces, a
    * pool registered when `pState` has it.
    */
  def produced[E <: EraTag](pp: PParams[E], pState: PState, body: TxBody[TxLevel.Top, E])(using
      u: EraUTxO[E]
  ): Value[E] =
    u.getProducedValue(pp, pState.stakePools.contains, body)

  /** `shelleyProducedValue` (`Shelley/UTxO.hs:131-143`, cardano-ledger f649f975): the outputs, the
    * fee and the deposits.
    */
  def shelleyProducedValue[E <: EraTag](
      pp: PParams[E],
      isRegPoolId: KeyHash[StakePool] => Boolean,
      body: TxBody[TxLevel.Top, E]
  )(using b: EraTxBody[E]): Value[E] =
    given EraTxOut[E] = b.outputsOf
    val v = b.outputsOf.valueOps
    v.plus(
      UTxOs.sumAllValue(b.outputs[TxLevel.Top](body)(using b.top)),
      v.inject(Coin(b.fee(body).value + b.getTotalDepositsTxBody(pp, isRegPoolId, body).value))
    )

/** Mary's functions of the UTxO set (`eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs`,
  * cardano-ledger f649f975), of the eras whose value is `MaryValue` (`Value era ~ MaryValue`, given
  * as `v`).
  */
object MaryUTxO:
  /** `getConsumedMaryValue` (`Mary/UTxO.hs:65-81`, cardano-ledger f649f975): the spent outputs, the
    * refunds, the withdrawals and the assets the body mints.
    */
  def getConsumedMaryValue[E <: EraTag, L <: TxLevel](
      pp: PParams[E],
      lookupStakingDeposit: Credential[Staking] => Option[Coin],
      utxo: UTxO[E],
      body: TxBody[L, E]
  )(using b: MaryEraTxBody[E], l: b.Level[L], v: Value[E] =:= MultiAssetValue): MultiAssetValue =
    given EraTxOut[E] = b.outputsOf
    val ops = summon[Val[MultiAssetValue]]
    val mintedMultiAsset =
      MultiAssetValue.of(xyz.kd5ujc.scarab.ledger.Value.minted(b.mint(body)))
    val refunds = b.getTotalRefundsTxBody(pp, lookupStakingDeposit, body)
    val withdrawals = b.withdrawals(body).unWithdrawals.valuesIterator.map(_.value).sum
    // in sorted maps, as the sum of the outputs is: the names minted may share a hash code
    ops.sumAll(
      Vector(
        v(UTxOs.sumUTxO(UTxOs.txInsFilter(utxo, b.inputs(body)))),
        ops.inject(Coin(refunds.value + withdrawals)),
        mintedMultiAsset
      )
    )

  /** `getProducedMaryValue` (`Mary/UTxO.hs:83-91`, cardano-ledger f649f975): Shelley's produced
    * value and the assets the body burns.
    */
  def getProducedMaryValue[E <: EraTag](
      pp: PParams[E],
      isPoolRegistered: KeyHash[StakePool] => Boolean,
      body: TxBody[TxLevel.Top, E]
  )(using b: MaryEraTxBody[E], v: Value[E] =:= MultiAssetValue): MultiAssetValue =
    summon[Val[MultiAssetValue]].sumAll(
      Vector(
        v(ShelleyUTxO.shelleyProducedValue(pp, isPoolRegistered, body)),
        burnedMultiAssets[E, TxLevel.Top](body)(using b, b.top)
      )
    )

  /** `burnedMultiAssets` (`Mary/UTxO.hs:93-97`, cardano-ledger f649f975): the assets the body mints
    * a negative quantity of, negated.
    */
  def burnedMultiAssets[E <: EraTag, L <: TxLevel](body: TxBody[L, E])(using
      b: MaryEraTxBody[E],
      l: b.Level[L]
  ): MultiAssetValue =
    MultiAssetValue.of(xyz.kd5ujc.scarab.ledger.Value.burned(b.mint(body)))

  /** `getMaryScriptsNeeded` (`Mary/UTxO.hs:102-111`, cardano-ledger f649f975): Shelley's, and the
    * policies the body mints or burns (`mintedTxBodyF`).
    */
  def getMaryScriptsNeeded[E <: EraTag, L <: TxLevel](utxo: UTxO[E], body: TxBody[L, E])(using
      b: MaryEraTxBody[E],
      l: b.Level[L]
  ): ShelleyScriptsNeeded[E] =
    val shelley = ShelleyUTxO.getShelleyScriptsNeeded[E, L](utxo, body)(using b, l)
    ShelleyScriptsNeeded(shelley.scriptHashes ++ b.mint[L](body).keySet)

/** Babbage's functions of the UTxO set (`eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs`,
  * cardano-ledger f649f975).
  */
object BabbageUTxO:
  /** `getReferenceScriptsNonDistinct` (`Babbage/UTxO.hs:157-166`, cardano-ledger f649f975): the
    * reference script of each output of `inputs` that has one, a script as many times as outputs
    * carry it, with its hash, in the order of the inputs (`Map.elems`).
    */
  def getReferenceScriptsNonDistinct[E <: EraTag](utxo: UTxO[E], inputs: Set[TxIn])(using
      o: BabbageEraTxOut[E]
  ): Vector[(xyz.kd5ujc.scarab.codec.Bytes, Script[E])] =
    referenceScriptsNonDistinct(utxo, inputs).map(script => (o.scripts.hashScript(script), script))

  /** The scripts of [[getReferenceScriptsNonDistinct]] without their hashes, for a reader of the
    * scripts alone (`txNonDistinctRefScriptsSize`), which never forces the reference's lazy hashes:
    * so a script is not hashed to be measured (#85).
    */
  def referenceScriptsNonDistinct[E <: EraTag](utxo: UTxO[E], inputs: Set[TxIn])(using
      o: BabbageEraTxOut[E]
  ): Vector[Script[E]] =
    UTxOs
      .txInsFilter(utxo, inputs)
      .unUTxO
      .toVector
      .sortBy(_._1)
      .flatMap((_, out) => o.referenceScript(out))

  /** `getTxOutsReferenceScripts` (`Babbage/TxOut.hs:137-147`, cardano-ledger 2db03976, commit
    * 0f3200628): the reference scripts of `txOuts` by hash (`Map.fromList`, a later one of a hash
    * kept).
    */
  def getTxOutsReferenceScripts[E <: EraTag](txOuts: Iterable[TxOut[E]])(using
      o: BabbageEraTxOut[E]
  ): Map[Bytes, Script[E]] =
    txOuts.iterator
      .flatMap(o.referenceScript)
      .map(script => o.scripts.hashScript(script) -> script)
      .toMap

  /** `getReferenceScripts` (`Babbage/UTxO.hs:150-155`, cardano-ledger f649f975): the reference
    * scripts of `inputs` ' outputs by hash (`Map.fromList`, a later one of a hash kept).
    */
  def getReferenceScripts[E <: EraTag](utxo: UTxO[E], inputs: Set[TxIn])(using
      BabbageEraTxOut[E]
  ): Map[Bytes, Script[E]] =
    getReferenceScriptsNonDistinct(utxo, inputs).toMap

  /** `getBabbageSupplementalDataHashes` (`Babbage/UTxO.hs:74-83`, cardano-ledger f649f975): the
    * hashes of the datums of the body's outputs, its collateral return among them
    * (`allSizedOutputsTxBodyF`), and of the outputs of its reference inputs the UTxO set holds.
    */
  def getBabbageSupplementalDataHashes[E <: EraTag, L <: TxLevel](
      utxo: UTxO[E],
      txBody: TxBody[L, E]
  )(using b: BabbageEraTxBody[E], l: b.Level[L]): Set[Bytes] =
    val newOuts = b.allSizedOutputs[L](txBody).map(_.value)
    val referencedOuts = UTxOs.txInsFilter(utxo, b.referenceInputs[L](txBody)).unUTxO.values
    val outs = newOuts ++ referencedOuts
    outs.flatMap(b.outputsOf.dataHash).toSet

  /** `getBabbageSpendingDatum` (`Babbage/UTxO.hs:88-101`, cardano-ledger f649f975): of a spending
    * purpose whose input the UTxO set holds, the output's inline datum, or else the witnesses'
    * datum of its datum hash. The output's inline datum is read as data first, as the reference's
    * `<|>` forces its strict `SJust`; its failure, which only an inline datum taken unread
    * ([[BabbageTxOutRep.fromStored]]) can reach, is returned where the reference raises `error`.
    */
  def getBabbageSpendingDatum[E <: EraTag, L <: TxLevel](
      utxo: UTxO[E],
      tx: Tx[L, E],
      sp: PlutusPurpose[AsItem, E]
  )(using
      t: AlonzoEraTx[E],
      l: t.bodyOf.Level[L],
      o: BabbageEraTxOut[E],
      s: AlonzoEraScript[E]
  ): Either[PlutusData.DecodeError, Option[Data]] =
    val spent =
      for
        AsItem(txIn) <- s.toSpendingPurpose(sp)
        txOut <- utxo.unUTxO.get(txIn)
      yield txOut
    spent.flatTraverse { txOut =>
      val txOutDataFromWits =
        o.dataHash(txOut).flatMap(t.witsOf.datsTxWits(t.wits[L](tx)).datums.get)
      o.data(txOut).map(_.orElse(txOutDataFromWits))
    }

  /** `getBabbageScriptsProvided` (`Babbage/UTxO.hs:136-146`, cardano-ledger f649f975): the
    * reference scripts of the spent and reference inputs, and the witnesses' scripts, a reference
    * script kept where both have a hash (`Map.union`, left-biased).
    */
  def getBabbageScriptsProvided[E <: EraTag, L <: TxLevel](utxo: UTxO[E], tx: Tx[L, E])(using
      t: EraTx[E],
      b: BabbageEraTxBody[E],
      l: t.bodyOf.Level[L],
      lb: b.Level[L],
      o: BabbageEraTxOut[E]
  ): ScriptsProvided[E] =
    val txBody = t.body[L](tx)
    val ins: Set[TxIn] = b.referenceInputs[L](txBody)(using lb) ++ b.inputs[L](txBody)(using lb)
    ScriptsProvided(t.witsOf.scriptTxWits(t.wits[L](tx)) ++ getReferenceScripts(utxo, ins))

/** The instances of each era, the one place that lists them: Alonzo's (`instance EraUTxO AlonzoEra`
  * and `instance AlonzoEraUTxO AlonzoEra`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:112-175`, cardano-ledger f649f975),
  * Babbage's (`instance EraUTxO BabbageEra` and `instance AlonzoEraUTxO BabbageEra`,
  * `eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:43-72`, cardano-ledger f649f975), Conway's
  * (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:119-147`, cardano-ledger f649f975) and
  * Dijkstra's (`Dijkstra/UTxO.hs:148-163, 200-211, 291-298`, cardano-ledger 9df9f98c).
  */
object EraUTxO:
  given shelley: (EraUTxO[Shelley] { val txOf: EraTx.shelley.type }) =
    xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyEraUTxO.instance
  given allegra: (EraUTxO[Allegra] { val txOf: EraTx.allegra.type }) =
    xyz.kd5ujc.scarab.ledger.era.allegra.AllegraEraUTxO.instance
  given mary: (EraUTxO[Mary] { val txOf: EraTx.mary.type }) =
    xyz.kd5ujc.scarab.ledger.era.mary.MaryEraUTxO.instance
  given alonzo: (AlonzoEraUTxO[Alonzo] { val txOf: EraTx.alonzo.type }) =
    xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoEraUTxO.instance
  given babbage: (AlonzoEraUTxO[Babbage] { val txOf: EraTx.babbage.type }) =
    xyz.kd5ujc.scarab.ledger.era.babbage.BabbageEraUTxO.instance
  given conway: AlonzoEraUTxO[Conway] = xyz.kd5ujc.scarab.ledger.era.conway.ConwayUTxO.instance
  given dijkstra: (DijkstraEraUTxO[Dijkstra] { val txOf: EraTx.dijkstra.type }) =
    xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraUTxO.instance
