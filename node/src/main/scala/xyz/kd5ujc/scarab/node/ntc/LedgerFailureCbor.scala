// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.{NonEmptyChain, NonEmptyList}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.ledger.{PlutusFailure, TranslationError, TxOutSource}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AlonzoPlutusPurpose,
  AsItem,
  AsIx,
  BabbageContextError,
  CollectError,
  IsPhase2Valid,
  Mismatch,
  PlutusWithContext,
  Relation,
  ShelleyDelegCert,
  ShelleyTxCertRep,
  StoredTxOut,
  TxOut,
  Value
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxoPredFailure,
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  FailureDescription,
  LedgerMempoolEra,
  ShelleyDelegPredFailure,
  ShelleyDelegsPredFailure,
  ShelleyDelplPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyPoolPredFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  TagMismatchDescription
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  Allegra,
  Alonzo,
  Babbage,
  Coin,
  Credential,
  EraTag,
  KeyRole,
  Mary,
  ProtVer,
  Shelley,
  ShelleyBasedEra
}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellStateCodecs, NodeOrders, Versions}

/** The `ApplyTxError` of the eras from Shelley to Babbage written from the era rules' failures
  * (`newtype ApplyTxError era = …ApplyTxError (NonEmpty (ShelleyLedgerPredFailure era))`, its
  * `EncCBOR` the list's: `Shelley/API/Mempool.hs:326-328`, `Allegra.hs:38-41`, `Mary.hs:45-47`,
  * `Alonzo.hs:78-80`, `Babbage.hs:60-63`, cardano-ledger f649f975), each failure by the `EncCBOR`
  * instance of its type, constructor by constructor, at the lowest protocol version of the era
  * (`Versions.eraLow`; below 9 a set is a plain list), in the hard-fork combinator's wrapper (the
  * era's index), as [[ConwayFailureCbor]] writes Conway's. The instances, all cardano-ledger
  * f649f975:
  *
  *   - LEDGER, every era up to Babbage (`Shelley/Rules/Ledger.hs:215-221`): UTXOW 0, DELEGS 1, the
  *     withdrawals that name no account 2 and the incomplete ones 3; DELEGS
  *     (`Shelley/Rules/Delegs.hs:148-152`) holds DELPL at 1, DELPL (`Shelley/Rules/Delpl.hs`) POOL
  *     at 0 and DELEG at 1; DELEG `Shelley/Rules/Deleg.hs`, POOL `Shelley/Rules/Pool.hs:153-170`.
  *   - UTXOW: Shelley's (`Shelley/Rules/Utxow.hs:174-208`) for Shelley, Allegra and Mary; Alonzo's
  *     (`Alonzo/Rules/Utxow.hs:169-176`) holds Shelley's at 0; Babbage's
  *     (`Babbage/Rules/Utxow.hs:153-157`) holds Alonzo's at 1 and UTXO at 2.
  *   - UTXO: Shelley's (`Shelley/Rules/Utxo.hs:226-240`), Allegra's for Allegra and Mary
  *     (`Allegra/Rules/Utxo.hs:339-351`), Alonzo's (`Alonzo/Rules/Utxo.hs:647-685`), which holds
  *     UTXOS at 7 (`Alonzo/Rules/Utxos.hs:353-356`, PPUP at 2 there), and Babbage's
  *     (`Babbage/Rules/Utxo.hs:553-556`), which holds Alonzo's at 1. PPUP (`Shelley/Rules/Ppup.hs`)
  *     sits under UTXO at 7 before Alonzo.
  *
  * A `Mismatch` is the record `[supplied, expected]` in one field (`To m`, `EncCBOR (Mismatch r
  * a)`, `BaseTypes.hs:854-859`). A coin, a value and a balance are `encodeInteger` 's (a bignum
  * past 64 bits); a set of addresses is in the reference's order of addresses (the derived `Ord
  * Addr`, [[ConwayFailureCbor.addrOrder]]). Outputs, accounts and credentials are written by the
  * writers the node's encoders share ([[FailureCbor]]) from the era's values.
  *
  * A failure has no bytes ([[Unencodable]]) where the reference has no constructor for what the
  * node holds ([[NoReferenceEncoding]]), or where a script's failure cannot be described
  * ([[RefusalPresentationError]]). Before Conway the reference has no free-text failure to send in
  * its place.
  */
object LedgerFailureCbor:
  import FailureCbor.{coin as uint, hash, hashSet, list, map, maybe, maybeHash, put, set, txIn}
  import NodeOrders.given

  private type W = CborOut

  /** What the reference has no constructor for before Conway: a context error of the node's own, or
    * of a build whose Alonzo or Babbage never raises it, and a certificate a purpose names that no
    * script of these eras witnesses (only a delegation certificate is one,
    * `getScriptWitnessShelleyTxCert`, `Shelley/TxCert.hs:577-586`, cardano-ledger f649f975).
    */
  enum NoReferenceEncoding extends DomainError:
    case AlonzoContext(error: AlonzoContextError[Alonzo])
    case BabbageContext(error: AlonzoContextError[Babbage])
    case Certificate(cert: ShelleyTxCertRep)

    def message: String = this match
      case AlonzoContext(error)  => s"no reference encoding of the Alonzo context error $error"
      case BabbageContext(error) => s"no reference encoding of the Babbage context error $error"
      case Certificate(cert)     => s"no reference encoding of the certificate $cert in a purpose"

  /** Why a failure has no bytes. */
  type Unencodable = RefusalPresentationError | NoReferenceEncoding

  private type Result[A] = Either[Unencodable, A]

  /** The reason item of `MsgRejectTx` for a transaction of `era` its LEDGER refused: the hard-fork
    * combinator's `ApplyTxErr`, the era's index and the list of the failures.
    */
  def applyTxError[E <: EraTag](
      era: LedgerMempoolEra[E],
      failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]
  ): Result[Bytes] =
    val (index, encoded) = era match
      case LedgerMempoolEra.SShelley => (Era.Shelley, failures.traverse(shelley))
      case LedgerMempoolEra.SAllegra => (Era.Allegra, failures.traverse(allegra))
      case LedgerMempoolEra.SMary    => (Era.Mary, failures.traverse(mary))
      case LedgerMempoolEra.SAlonzo  => (Era.Alonzo, failures.traverse(alonzo))
      case LedgerMempoolEra.SBabbage => (Era.Babbage, failures.traverse(babbage))
    encoded.map { es =>
      build { w =>
        w.array(1).array(2).uint(index.index)
        list(w, es.toChain.toVector)(raw)
      }
    }

  // ---- each era's tree

  def shelley(f: ShelleyLedgerPredFailure[Shelley]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SShelley)
    val stored = StoredTxOut.shelley
    ledger[Shelley](f)(
      shelleyUtxow[Shelley](_)(
        shelleyUtxo[Shelley](_)(ppup[Shelley], stored, output(stored)),
        identity
      ),
      shelleyDelegs[Shelley](_)(shelleyDelpl[Shelley](_)(pool[Shelley], shelleyDeleg[Shelley]))
    )

  def allegra(f: ShelleyLedgerPredFailure[Allegra]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SAllegra)
    val stored = StoredTxOut.allegra
    ledger[Allegra](f)(
      shelleyUtxow[Allegra](_)(
        allegraUtxo[Allegra](_)(ppup[Allegra], stored, output(stored)),
        identity
      ),
      shelleyDelegs[Allegra](_)(shelleyDelpl[Allegra](_)(pool[Allegra], shelleyDeleg[Allegra]))
    )

  def mary(f: ShelleyLedgerPredFailure[Mary]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SMary)
    val stored = StoredTxOut.mary
    ledger[Mary](f)(
      shelleyUtxow[Mary](_)(allegraUtxo[Mary](_)(ppup[Mary], stored, output(stored)), identity),
      shelleyDelegs[Mary](_)(shelleyDelpl[Mary](_)(pool[Mary], shelleyDeleg[Mary]))
    )

  /** `EncCBOR (AlonzoUtxosPredFailure Alonzo)` (`Alonzo/Rules/Utxos.hs:353-356`, cardano-ledger
    * f649f975): Alonzo's UTXOS failure item.
    */
  private[ntc] def utxosAlonzo(f: AlonzoUtxosPredFailure[Alonzo]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SAlonzo)
    alonzoUtxos[Alonzo](f)(
      collect[Alonzo](_)(purpose[Alonzo](_)(certOf(_.rep)), alonzoContext),
      ppup[Alonzo]
    )

  /** `EncCBOR (AlonzoUtxosPredFailure Babbage)` (`Alonzo/Rules/Utxos.hs:353-356`, cardano-ledger
    * f649f975): Babbage's UTXOS failure item.
    */
  private[ntc] def utxosBabbage(f: AlonzoUtxosPredFailure[Babbage]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SBabbage)
    alonzoUtxos[Babbage](f)(
      collect[Babbage](_)(purpose[Babbage](_)(certOf(_.rep)), babbageContext),
      ppup[Babbage]
    )

  def alonzo(f: ShelleyLedgerPredFailure[Alonzo]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SAlonzo)
    val stored = StoredTxOut.alonzo
    val utxo: AlonzoUtxoPredFailure[Alonzo] => Result[Bytes] =
      alonzoUtxo[Alonzo](_)(utxosAlonzo, stored, alonzoOutput)
    ledger[Alonzo](f)(
      alonzoUtxow[Alonzo](_)(
        shelleyUtxow[Alonzo](_)(utxo, identity),
        purpose[Alonzo](_)(certOf(_.rep)),
        ix => (ix.tag, ix.ix.value)
      ),
      shelleyDelegs[Alonzo](_)(shelleyDelpl[Alonzo](_)(pool[Alonzo], shelleyDeleg[Alonzo]))
    )

  def babbage(f: ShelleyLedgerPredFailure[Babbage]): Result[Bytes] =
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SBabbage)
    val stored = StoredTxOut.babbage
    val itemPurpose: AlonzoPlutusPurpose[AsItem, Babbage] => Result[Bytes] =
      purpose[Babbage](_)(certOf(_.rep))
    val utxo: BabbageUtxoPredFailure[Babbage] => Result[Bytes] =
      babbageUtxo(_)(
        alonzoUtxo[Babbage](_)(utxosBabbage, stored, output(stored)),
        output(stored)
      )
    ledger[Babbage](f)(
      babbageUtxow(_)(
        alonzoUtxow[Babbage](_)(
          shelleyUtxow[Babbage](_)(utxo, identity),
          itemPurpose,
          ix => (ix.tag, ix.ix.value)
        ),
        utxo
      ),
      shelleyDelegs[Babbage](_)(shelleyDelpl[Babbage](_)(pool[Babbage], shelleyDeleg[Babbage]))
    )

  // ---- helpers

  private def raw(w: W, b: Bytes): Unit = { w.raw(b); () }

  private def build(body: W => Unit): Bytes = CborOut.build(body)

  /** `Sum c tag !> To x`: `[tag, x]`, `x` already written. */
  private def sum(tag: Int)(payload: Bytes): Bytes = build(w => raw(w.array(2).uint(tag), payload))

  /** `To m` (`EncCBOR (Mismatch r a)`, `BaseTypes.hs:854-859`, cardano-ledger f649f975):
    * `[supplied, expected]`.
    */
  private def mismatch[R <: Relation, A](w: W, m: Mismatch[R, A])(each: (W, A) => Unit): Unit =
    w.array(2); each(w, m.supplied); each(w, m.expected)

  /** `EncCBOR Coin`, its `Integer` 's (`Coin.hs:93-106`, cardano-ledger f649f975). */
  private def coin(w: W, c: Coin): Unit = { w.integer(c.value); () }

  private def credential[R <: KeyRole](w: W, c: Credential[R]): W =
    put(w, c)(using HaskellStateCodecs.credential[R])

  private def account(w: W, a: AccountAddress): W =
    FailureCbor.rewardAccount(w, Convert.rewardAccountBack(a))

  private def epoch(w: W, e: xyz.kd5ujc.scarab.ledger.state.EpochNo): Unit =
    put(w, e)(using HaskellStateCodecs.epochNo); ()

  /** `EncCBOR (AlonzoTxOut era)` (`Alonzo/TxOut.hs:374-386`, cardano-ledger f649f975): an Alonzo
    * output written from its fields, its address the compact bytes the output holds
    * (`mkTxOutCompact`, `:471-481`): of lovelace only, the address written again; of a value with
    * assets, the bytes read ([[xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTxOut.encCBOR]]).
    */
  private def alonzoOutput(w: W, o: TxOut[Alonzo]): Unit =
    w.raw(xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTxOut.encCBOR.encCBOR(o).bytes); ()

  private def output[E <: EraTag](stored: StoredTxOut[E])(w: W, o: TxOut[E]): Unit =
    FailureCbor.txOut(w, stored.toStored(o)); ()

  /** `EncCBOR Coin` before Mary, `EncCBOR MaryValue` from Mary (`Mary/Value.hs:342-350`,
    * cardano-ledger f649f975): the coin alone, or `[coin, multi-asset]`, every integer
    * `encodeInteger` 's. A value of Shelley or Allegra has no asset, so it is the coin.
    */
  private def value[E <: EraTag](stored: StoredTxOut[E])(w: W, v: Value[E])(using ProtVer): Unit =
    val flat = stored.storedValue(v)
    if flat.assets.isEmpty then { w.integer(flat.coin); () }
    else
      w.array(2).integer(flat.coin)
      map(w, flat.assets)(
        (k, policy) => { k.bytes(policy); () },
        (k, assets) =>
          map(k, assets)((k2, name) => { k2.bytes(name); () }, (k2, q) => { k2.integer(q); () })
          ()
      )
      ()

  private def units(w: W, u: xyz.kd5ujc.scarab.plutus.ExUnits): Unit =
    w.array(2).integer(u.mem).integer(u.steps); ()

  /** `EncCBOR ValidityInterval` (`Allegra/Scripts.hs:144-148`, cardano-ledger f649f975): two strict
    * maybes.
    */
  private def interval(w: W, vi: xyz.kd5ujc.scarab.ledger.era.ValidityInterval): Unit =
    w.array(2)
    maybe(w, vi.invalidBefore)((k, s) => k.uint(s))
    maybe(w, vi.invalidHereafter)((k, s) => k.uint(s))
    ()

  // ---- LEDGER, DELEGS, DELPL, DELEG, POOL

  /** `EncCBOR (ShelleyLedgerPredFailure era)` (`Shelley/Rules/Ledger.hs:215-221`, cardano-ledger
    * f649f975): each missing account with the amount, each incomplete withdrawal with `[amount,
    * balance]`.
    */
  private def ledger[E <: EraTag](f: ShelleyLedgerPredFailure[E])(
      utxow: xyz.kd5ujc.scarab.ledger.era.rules.UtxowPredFailure[E] => Result[Bytes],
      delegs: xyz.kd5ujc.scarab.ledger.era.rules.DelegsPredFailure[E] => Result[Bytes]
  )(using ProtVer): Result[Bytes] =
    import ShelleyLedgerPredFailure.*
    f match
      case UtxowFailure(u)  => utxow(u).map(sum(0))
      case DelegsFailure(d) => delegs(d).map(sum(1))
      case ShelleyWithdrawalsMissingAccounts(ws) =>
        Right(build { w =>
          w.array(2).uint(2)
          map(w, ws.map((a, c) => Convert.rewardAccountBack(a) -> c))(
            FailureCbor.rewardAccount,
            coin
          )
        })
      case ShelleyIncompleteWithdrawals(ms) =>
        Right(build { w =>
          w.array(2).uint(3)
          map(w, ms.toSortedMap.toMap.map((a, m) => Convert.rewardAccountBack(a) -> m))(
            FailureCbor.rewardAccount,
            (k, m) => mismatch(k, m)(coin)
          )
        })

  /** `EncCBOR (ShelleyDelegsPredFailure era)` (`Shelley/Rules/Delegs.hs:148-152`, cardano-ledger
    * f649f975): DELPL's at 1.
    */
  private def shelleyDelegs[E <: EraTag](f: ShelleyDelegsPredFailure[E])(
      delpl: xyz.kd5ujc.scarab.ledger.era.rules.DelplPredFailure[E] => Result[Bytes]
  ): Result[Bytes] = f match
    case ShelleyDelegsPredFailure.DelplFailure(d) => delpl(d).map(sum(1))

  /** `EncCBOR (ShelleyDelplPredFailure era)` (`Shelley/Rules/Delpl.hs`, cardano-ledger f649f975):
    * POOL's at 0, DELEG's at 1.
    */
  private def shelleyDelpl[E <: EraTag](f: ShelleyDelplPredFailure[E])(
      pool: xyz.kd5ujc.scarab.ledger.era.rules.PoolPredFailure[E] => Bytes,
      deleg: xyz.kd5ujc.scarab.ledger.era.rules.DelegPredFailure[E] => Bytes
  ): Result[Bytes] = f match
    case ShelleyDelplPredFailure.PoolFailure(p)  => Right(sum(0)(pool(p)))
    case ShelleyDelplPredFailure.DelegFailure(d) => Right(sum(1)(deleg(d)))

  /** `EncCBOR (ShelleyDelegPredFailure era)` (`Shelley/Rules/Deleg.hs`, cardano-ledger f649f975):
    * tags 0 to 9, then 11 to 16; a pot `0` for the reserves and `1` for the treasury.
    */
  private def shelleyDeleg[E <: EraTag](f: ShelleyDelegPredFailure[E]): Bytes = build { w =>
    import ShelleyDelegPredFailure.*
    def pot(p: xyz.kd5ujc.scarab.ledger.era.MIRPot): Unit = p match
      case xyz.kd5ujc.scarab.ledger.era.MIRPot.ReservesMIR => w.uint(0); ()
      case xyz.kd5ujc.scarab.ledger.era.MIRPot.TreasuryMIR => w.uint(1); ()
    f match
      case StakeKeyAlreadyRegisteredDELEG(c)     => w.array(2).uint(0); credential(w, c)
      case StakeKeyNotRegisteredDELEG(c)         => w.array(2).uint(1); credential(w, c)
      case StakeKeyNonZeroAccountBalanceDELEG(c) => w.array(2).uint(2); coin(w, c)
      case StakeDelegationImpossibleDELEG(c)     => w.array(2).uint(3); credential(w, c)
      case WrongCertificateTypeDELEG()           => w.array(1).uint(4)
      case GenesisKeyNotInMappingDELEG(g)        => w.array(2).uint(5).bytes(g.bytes)
      case DuplicateGenesisDelegateDELEG(d)      => w.array(2).uint(6).bytes(d.bytes)
      case InsufficientForInstantaneousRewardsDELEG(p, m) =>
        w.array(3).uint(7); pot(p); mismatch(w, m)(coin)
      case MIRCertificateTooLateinEpochDELEG(m) =>
        w.array(2).uint(8); mismatch(w, m)((k, s) => { k.uint(s.toBigInt); () })
      case DuplicateGenesisVRFDELEG(vrf)     => w.array(2).uint(9).bytes(vrf.bytes)
      case MIRTransferNotCurrentlyAllowed()  => w.array(1).uint(11)
      case MIRNegativesNotCurrentlyAllowed() => w.array(1).uint(12)
      case InsufficientForTransferDELEG(p, m) =>
        w.array(3).uint(13); pot(p); mismatch(w, m)(coin)
      case MIRProducesNegativeUpdate() => w.array(1).uint(14)
      case MIRNegativeTransfer(p, c) =>
        w.array(3).uint(15); pot(p); coin(w, c)
      case DelegateeNotRegisteredDELEG(p) => w.array(2).uint(16).bytes(p.bytes)
    ()
  }

  /** `EncCBOR (ShelleyPoolPredFailure era)` (`Shelley/Rules/Pool.hs:153-170`, cardano-ledger
    * f649f975), as Conway's: the retirement's current epoch (the expected of its first mismatch)
    * then its second mismatch in line, the cost's in line, the network's swapped.
    */
  private def pool[E <: EraTag](f: ShelleyPoolPredFailure[E]): Bytes = build { w =>
    import ShelleyPoolPredFailure.*
    f match
      case StakePoolNotRegisteredOnKeyPOOL(p) => w.array(2).uint(0).bytes(p.bytes)
      case StakePoolRetirementWrongEpochPOOL(current, latest) =>
        w.array(4).uint(1); epoch(w, current.expected); epoch(w, latest.supplied)
        epoch(w, latest.expected)
      case StakePoolCostTooLowPOOL(m) =>
        w.array(3).uint(3); coin(w, m.supplied); coin(w, m.expected)
      case WrongNetworkPOOL(m, p) =>
        w.array(4).uint(4).uint(m.expected.wire).uint(m.supplied.wire).bytes(p.bytes)
      case PoolMedataHashTooBig(p, size)     => w.array(3).uint(5).bytes(p.bytes).int(size)
      case VRFKeyHashAlreadyRegistered(p, v) => w.array(3).uint(6).bytes(p.bytes).bytes(v.bytes)
    ()
  }

  // ---- UTXOW

  /** `EncCBOR (ShelleyUtxowPredFailure era)` (`Shelley/Rules/Utxow.hs:174-208`, cardano-ledger
    * f649f975): tags 0 to 10, each hash set a set, the metadata hashes' mismatch a record.
    */
  private def shelleyUtxow[E <: EraTag](f: ShelleyUtxowPredFailure[E])(
      utxo: xyz.kd5ujc.scarab.ledger.era.rules.UtxoPredFailure[E] => Result[Bytes],
      signers: xyz.kd5ujc.scarab.ledger.era.rules.MirSigners[E] => Set[Bytes]
  )(using ProtVer): Result[Bytes] =
    import ShelleyUtxowPredFailure.*
    def hashes(tag: Int, hs: Set[Bytes]): Result[Bytes] =
      Right(build { w =>
        w.array(2).uint(tag); hashSet(w, hs)
      })
    f match
      case InvalidWitnessesUTXOW(keys) =>
        Right(build { w =>
          w.array(2).uint(0); list(w, keys.toList)(hash)
        })
      case MissingVKeyWitnessesUTXOW(hs)       => hashes(1, hs.toSortedSet)
      case MissingScriptWitnessesUTXOW(hs)     => hashes(2, hs.toSortedSet)
      case ScriptWitnessNotValidatingUTXOW(hs) => hashes(3, hs.toSortedSet)
      case UtxoFailure(u)                      => utxo(u).map(sum(4))
      case MIRInsufficientGenesisSigsUTXOW(s)  => hashes(5, signers(s))
      case MissingTxBodyMetadataHash(h)        => Right(build(_.array(2).uint(6).bytes(h)))
      case MissingTxMetadata(h)                => Right(build(_.array(2).uint(7).bytes(h)))
      case ConflictingMetadataHash(m) =>
        Right(build { w =>
          w.array(2).uint(8); mismatch(w, m)((k, h) => { k.bytes(h); () })
        })
      case InvalidMetadata()                  => Right(build(_.array(1).uint(9)))
      case ExtraneousScriptWitnessesUTXOW(hs) => hashes(10, hs.toSortedSet)

  /** `EncCBOR (AlonzoUtxowPredFailure era)` (`Alonzo/Rules/Utxow.hs:169-176`, cardano-ledger
    * f649f975): Shelley's at 0, then Alonzo's own; a missing redeemer `[purpose, script hash]`, an
    * extra one `[tag, index]`, the integrity hash's mismatch a record before the bytes it is over.
    */
  private def alonzoUtxow[E <: EraTag](f: AlonzoUtxowPredFailure[E])(
      shelley: ShelleyUtxowPredFailure[E] => Result[Bytes],
      purpose: xyz.kd5ujc.scarab.ledger.era.PlutusPurpose[AsItem, E] => Result[Bytes],
      pointer: xyz.kd5ujc.scarab.ledger.era.PlutusPurpose[AsIx, E] => (Int, BigInt)
  )(using ProtVer): Result[Bytes] =
    import AlonzoUtxowPredFailure.*
    f match
      case ShelleyInAlonzoUtxowPredFailure(s) => shelley(s).map(sum(0))
      case MissingRedeemers(ps) =>
        ps.traverse((p, h) => purpose(p).map(_ -> h)).map { entries =>
          build { w =>
            w.array(2).uint(1)
            list(w, entries.toList) { case (k, (p, h)) => k.array(2).raw(p).bytes(h); () }
          }
        }
      case MissingRequiredDatums(missing, received) =>
        Right(build { w =>
          w.array(3).uint(2); hashSet(w, missing.toSortedSet); hashSet(w, received)
        })
      case NotAllowedSupplementalDatums(unallowed, acceptable) =>
        Right(build { w =>
          w.array(3).uint(3); hashSet(w, unallowed.toSortedSet); hashSet(w, acceptable)
        })
      case PPViewHashesDontMatch(m) =>
        Right(build { w =>
          w.array(2).uint(4); mismatch(w, m)((k, h) => { maybeHash(k, h); () })
        })
      case UnspendableUTxONoDatumHash(ins) =>
        Right(build { w =>
          w.array(2).uint(6); set(w, ins.toSortedSet)(txIn)
        })
      case ExtraRedeemers(ps) =>
        Right(build { w =>
          w.array(2).uint(7)
          list(w, ps.toList.map(pointer)) { case (k, (tag, ix)) =>
            k.array(2).uint(tag).uint(ix); ()
          }
        })
      case ScriptIntegrityHashMismatch(m, over) =>
        Right(build { w =>
          w.array(3).uint(8); mismatch(w, m)((k, h) => { maybeHash(k, h); () }); maybeHash(w, over)
          ()
        })

  /** `EncCBOR (BabbageUtxowPredFailure era)` (`Babbage/Rules/Utxow.hs:153-157`, cardano-ledger
    * f649f975): Alonzo's at 1, UTXO at 2, the malformed scripts at 3 and 4, the integrity hash's
    * mismatch at 5.
    */
  private def babbageUtxow(f: BabbageUtxowPredFailure[Babbage])(
      alonzo: AlonzoUtxowPredFailure[Babbage] => Result[Bytes],
      utxo: BabbageUtxoPredFailure[Babbage] => Result[Bytes]
  )(using ProtVer): Result[Bytes] =
    import BabbageUtxowPredFailure.*
    f match
      case AlonzoInBabbageUtxowPredFailure(a) => alonzo(a).map(sum(1))
      case UtxoFailure(u)                     => utxo(u).map(sum(2))
      case MalformedScriptWitnesses(hs) =>
        Right(build { w =>
          w.array(2).uint(3); hashSet(w, hs.toSortedSet)
        })
      case MalformedReferenceScripts(hs) =>
        Right(build { w =>
          w.array(2).uint(4); hashSet(w, hs.toSortedSet)
        })
      case ScriptIntegrityHashMismatch(m, over) =>
        Right(build { w =>
          w.array(3).uint(5); mismatch(w, m)((k, h) => { maybeHash(k, h); () }); maybeHash(w, over)
          ()
        })

  // ---- UTXO

  /** `EncCBOR (ShelleyUtxoPredFailure era)` (`Shelley/Rules/Utxo.hs:226-240`, cardano-ledger
    * f649f975): tags 0 to 10.
    */
  private def shelleyUtxo[E <: EraTag](f: ShelleyUtxoPredFailure[E])(
      ppup: xyz.kd5ujc.scarab.ledger.era.rules.PpupPredFailure[E] => Bytes,
      stored: StoredTxOut[E],
      out: (W, TxOut[E]) => Unit
  )(using ProtVer): Result[Bytes] =
    import ShelleyUtxoPredFailure.*
    f match
      case BadInputsUTxO(ins) =>
        Right(build(w => { w.array(2).uint(0); set(w, ins.toSortedSet)(txIn); () }))
      case ExpiredUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(1); mismatch(w, m)(uint)
        })
      case MaxTxSizeUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(2); mismatch(w, m)(uint)
        })
      case InputSetEmptyUTxO() => Right(build(_.array(1).uint(3)))
      case FeeTooSmallUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(4); mismatch(w, m)(coin)
        })
      case ValueNotConservedUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(5); mismatch(w, m)(value(stored))
        })
      case OutputTooSmallUTxO(os) =>
        Right(build { w =>
          w.array(2).uint(6); list(w, os.toList)(out)
        })
      case UpdateFailure(p)                 => Right(sum(7)(ppup(p)))
      case WrongNetwork(network, addresses) => Right(wrongNetwork(8, network, addresses))
      case WrongNetworkWithdrawal(network, accounts) =>
        Right(wrongNetworkWithdrawal(9, network, accounts))
      case OutputBootAddrAttrsTooBig(os) =>
        Right(build { w =>
          w.array(2).uint(10); list(w, os.toList)(out)
        })

  private def wrongNetwork(
      tag: Int,
      network: xyz.kd5ujc.scarab.ledger.state.Network,
      addresses: cats.data.NonEmptySet[xyz.kd5ujc.scarab.ledger.Address]
  )(using ProtVer): Bytes = build { w =>
    w.array(3).uint(tag).uint(network.wire)
    FailureCbor.addressSet(w, addresses.toSortedSet.toList)(ConwayFailureCbor.addrOrder)
    ()
  }

  private def wrongNetworkWithdrawal(
      tag: Int,
      network: xyz.kd5ujc.scarab.ledger.state.Network,
      accounts: cats.data.NonEmptySet[AccountAddress]
  )(using ProtVer): Bytes = build { w =>
    w.array(3).uint(tag).uint(network.wire)
    set(w, accounts.toSortedSet)((k, a) => { account(k, a); () })
    ()
  }

  /** `EncCBOR (AllegraUtxoPredFailure era)` (`Allegra/Rules/Utxo.hs:339-351`, cardano-ledger
    * f649f975), Allegra's and Mary's: Shelley's tags but the validity interval at 1, and an output
    * too big at 12.
    */
  private def allegraUtxo[E <: EraTag](f: AllegraUtxoPredFailure[E])(
      ppup: xyz.kd5ujc.scarab.ledger.era.rules.PpupPredFailure[E] => Bytes,
      stored: StoredTxOut[E],
      out: (W, TxOut[E]) => Unit
  )(using ProtVer): Result[Bytes] =
    import AllegraUtxoPredFailure.*
    f match
      case BadInputsUTxO(ins) =>
        Right(build(w => { w.array(2).uint(0); set(w, ins.toSortedSet)(txIn); () }))
      case OutsideValidityIntervalUTxO(vi, slot) =>
        Right(build { w =>
          w.array(3).uint(1); interval(w, vi); w.uint(slot); ()
        })
      case MaxTxSizeUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(2); mismatch(w, m)(uint)
        })
      case InputSetEmptyUTxO() => Right(build(_.array(1).uint(3)))
      case FeeTooSmallUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(4); mismatch(w, m)(coin)
        })
      case ValueNotConservedUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(5); mismatch(w, m)(value(stored))
        })
      case OutputTooSmallUTxO(os) =>
        Right(build { w =>
          w.array(2).uint(6); list(w, os.toList)(out)
        })
      case UpdateFailure(p)                 => Right(sum(7)(ppup(p)))
      case WrongNetwork(network, addresses) => Right(wrongNetwork(8, network, addresses))
      case WrongNetworkWithdrawal(network, accounts) =>
        Right(wrongNetworkWithdrawal(9, network, accounts))
      case OutputBootAddrAttrsTooBig(os) =>
        Right(build { w =>
          w.array(2).uint(10); list(w, os.toList)(out)
        })
      case OutputTooBigUTxO(os) =>
        Right(build { w =>
          w.array(2).uint(12); list(w, os.toList)(out)
        })

  /** `EncCBOR (AlonzoUtxoPredFailure era)` (`Alonzo/Rules/Utxo.hs:647-685`, cardano-ledger
    * f649f975): tags 0 to 20 but 11; UTXOS at 7; an output too big `[size, maximum, output]`; a
    * balance a `DeltaCoin` 's integer; each mismatch a record.
    */
  private def alonzoUtxo[E <: EraTag](f: AlonzoUtxoPredFailure[E])(
      utxos: xyz.kd5ujc.scarab.ledger.era.rules.UtxosPredFailure[E] => Result[Bytes],
      stored: StoredTxOut[E],
      out: (W, TxOut[E]) => Unit
  )(using ProtVer): Result[Bytes] =
    import AlonzoUtxoPredFailure.*
    def outs(tag: Int, os: NonEmptyList[TxOut[E]]): Result[Bytes] =
      Right(build { w =>
        w.array(2).uint(tag); list(w, os.toList)(out)
      })
    f match
      case BadInputsUTxO(ins) =>
        Right(build(w => { w.array(2).uint(0); set(w, ins.toSortedSet)(txIn); () }))
      case OutsideValidityIntervalUTxO(vi, slot) =>
        Right(build { w =>
          w.array(3).uint(1); interval(w, vi); w.uint(slot); ()
        })
      case MaxTxSizeUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(2); mismatch(w, m)(uint)
        })
      case InputSetEmptyUTxO() => Right(build(_.array(1).uint(3)))
      case FeeTooSmallUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(4); mismatch(w, m)(coin)
        })
      case ValueNotConservedUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(5); mismatch(w, m)(value(stored))
        })
      case OutputTooSmallUTxO(os)           => outs(6, os)
      case UtxosFailure(u)                  => utxos(u).map(sum(7))
      case WrongNetwork(network, addresses) => Right(wrongNetwork(8, network, addresses))
      case WrongNetworkWithdrawal(network, accounts) =>
        Right(wrongNetworkWithdrawal(9, network, accounts))
      case OutputBootAddrAttrsTooBig(os) => outs(10, os)
      case OutputTooBigUTxO(os) =>
        Right(build { w =>
          w.array(2).uint(12)
          list(w, os.toList) { case (k, (size, max, o)) =>
            k.array(3).int(size).int(max); out(k, o)
          }
        })
      case InsufficientCollateral(balance, required) =>
        Right(build { w =>
          w.array(3).uint(13).int(balance.value); coin(w, required)
        })
      case ScriptsNotPaidUTxO(os) =>
        Right(build { w =>
          w.array(2).uint(14)
          map(w, os.toSortedMap.toMap)(txIn, out)
          ()
        })
      case ExUnitsTooBigUTxO(m) =>
        Right(build { w =>
          w.array(2).uint(15); mismatch(w, m)(units)
        })
      case CollateralContainsNonADA(v) =>
        Right(build { w =>
          w.array(2).uint(16); value(stored)(w, v)
        })
      case WrongNetworkInTxBody(m) =>
        Right(build { w =>
          w.array(2).uint(17); mismatch(w, m)((k, n) => { k.uint(n.wire); () })
        })
      case OutsideForecast(slot) => Right(build(_.array(2).uint(18).uint(slot)))
      case TooManyCollateralInputs(m) =>
        Right(build { w =>
          w.array(2).uint(19); mismatch(w, m)((k, n) => { k.uint(n.value); () })
        })
      case NoCollateralInputs() => Right(build(_.array(1).uint(20)))

  /** `EncCBOR (BabbageUtxoPredFailure era)` (`Babbage/Rules/Utxo.hs:553-556`, cardano-ledger
    * f649f975): Alonzo's at 1, then Babbage's own; a balance a `DeltaCoin` 's integer.
    */
  private def babbageUtxo(f: BabbageUtxoPredFailure[Babbage])(
      alonzo: AlonzoUtxoPredFailure[Babbage] => Result[Bytes],
      out: (W, TxOut[Babbage]) => Unit
  ): Result[Bytes] =
    import BabbageUtxoPredFailure.*
    f match
      case AlonzoInBabbageUtxoPredFailure(a) => alonzo(a).map(sum(1))
      case IncorrectTotalCollateralField(provided, declared) =>
        Right(build { w =>
          w.array(3).uint(2).int(provided.value); coin(w, declared)
        })
      case BabbageOutputTooSmallUTxO(os) =>
        Right(build { w =>
          w.array(2).uint(3)
          list(w, os.toList) { case (k, (o, least)) =>
            k.array(2); out(k, o); coin(k, least)
          }
        })
      case BabbageNonDisjointRefInputs(ins) =>
        Right(build { w =>
          w.array(2).uint(4); list(w, ins.toList)(txIn)
        })

  // ---- UTXOS, PPUP

  /** `EncCBOR (AlonzoUtxosPredFailure era)` (`Alonzo/Rules/Utxos.hs:353-356`, cardano-ledger
    * f649f975): `[0, isValid, description]`, `[1, errors]` and `[2, ppup]`; the description
    * (`EncCBOR TagMismatchDescription`, `:299-301`) `[0]` or `[1, failures]`, each failure `[1,
    * text, bytes]` (`EncCBOR FailureDescription`, `:265-270`), as Conway's ([[ConwayFailureCbor]]).
    */
  private def alonzoUtxos[E <: EraTag](f: AlonzoUtxosPredFailure[E])(
      collect: CollectError[E] => Result[Bytes],
      ppup: xyz.kd5ujc.scarab.ledger.era.rules.PpupPredFailure[E] => Bytes
  ): Result[Bytes] =
    import AlonzoUtxosPredFailure.*
    f match
      case ValidationTagMismatch(isValid, description) =>
        val valid = isValid == IsPhase2Valid.Phase2Valid
        description match
          case TagMismatchDescription.PassedUnexpectedly =>
            Right(build(_.array(3).uint(0).bool(valid).array(1).uint(0)))
          case TagMismatchDescription.FailedUnexpectedly(fs) =>
            fs.traverse(describe).map { described =>
              build { w =>
                w.array(3).uint(0).bool(valid).array(2).uint(1)
                list(w, described.toList) { case (k, (text, base64)) =>
                  k.array(3).uint(1).text(text).bytes(base64); ()
                }
              }
            }
      case CollectErrors(errors) =>
        errors.traverse(collect).map { encoded =>
          build { w =>
            w.array(2).uint(1); list(w, encoded.toList)(raw)
          }
        }
      case UpdateFailure(p) => Right(sum(2)(ppup(p)))

  private def describe(d: FailureDescription): Result[(String, Bytes)] = d match
    case FailureDescription.PlutusFailure(cause, pwc) =>
      FailureCbor.described(
        PlutusFailure(cause, Bytes.empty, Some(PlutusWithContext.evalRequest(pwc)))
      )

  /** `EncCBOR (ShelleyPpupPredFailure era)` (`Shelley/Rules/Ppup.hs`, cardano-ledger f649f975): the
    * proposers' mismatch a record of key-hash sets, the voting period `0` for this epoch and `1`
    * for the next, the protocol version `[major, minor]`.
    */
  private def ppup[E <: EraTag](f: ShelleyPpupPredFailure[E])(using ProtVer): Bytes = build { w =>
    import ShelleyPpupPredFailure.*
    f match
      case NonGenesisUpdatePPUP(m) =>
        w.array(2).uint(0)
        mismatch(w, m)((k, hs) => { hashSet(k, hs.map(_.bytes)); () })
      case PPUpdateWrongEpoch(current, target, period) =>
        w.array(4).uint(1); epoch(w, current); epoch(w, target)
        w.uint(period match
          case xyz.kd5ujc.scarab.ledger.VotingPeriod.VoteForThisEpoch => 0
          case xyz.kd5ujc.scarab.ledger.VotingPeriod.VoteForNextEpoch => 1)
      case PVCannotFollowPPUP(pv) =>
        w.array(2).uint(2).array(2).uint(pv.pvMajor.value).uint(pv.pvMinor.value)
    ()
  }

  // ---- collect errors, contexts and purposes

  /** `EncCBOR (CollectError era)` (`Alonzo/Plutus/Context.hs:376-379`, cardano-ledger f649f975):
    * tags 0 to 3.
    */
  private def collect[E <: EraTag](e: CollectError[E])(
      purpose: xyz.kd5ujc.scarab.ledger.era.PlutusPurpose[AsItem, E] => Result[Bytes],
      context: xyz.kd5ujc.scarab.ledger.era.ContextError[E] => Result[Bytes]
  ): Result[Bytes] = e match
    case CollectError.NoRedeemer(p)     => purpose(p).map(sum(0))
    case CollectError.NoWitness(h)      => Right(build(_.array(2).uint(1).bytes(h)))
    case CollectError.NoCostModel(lang) => Right(build(_.array(2).uint(2).uint(lang.id)))
    case CollectError.BadTranslation(c) => context(c).map(sum(3))

  /** `EncCBOR (AlonzoContextError era)` of Alonzo (`Alonzo/Plutus/TxInfo.hs:213-231`,
    * cardano-ledger f649f975): the missing input `[1, input]`, and a time past the horizon `[7,
    * text]`, the text the node gives the clock's `PastHorizon` as the reference's. The rest have no
    * reference constructor at f649f975.
    */
  private def alonzoContext(e: AlonzoContextError[Alonzo]): Result[Bytes] =
    alonzoInContext(e).toRight(NoReferenceEncoding.AlonzoContext(e))

  private def alonzoInContext[E <: EraTag](e: AlonzoContextError[E]): Option[Bytes] = e match
    case AlonzoContextError.TranslationLogicMissingInput(in) =>
      Some(build { w =>
        w.array(2).uint(1); txIn(w, in); ()
      })
    case AlonzoContextError.TimeTranslationPastHorizon(TranslationError.PastHorizon(slot, h)) =>
      Some(build(_.array(2).uint(7).text(h.pastHorizonText(slot))))
    case AlonzoContextError.TimeTranslationPastHorizon(_) |
        AlonzoContextError.CertificateNotSupported(_) |
        AlonzoContextError.PlutusPurposeNotSupported(_) | AlonzoContextError.Undecodable(_, _) |
        AlonzoContextError.ImpossibleContextError(_) =>
      None

  /** `EncCBOR (BabbageContextError era)` (`Babbage/TxInfo.hs:275-290`, cardano-ledger f649f975):
    * tags 0, 1, 2, 4, 5, 6 and 7, Alonzo's two errors at their own tags in line, a pointer `[tag,
    * index]`.
    */
  private def babbageContext(e: BabbageContextError[Babbage])(using ProtVer): Result[Bytes] =
    e match
      case BabbageContextError.ByronTxOutInContext(s) => Right(sum(0)(source(s)))
      case BabbageContextError.AlonzoContextError(a) =>
        alonzoInContext(a).toRight(NoReferenceEncoding.BabbageContext(a))
      case BabbageContextError.RedeemerPointerPointsToNothing(p) =>
        Right(build(_.array(2).uint(2).array(2).uint(p.tag).uint(p.ix.value)))
      case BabbageContextError.InlineDatumsNotSupported(s)     => Right(sum(4)(source(s)))
      case BabbageContextError.ReferenceScriptsNotSupported(s) => Right(sum(5)(source(s)))
      case BabbageContextError.ReferenceInputsNotSupported(ins) =>
        Right(build { w =>
          w.array(2).uint(6); set(w, ins)(txIn); ()
        })

  /** `EncCBOR TxOutSource` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:98-101`,
    * cardano-ledger f649f975): `[0, input]` or `[1, index]`.
    */
  private def source(s: TxOutSource): Bytes = build { w =>
    s match
      case TxOutSource.TxOutFromInput(in)     => w.array(2).uint(0); txIn(w, in); ()
      case TxOutSource.TxOutFromOutput(index) => w.array(2).uint(1).uint(index); ()
  }

  /** `EncCBORGroup (AlonzoPlutusPurpose AsItem era)` in its list of two
    * (`Alonzo/Scripts.hs:370-397`, cardano-ledger f649f975): the purpose's tag, then the item
    * (`AsItem` 's `EncCBOR` is its item's, `:285-287`), a certificate by `cert`.
    */
  private def purpose[E <: EraTag](p: AlonzoPlutusPurpose[AsItem, E])(
      cert: xyz.kd5ujc.scarab.ledger.era.TxCert[E] => Result[Bytes]
  ): Result[Bytes] = p match
    case AlonzoPlutusPurpose.AlonzoSpending(AsItem(in)) =>
      Right(build { w =>
        w.array(2).uint(0); txIn(w, in); ()
      })
    case AlonzoPlutusPurpose.AlonzoMinting(AsItem(policy)) =>
      Right(build(_.array(2).uint(1).bytes(policy)))
    case AlonzoPlutusPurpose.AlonzoCertifying(AsItem(c)) => cert(c).map(sum(2))
    case AlonzoPlutusPurpose.AlonzoWithdrawing(AsItem(a)) =>
      Right(build { w =>
        w.array(2).uint(3); account(w, a); ()
      })

  /** A certificate a purpose names, of Alonzo or Babbage (`TxCert era ~ ShelleyTxCert era`): a
    * delegation certificate by `encodeShelleyDelegCert` (`Shelley/TxCert.hs:428-435`,
    * cardano-ledger f649f975), the registration `[0, credential]`, the unregistration `[1,
    * credential]`, the delegation `[2, credential, pool]`. Purpose selection
    * (`getScriptWitnessShelleyTxCert`, `Shelley/TxCert.hs:577-586`) produces a certifying purpose
    * only for a script-credential unregistration or delegation; `certOf` encodes any
    * `ShelleyDelegCert` constructor if a purpose is constructed manually, matching `EncCBOR
    * (ShelleyTxCert era)`, and refuses pool, genesis-delegation and MIR certificates
    * ([[NoReferenceEncoding.Certificate]]).
    */
  private def certOf[C](rep: C => ShelleyTxCertRep)(c: C): Result[Bytes] = rep(c) match
    case ShelleyTxCertRep.ShelleyTxCertDelegCert(d) =>
      Right(build { w =>
        d match
          case ShelleyDelegCert.ShelleyRegCert(c)   => w.array(2).uint(0); credential(w, c)
          case ShelleyDelegCert.ShelleyUnRegCert(c) => w.array(2).uint(1); credential(w, c)
          case ShelleyDelegCert.ShelleyDelegCert(c, pool) =>
            w.array(3).uint(2); credential(w, c); w.bytes(pool.bytes)
        ()
      })
    case other @ (ShelleyTxCertRep.ShelleyTxCertPool(_) |
        ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(_) | ShelleyTxCertRep.ShelleyTxCertMir(_)) =>
      Left(NoReferenceEncoding.Certificate(other))
