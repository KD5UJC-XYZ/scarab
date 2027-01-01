// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import xyz.kd5ujc.scarab.ledger.DecodeField
import xyz.kd5ujc.scarab.ledger.LedgerDecodeError
import cats.syntax.all.*
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{ByronGenesis, Header, ProviderDefect}
import xyz.kd5ujc.scarab.ledger.{CborRead, TxIn}

/** Why a Byron block is refused by the ledger rules (`ChainValidationError`). */
enum ByronError:
  case ProtocolMagicMismatch(block: BigInt, genesis: BigInt)
  case HeaderTooLarge(max: BigInt, actual: BigInt)
  case BlockTooLarge(max: BigInt, actual: BigInt)
  case Decode(cause: LedgerDecodeError)
  case ProofMismatch(which: ByronError.Proof)
  case Delegation(error: DelegationError)
  case Update(error: UpdateError)
  case TxTooLarge(max: BigInt, actual: BigInt)
  case MissingInput(input: TxIn)

  /** `UTxOOverlappingUnion` (`UTxO/UTxO.hs:84-86`, cardano-ledger f649f975), which names nothing.
    */
  case OverlappingOutputs
  case WitnessCount(inputs: Int, witnesses: Int)
  case WrongSignature(input: TxIn)
  case WrongKey(input: TxIn)
  case FeeTooSmall(min: BigInt, actual: BigInt)
  case FeeCalculation(cause: TxFeePolicy.Error)
  case LovelaceOutOfRange(what: ByronError.LovelaceContext)
  case NetworkMagicMismatch(expected: Option[Long], actual: Option[Long])
  case UnknownAttributes(what: ByronError.AttributeOwner)
  case MissingDelegatedSignature

  def message: String = this match
    case ProtocolMagicMismatch(b, g) => s"block protocol magic $b differs from the genesis $g"
    case HeaderTooLarge(m, a)        => s"header of $a bytes exceeds $m"
    case BlockTooLarge(m, a)         => s"block of $a bytes exceeds $m"
    case Decode(r)                   => s"block body does not decode: ${r.show}"
    case ProofMismatch(w)            => s"${w.label} payload does not match the header's proof"
    case Delegation(e)               => s"delegation: ${e.message}"
    case Update(e)                   => s"update: ${e.message}"
    case TxTooLarge(m, a)            => s"transaction of $a bytes exceeds $m"
    case MissingInput(i)             => s"input ${i.id.hex.take(16)}#${i.index} is not in the UTxO"
    case OverlappingOutputs          => "the outputs overlap existing entries"
    case WitnessCount(i, w)          => s"$i inputs but $w witnesses"
    case WrongSignature(i) => s"witness signature of ${i.id.hex.take(16)}#${i.index} rejected"
    case WrongKey(i) => s"witness key does not match the address of ${i.id.hex.take(16)}#${i.index}"
    case FeeCalculation(cause)      => s"minimum fee calculation failed: ${cause.message}"
    case FeeTooSmall(m, a)          => s"fee $a is below the minimum $m"
    case LovelaceOutOfRange(w)      => s"lovelace out of range (${w.label})"
    case NetworkMagicMismatch(e, a) => s"output network magic $a, expected $e"
    case UnknownAttributes(w)       => s"too many unknown attribute bytes in ${w.label}"
    case MissingDelegatedSignature  => "main header without a delegated signature"

object ByronError:
  /** `ProofValidationError` distinguishes these payloads (`cardano-ledger` f649f975,
    * `Cardano/Chain/Block/Validation.hs:308-328`).
    */
  enum Proof(val label: String):
    case Delegation extends Proof("delegation")
    case Transaction extends Proof("transaction")
    case Update extends Proof("update")

  /** The three lovelace operations performed by `applyTx`. The reference uses free-text context
    * (`Cardano/Chain/UTxO/Validation.hs:200-214`); this closed set preserves that distinction.
    */
  enum LovelaceContext(val label: String):
    case InputBalance extends LovelaceContext("input balance")
    case OutputBalance extends LovelaceContext("output balance")
    case Fee extends LovelaceContext("fee")

  /** `TxValidationUnknownAddressAttributes` versus `TxValidationUnknownAttributes`
    * (`Cardano/Chain/UTxO/Validation.hs:92-102`).
    */
  enum AttributeOwner(val label: String):
    case Address extends AttributeOwner("address")
    case Transaction extends AttributeOwner("transaction")

/** A Byron block's body, decoded: `[tx payload, ssc payload, delegation payload, update payload]`.
  * The SSC payload is not used on these networks and is not interpreted.
  */
final case class ByronBody(
    txs: Vector[ByronTxAux],
    delegation: Vector[ByronCert],
    rawDelegation: Bytes,
    update: UpdatePayload
)

object ByronBody:
  def decode(body: Bytes): Either[LedgerDecodeError, ByronBody] =
    for
      root <- CborRead.decode(body, ByronCbor.BodyLimits)
      xs <- CborRead.arrayN(root, 4, DecodeField.ByronBody)
      txs <- CborRead
        .array(xs(0), DecodeField.ByronTxPayload)
        .flatMap(_.traverse(ByronTx.decodeAux))
      certs <- CborRead
        .array(xs(2), DecodeField.ByronDelegationPayload)
        .flatMap(_.traverse(ByronCert.decode))
      update <- UpdatePayload.decode(xs(3))
      raw = xs(2).original
    yield ByronBody(txs, certs, raw, update.copy(raw = xs(3).original))

/** The Byron ledger: the `ChainValidationState` of cardano-ledger
  * (`Cardano.Chain.Block.Validation`) minus the previous-block hash, which the chain-follow state
  * tracks. Pure.
  * @param candidateBlocks
  *   Per candidate protocol version, the number of the block in which it became a candidate
  *   (`ByronTransition` of ouroboros-consensus).
  */
final case class ByronLedgerState(
    lastSlot: BigInt,
    tipBlockNo: BigInt,
    utxo: Map[TxIn, ByronOut],
    update: UpdateState,
    delegation: DelegationState,
    candidateBlocks: Map[ByronVersion, BigInt]
)

object ByronLedger:
  val MaxLovelace: BigInt = BigInt("45000000000000000")

  /** The protocol major version whose adoption is the transition to Shelley. */
  val ShelleyMajor: BigInt = 2

  /** @param signatures
    *   The Ed25519 verifier of the ledger's own signatures (transaction witnesses, delegation
    *   certificates, update proposals and votes); a test injects a failing provider here.
    */
  final case class Config(
      genesis: ByronGenesis,
      requiresNetworkMagic: Boolean,
      signatures: ByronSig.Verifier = ByronSig.Standard
  ):
    def magicId: BigInt = BigInt(genesis.protocolMagic)
    def magic: Bytes = ByronCbor.uint(magicId)
    def k: BigInt = genesis.securityParam
    def epochSlots: BigInt = genesis.epochSlots

    /** The genesis keys, each once: a set in the reference (`configGenesisKeyHashes`), whose size
      * the votes are counted against (`Block/Validation.hs:436-441`, cardano-ledger f649f975).
      */
    val genesisKeys: Set[Bytes] = genesis.genesisKeys.toSet

    /** The network magic carried by addresses: none on a `RequiresNoMagic` network (mainnet). */
    def addressMagic: Option[Long] = Option.when(requiresNetworkMagic)(genesis.protocolMagic)

  /** The UTxO of the genesis file: AVVM balances at redeem addresses, then the non-AVVM balances;
    * each entry spends from the pseudo transaction whose id is the address hash.
    */
  def genesisUtxo(
      genesis: ByronGenesis,
      addressMagic: Option[Long]
  ): Either[LedgerDecodeError, Map[TxIn, ByronOut]] =
    genesisUtxo(genesis.avvm, genesis.nonAvvm, addressMagic)

  def genesisUtxo(
      avvm: Vector[(Bytes, BigInt)],
      nonAvvm: Vector[(Bytes, BigInt)],
      addressMagic: Option[Long]
  ): Either[LedgerDecodeError, Map[TxIn, ByronOut]] =
    val balances =
      avvm.map((key, coin) => ByronAddress.redeem(key, addressMagic) -> coin) ++ nonAvvm
    balances.foldLeftM(Map.empty[TxIn, ByronOut]) { case (acc, (address, coin)) =>
      val in = TxIn(Blake2b.hash256.hash(address), 0)
      Either.cond(
        !acc.contains(in),
        acc.updated(in, ByronOut(address, coin)),
        LedgerDecodeError.DuplicateGenesisAddress
      )
    }

  extension [A](result: Either[ByronError | ProviderDefect, A])
    /** The refusal as the enclosing rule's, a provider defect as itself. */
    def refusedAs[E](refusal: ByronError => E): Either[E | ProviderDefect, A] = result match
      case Right(a)                => Right(a)
      case Left(e: ByronError)     => Left(refusal(e))
      case Left(d: ProviderDefect) => Left(d)

  /** The state at slot 0. A verifier that fails on a genesis certificate is a [[ProviderDefect]]:
    * the genesis cannot be checked, which is not a fault of the genesis.
    */
  def initial(config: Config): Either[LedgerDecodeError | ProviderDefect, ByronLedgerState] =
    val g = config.genesis
    for
      utxo <- genesisUtxo(g, config.addressMagic)
      certs = g.delegations.map(cert)
      delegation <- DelegationRules.refusedAs(
        DelegationRules.initial(config.magic, g.genesisKeys, certs, config.signatures)
      )(LedgerDecodeError.Delegation(_))
    yield ByronLedgerState(
      0,
      0,
      utxo,
      ByronUpdate.initial(g.params),
      delegation,
      Map.empty
    )

  /** A genesis delegation entry as a certificate (its signature is the `cert` field). */
  private def cert(d: xyz.kd5ujc.scarab.ledger.ByronDelegation): ByronCert =
    ByronCert(Bytes.empty, d.epoch, ByronCbor.uint(d.epoch), d.issuer, d.delegate, d.cert)

  private def epochOf(config: Config, slot: BigInt): BigInt = slot / config.epochSlots

  // ---------------------------------------------------------------- tick

  /** `applyChainTick`: entering a new epoch may adopt a confirmed protocol update; delegations due
    * by `slot` take effect.
    */
  def tick(config: Config, st: ByronLedgerState, slot: BigInt): ByronLedgerState =
    val epoch = epochOf(config, slot)
    val update =
      if epoch > epochOf(config, st.lastSlot) then
        ByronUpdate.registerEpoch(st.update, config.k, config.epochSlots, epoch)
      else st.update
    st.copy(update = update, delegation = DelegationRules.tick(st.delegation, epoch, slot))

  // ---------------------------------------------------------------- blocks

  /** The ledger rules for a main block (`updateBlock` of cardano-ledger) after the tick to its
    * slot: sizes, proofs, delegation certificates, transactions and the update payload.
    */
  def applyMain(
      config: Config,
      ticked: ByronLedgerState,
      header: Header.Byron,
      blockSize: Int,
      body: ByronBody
  ): Either[ByronError | ProviderDefect, ByronLedgerState] =
    val params = ticked.update.adoptedParams
    val slot = header.slot
    val main = header.main
    for
      _ <- Either.cond(
        header.protocolMagic == config.magicId,
        (),
        ByronError.ProtocolMagicMismatch(header.protocolMagic, config.magicId)
      )
      _ <- Either.cond(
        BigInt(header.raw.size) <= params.maxHeaderSize,
        (),
        ByronError.HeaderTooLarge(params.maxHeaderSize, header.raw.size)
      )
      _ <- Either.cond(
        BigInt(blockSize) <= params.maxBlockSize,
        (),
        ByronError.BlockTooLarge(params.maxBlockSize, blockSize)
      )
      _ <- checkProofs(header, body)
      issuerDelegate <- main
        .flatMap(_.signature match
          case d: Header.ByronSignature.Delegated => Some(ByronCbor.keyHash(d.delegate)))
        .toRight(ByronError.MissingDelegatedSignature)
      delegation <- DelegationRules.refusedAs(
        DelegationRules.update(
          DelegationRules.Env(
            config.magic,
            config.genesisKeys,
            epochOf(config, slot),
            slot,
            config.k,
            config.signatures
          ),
          ticked.delegation,
          body.delegation
        )
      )(ByronError.Delegation(_))
      utxo <- body.txs
        .foldLeftM[[A] =>> Either[ByronError | ProviderDefect, A], Map[TxIn, ByronOut]](
          ticked.utxo
        )(applyTx(config, params, _, _))
      update <- ByronUpdate.refusedAs(
        ByronUpdate.register(
          ByronUpdate.Env(
            config.magicId,
            config.magic,
            config.k,
            slot,
            config.genesisKeys.size,
            ticked.delegation.delegationMap,
            config.signatures
          ),
          ticked.update,
          body.update,
          header.blockVersion,
          issuerDelegate
        )
      )(ByronError.Update(_))
    yield
      val nowCandidates = update.candidates.map(_.version).toSet
      val candidateBlocks =
        ticked.candidateBlocks.view.filterKeys(nowCandidates.contains).toMap ++
          nowCandidates.filterNot(ticked.candidateBlocks.contains).map(_ -> header.blockNo)
      ticked.copy(
        lastSlot = slot,
        tipBlockNo = header.blockNo,
        utxo = utxo,
        update = update,
        delegation = delegation,
        candidateBlocks = candidateBlocks
      )

  /** An epoch-boundary block changes only the last slot, to its own: `boundaryBlockSlot` of its
    * epoch, the flattened slot (`Byron/API/Validation.hs:190-196`, cardano-ledger f649f975, #818).
    */
  def applyBoundary(
      ticked: ByronLedgerState,
      header: Header.Byron,
      blockSize: Int
  ): Either[ByronError, ByronLedgerState] =
    Either.cond(
      blockSize <= 2000000,
      ticked.copy(lastSlot = header.slot, tipBlockNo = header.blockNo),
      ByronError.BlockTooLarge(2000000, blockSize)
    )

  /** The header's proof against the body: transactions (count, Merkle root, witnesses hash),
    * delegation payload hash and update payload hash. The SSC proof is not checked, as upstream.
    */
  private[scarab] def checkProofs(header: Header.Byron, body: ByronBody): Either[ByronError, Unit] =
    val expected = for
      root <- CborRead.decode(header.bodyProof)
      xs <- CborRead.arrayN(root, 4, DecodeField.BodyProof)
      tx <- CborRead.arrayN(xs(0), 3, DecodeField.TxProof)
      count <- CborRead.uint(tx(0), DecodeField.TxCount)
      merkle <- CborRead.bytes(tx(1), DecodeField.TxRoot)
      witnesses <- CborRead.bytes(tx(2), DecodeField.WitnessesHash)
      dlg <- CborRead.bytes(xs(2), DecodeField.DelegationProof)
      upd <- CborRead.bytes(xs(3), DecodeField.UpdateProof)
    yield (count, merkle, witnesses, dlg, upd)
    expected.leftMap(ByronError.Decode(_)).flatMap { (count, merkle, witnesses, dlg, upd) =>
      val witnessBytes =
        ByronCbor.of(0x9f) ++ body.txs.foldLeft(Bytes.empty)(_ ++ _.rawWitnesses) ++ ByronCbor.of(
          0xff
        )
      for
        _ <- Either.cond(
          dlg == Blake2b.hash256.hash(body.rawDelegation),
          (),
          ByronError.ProofMismatch(ByronError.Proof.Delegation)
        )
        _ <- Either.cond(
          count == body.txs.size &&
            merkle == ByronTx.merkleRoot(body.txs.map(_.tx.raw)) &&
            witnesses == Blake2b.hash256.hash(witnessBytes),
          (),
          ByronError.ProofMismatch(ByronError.Proof.Transaction)
        )
        _ <- Either.cond(
          upd == Blake2b.hash256.hash(body.update.raw),
          (),
          ByronError.ProofMismatch(ByronError.Proof.Update)
        )
      yield ()
    }

  // ---------------------------------------------------------------- transactions

  /** Every output's address with its value, decoded as the reference decodes it with the
    * transaction, before any rule is checked (`TxOut`'s `decCBOR`, cardano-ledger f649f975,
    * `Cardano/Chain/UTxO/Tx.hs:216-219`; `Cardano/Chain/Common/Address.hs:172-176`).
    */
  private def destinations(tx: ByronTx): Either[ByronError, Vector[(ByronAddress, BigInt)]] =
    tx.outputs.traverse(out =>
      ByronAddress.decode(out.address).bimap(ByronError.Decode(_), _ -> out.value)
    )

  /** `validateTxOutNM` of every output in turn: its unknown attributes, then its network magic
    * (`Cardano/Chain/UTxO/Validation.hs:253-255,280-295`).
    */
  private def outputRules(
      config: Config,
      addresses: Vector[ByronAddress]
  ): Either[ByronError, Unit] =
    addresses.traverse_ { a =>
      for
        _ <- Either.cond(
          a.unknownAttributesLength < 128,
          (),
          ByronError.UnknownAttributes(ByronError.AttributeOwner.Address)
        )
        _ <- Either.cond(
          a.networkMagic == config.addressMagic,
          (),
          ByronError.NetworkMagicMismatch(config.addressMagic, a.networkMagic)
        )
      yield ()
    }

  private[scarab] def outputs(config: Config, tx: ByronTx): Either[ByronError, Unit] =
    destinations(tx).flatMap(paid => outputRules(config, paid.map(_._1)))

  /** The outputs of a transaction that `txOutputUTxO` indexes: it zips them with
    * `[0 ..] :: [Word16]` (cardano-ledger f649f975, `Cardano/Chain/UTxO/UTxO.hs:176-185`), so the
    * outputs past the first 65,536 enter neither the UTxO nor the output balance
    * (`Cardano/Chain/UTxO/Validation.hs:202-204`). `validateTx` still checks every output's
    * attributes and network magic (`Validation.hs:255`).
    */
  val IndexedOutputs: Int = 65536

  /** `updateUTxOTxWitness` (cardano-ledger f649f975, `Cardano/Chain/UTxO/Validation.hs:373-397`),
    * in its order: the address of every input (`UTxO.lookupAddress`, which refuses a missing input)
    * and the witnesses zipped with them; `validateTxAux` (`Validation.hs:189-217`): the size, the
    * minimum fee, the output balance, the input balance, the fee and the minimum it must reach;
    * then `updateUTxOTx` (`Validation.hs:365-370`): the checks of `validateTx`
    * (`Validation.hs:247-258`), the unknown transaction attributes and each output's attributes and
    * network magic, and the union of the remaining UTxO with the outputs. The output addresses are
    * decoded first, as the reference decodes them with the transaction ([[destinations]]).
    */
  def applyTx(
      config: Config,
      params: ByronParams,
      utxo: Map[TxIn, ByronOut],
      aux: ByronTxAux
  ): Either[ByronError | ProviderDefect, Map[TxIn, ByronOut]] =
    val tx = aux.tx
    val inputSet = tx.inputs.toSet
    for
      paid <- destinations(tx)
      resolved <- tx.inputs.traverse(i =>
        utxo.get(i).toRight(ByronError.MissingInput(i)).map(i -> _)
      )
      addresses <- resolved.traverse((i, o) =>
        ByronAddress.decode(o.address).leftMap(ByronError.Decode(_)).map(i -> _)
      )
      // `zip`: surplus witnesses or surplus inputs are ignored, as upstream does
      _ <- addresses
        .zip(aux.witnesses)
        .traverse_[[A] =>> Either[ByronError | ProviderDefect, A], Unit] {
          case ((in, address), w) => witness(config, tx, in, address, w)
        }
      _ <- Either.cond(
        BigInt(aux.raw.size) <= params.maxTxSize,
        (),
        ByronError.TxTooLarge(params.maxTxSize, aux.raw.size)
      )
      spent = inputSet.toVector.map(utxo)
      indexed = tx.outputs.take(IndexedOutputs)
      allRedeem = spent.forall(o => ByronAddress.decode(o.address).exists(_.isRedeem))
      minFee <-
        if allRedeem then Right(BigInt(0))
        else params.txFeePolicy.minimumFee(aux.raw.size).leftMap(ByronError.FeeCalculation(_))
      balanceOut = indexed.map(_.value).sum
      _ <- Either.cond(
        balanceOut <= MaxLovelace,
        (),
        ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.OutputBalance)
      )
      balanceIn = spent.map(_.value).sum
      _ <- Either.cond(
        balanceIn <= MaxLovelace,
        (),
        ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.InputBalance)
      )
      _ <- Either.cond(
        balanceIn >= balanceOut,
        (),
        ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.Fee)
      )
      _ <- Either.cond(
        balanceIn - balanceOut >= minFee,
        (),
        ByronError.FeeTooSmall(minFee, balanceIn - balanceOut)
      )
      _ <- Either.cond(
        tx.attributesLength < 128,
        (),
        ByronError.UnknownAttributes(ByronError.AttributeOwner.Transaction)
      )
      _ <- outputRules(config, paid.map(_._1))
      // `txOutputUTxO` (`UTxO/UTxO.hs:176-188`, cardano-ledger f649f975): under the hash of the
      // transaction encoded again, at the addresses encoded again (`toCompactAddress`,
      // `Common/Compact.hs:56-58`), whatever bytes the block holds
      outputs = paid.map(ByronCanonical.output(_, _))
      createdId = Blake2b.hash256.hash(
        ByronCanonical.transaction(tx.inputs, outputs, tx.attributes)
      )
      created = outputs.take(IndexedOutputs).zipWithIndex.map((o, ix) => TxIn(createdId, ix) -> o)
      remaining = utxo -- inputSet
      _ <- Either.cond(
        created.forall((i, _) => !remaining.contains(i)),
        (),
        ByronError.OverlappingOutputs
      )
    yield remaining ++ created

  private def witness(
      config: Config,
      tx: ByronTx,
      input: TxIn,
      address: ByronAddress,
      w: ByronWitness
  ): Either[ByronError | ProviderDefect, Unit] =
    val signedHash = ByronCbor.of(0x58, 0x20) ++ tx.id
    val (kind, key, signature) = w match
      case ByronWitness.VerKey(k, s) => (ByronSig.SignTx, k, s)
      case ByronWitness.Redeem(k, s) => (ByronSig.SignRedeemTx, k, s)
    val message = ByronSig.tag(kind, config.magic) ++ signedHash
    val verification = w match
      case _: ByronWitness.VerKey => ByronSig.verify(key, signature, message, config.signatures)
      case _: ByronWitness.Redeem =>
        ByronSig.verifyRedeem(key, signature, message, config.signatures)
    for
      verified <- verification.leftWiden[ByronError | ProviderDefect]
      _ <- Either.cond(verified, (), ByronError.WrongSignature(input))
      _ <- Either.cond(
        address.addrType == (w match
          case _: ByronWitness.VerKey => ByronAddress.VerKey
          case _: ByronWitness.Redeem => ByronAddress.Redeem) && address.checks(key),
        (),
        ByronError.WrongKey(input)
      )
    yield ()

  // ---------------------------------------------------------------- transition to Shelley

  /** The epoch in which the chain continues in Shelley, once known: the first epoch after
    * `candidate + 4k` slots for a candidate update to protocol major version 2 that is stable.
    * Stability is `2k` slots (the Byron ledger's own notion) or, as the hard-fork combinator
    * insists, `k` blocks since the block in which it became a candidate
    * (`Ouroboros.Consensus.Byron.ByronHFC.byronTransition`).
    */
  def transition(config: Config, st: ByronLedgerState): Option[BigInt] =
    transition(config.k, config.epochSlots, ShelleyMajor, st)

  /** [[transition]] for the security parameter `k`, the epoch size and the Shelley major version
    * the configuration triggers on (`TriggerHardForkAtVersion`).
    */
  def transition(
      k: BigInt,
      epochSlots: BigInt,
      shelleyMajor: BigInt,
      st: ByronLedgerState
  ): Option[BigInt] =
    // `cpuEpoch` and `isStable` (`Byron/Ledger/Inspect.hs:114-133,220-239`, ouroboros-consensus
    // 82ecba32)
    val stableAfter = ByronWords.slotSecurityParam(k)
    val takesEffectAfter = ByronWords.updateStabilityParam(k)
    def adoptionEpoch(c: CandidateUpdate): BigInt =
      ByronWords.addSlots(takesEffectAfter, c.slot) / epochSlots + 1
    st.update.candidates
      .filter(_.version.major == shelleyMajor)
      .collectFirst {
        case c if st.lastSlot - c.slot >= stableAfter => adoptionEpoch(c)
        case c if st.candidateBlocks.get(c.version).exists(b => st.tipBlockNo - b >= k) =>
          adoptionEpoch(c)
      }
