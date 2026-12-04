// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Certificate, DecoderVersion, Pot}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  Coin,
  Credential,
  DeltaCoin,
  EpochNo,
  EraTag,
  Genesis,
  GenesisDelegate,
  KeyHash,
  KeyRole,
  PoolMetadata,
  PoolParamsBlsKey,
  StakePool,
  StakePoolParams,
  Sorted,
  Staking,
  VRFVerKeyHash
}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The reader and the classes of a certificate of Shelley's form ([[ShelleyTxCertRep]]), written
  * once for the eras whose certificate is an opaque type over it, as the reference writes
  * `DecCBOR (ShelleyTxCert era)` and `instance EraTxCert` once over `ShelleyTxCert era`
  * (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:121-194, 469-488`, cardano-ledger
  * f649f975). Allegra's and Mary's certificates use it.
  */
object ShelleyTxCerts:
  /** The certificate of a flat one that the flat certificate reader read at an era of Shelley's
    * certificates, at that era's decoder `version` (`DecCBOR (ShelleyTxCert era)`,
    * `Shelley/TxCert.hs:469-488`, cardano-ledger f649f975). The flat certificate holds every era's,
    * so one Conway brought is refused, which that reader, reading tags 0 to 6 alone, never gives:
    * the case keeps the conversion total until the flat type goes (stage 6a). A pool registration's
    * parameters are the state's, in `layout`; its metadata's hash is read with it. The key hashes
    * and the epoch were read at their widths, so the vocabulary refuses none of them.
    */
  private[era] def fromFlat(
      c: Certificate,
      version: DecoderVersion,
      layout: StateLayout
  ): Either[EraTxError, ShelleyTxCertRep] =
    import ShelleyTxCertRep.*
    c match
      case Certificate.Register(cred, None) =>
        credential[Staking](cred).map(c =>
          ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyRegCert(c))
        )
      case Certificate.Unregister(cred, None) =>
        credential[Staking](cred).map(c =>
          ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyUnRegCert(c))
        )
      case Certificate.Delegate(cred, Some(pool), None, None) =>
        (credential[Staking](cred), keyHash[StakePool](pool)).mapN((c, p) =>
          ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyDelegCert(c, p))
        )
      case Certificate.RegisterPool(params) =>
        for
          metadata <- params.metadata
            .traverse(PoolMetadata.read(_, version, layout))
            .leftMap(EraTxError.Decode(_))
          p <- Convert
            .stakePoolParams(params, PoolParamsBlsKey.certified(layout), metadata)
            .leftMap(EraTxError.Vocab(_))
        yield ShelleyTxCertPool(PoolCert.RegPool(p))
      case Certificate.RetirePool(pool, epoch) =>
        (keyHash[StakePool](pool), EpochNo.fromBigInt(epoch).leftMap(EraTxError.Vocab(_)))
          .mapN((p, e) => ShelleyTxCertPool(PoolCert.RetirePool(p, e)))
      case Certificate.GenesisDelegate(genesis, delegate, vrf) =>
        (
          keyHash[Genesis](genesis),
          keyHash[GenesisDelegate](delegate),
          VRFVerKeyHash.fromBytes(vrf).leftMap(EraTxError.Vocab(_))
        ).mapN((g, d, v) => ShelleyTxCertGenesisDeleg(GenesisDelegCert(g, d, v)))
      case Certificate.MoveRewards(pot, transfer) =>
        val mirPot = pot match
          case Pot.Reserves => MIRPot.ReservesMIR
          case Pot.Treasury => MIRPot.TreasuryMIR
        transfer
          .bitraverse(
            coin => Right(MIRTarget.SendToOppositePotMIR(Coin(coin))),
            rewards =>
              rewards.toVector
                .traverse((cred, delta) => credential[Staking](cred).map(_ -> DeltaCoin(delta)))
                .map(rs => MIRTarget.StakeAddressesMIR(Sorted.map(rs)))
          )
          .map(target => ShelleyTxCertMir(MIRCert(mirPot, target.merge)))
      case Certificate.Register(_, Some(_)) | Certificate.Unregister(_, Some(_)) |
          Certificate.Delegate(_, _, _, _) | Certificate.RegisterDRep(_, _, _) |
          Certificate.UnregisterDRep(_, _) | Certificate.UpdateDRep(_, _) |
          Certificate.CommitteeAuthorize(_, _) | Certificate.CommitteeResign(_, _) =>
        Left(EraTxError.NotInEra(EraField.ConwayCertificate))

  // A credential of role `R`: the decoder read its hash as 28 bytes, so it is one.
  private def credential[R <: KeyRole](
      c: xyz.kd5ujc.scarab.ledger.Credential
  ): Either[EraTxError, Credential[R]] =
    Convert.credential[R](c).leftMap(EraTxError.Vocab(_))

  private def keyHash[R <: KeyRole](b: Bytes): Either[EraTxError, KeyHash[R]] =
    KeyHash.fromBytes[R](b).leftMap(EraTxError.Vocab(_))

  /** `EraTxCert era` and `ShelleyEraTxCert era` of an era whose certificate is Shelley's
    * (`Shelley/TxCert.hs:121-194`, cardano-ledger f649f975): Shelley's witnesses, deposits and
    * refunds, and the genesis-delegation and instantaneous-reward certificates of the eras up to
    * Babbage. Only the file that defines the era's opaque certificate can give the evidence `rep`.
    */
  final class Instance[E <: EraTag](using
      rep: TxCert[E] =:= ShelleyTxCertRep,
      pp: EraPParams[E]
  ) extends ShelleyEraTxCertToBabbage[E]:
    import ShelleyTxCertRep.*
    private def of(c: ShelleyTxCertRep): TxCert[E] = rep.flip(c)

    // The certificate of each kind, so that each reader matches every case of its kind.
    private def deleg(cert: TxCert[E]): Option[ShelleyDelegCert] = rep(cert) match
      case ShelleyTxCertDelegCert(c)                                                 => Some(c)
      case ShelleyTxCertPool(_) | ShelleyTxCertGenesisDeleg(_) | ShelleyTxCertMir(_) => None

    private def poolCert(cert: TxCert[E]): Option[PoolCert] = rep(cert) match
      case ShelleyTxCertPool(c)                                                           => Some(c)
      case ShelleyTxCertDelegCert(_) | ShelleyTxCertGenesisDeleg(_) | ShelleyTxCertMir(_) => None

    override def getVKeyWitnessTxCert(cert: TxCert[E]): Option[Bytes] =
      getVKeyWitnessShelleyTxCert(rep(cert))
    override def getScriptWitnessTxCert(cert: TxCert[E]): Option[Bytes] =
      getScriptWitnessShelleyTxCert(rep(cert))

    override def mkRegPoolTxCert(params: StakePoolParams): TxCert[E] =
      of(ShelleyTxCertPool(PoolCert.RegPool(params)))
    override def getRegPoolTxCert(cert: TxCert[E]): Option[StakePoolParams] =
      poolCert(cert).flatMap {
        case PoolCert.RegPool(params)  => Some(params)
        case PoolCert.RetirePool(_, _) => None
      }
    override def mkRetirePoolTxCert(pool: KeyHash[StakePool], epoch: EpochNo): TxCert[E] =
      of(ShelleyTxCertPool(PoolCert.RetirePool(pool, epoch)))
    override def getRetirePoolTxCert(cert: TxCert[E]): Option[(KeyHash[StakePool], EpochNo)] =
      poolCert(cert).flatMap {
        case PoolCert.RetirePool(p, epoch) => Some((p, epoch))
        case PoolCert.RegPool(_)           => None
      }

    // `lookupRegStakeTxCert` and `lookupUnRegStakeTxCert`, `Shelley/TxCert.hs:142-147`,
    // cardano-ledger f649f975: the registration and unregistration without a deposit
    override def lookupRegStakeTxCert(cert: TxCert[E]): Option[Credential[Staking]] =
      getRegTxCert(cert)
    override def lookupUnRegStakeTxCert(cert: TxCert[E]): Option[Credential[Staking]] =
      getUnRegTxCert(cert)

    // `getTotalDepositsTxCerts` and `getTotalRefundsTxCerts`, `Shelley/TxCert.hs:149-151`,
    // cardano-ledger f649f975
    override def getTotalDepositsTxCerts(
        pp: PParams[E],
        isPoolRegistered: KeyHash[StakePool] => Boolean,
        certs: Iterable[TxCert[E]]
    ): Coin = shelleyTotalDepositsTxCerts(pp, isPoolRegistered, certs)
    override def getTotalRefundsTxCerts(
        pp: PParams[E],
        lookupStakingDeposit: Credential[Staking] => Option[Coin],
        certs: Iterable[TxCert[E]]
    ): Coin = shelleyTotalRefundsTxCerts(pp, lookupStakingDeposit, certs)

    override def mkRegTxCert(credential: Credential[Staking]): TxCert[E] =
      of(ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyRegCert(credential)))
    override def getRegTxCert(cert: TxCert[E]): Option[Credential[Staking]] =
      deleg(cert).flatMap {
        case ShelleyDelegCert.ShelleyRegCert(c) => Some(c)
        case ShelleyDelegCert.ShelleyUnRegCert(_) | ShelleyDelegCert.ShelleyDelegCert(_, _) => None
      }
    override def mkUnRegTxCert(credential: Credential[Staking]): TxCert[E] =
      of(ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyUnRegCert(credential)))
    override def getUnRegTxCert(cert: TxCert[E]): Option[Credential[Staking]] =
      deleg(cert).flatMap {
        case ShelleyDelegCert.ShelleyUnRegCert(c)                                         => Some(c)
        case ShelleyDelegCert.ShelleyRegCert(_) | ShelleyDelegCert.ShelleyDelegCert(_, _) => None
      }
    override def mkDelegStakeTxCert(
        credential: Credential[Staking],
        pool: KeyHash[StakePool]
    ): TxCert[E] =
      of(ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyDelegCert(credential, pool)))
    override def getDelegStakeTxCert(
        cert: TxCert[E]
    ): Option[(Credential[Staking], KeyHash[StakePool])] =
      deleg(cert).flatMap {
        case ShelleyDelegCert.ShelleyDelegCert(c, p) => Some((c, p))
        case ShelleyDelegCert.ShelleyRegCert(_) | ShelleyDelegCert.ShelleyUnRegCert(_) => None
      }

    // `mkGenesisDelegTxCert` to `getMirTxCert`, `Shelley/TxCert.hs:186-194`, cardano-ledger
    // f649f975
    override def mkGenesisDelegTxCert(cert: GenesisDelegCert): TxCert[E] =
      of(ShelleyTxCertGenesisDeleg(cert))
    override def getGenesisDelegTxCert(cert: TxCert[E]): Option[GenesisDelegCert] =
      rep(cert) match
        case ShelleyTxCertGenesisDeleg(c)                                           => Some(c)
        case ShelleyTxCertDelegCert(_) | ShelleyTxCertPool(_) | ShelleyTxCertMir(_) => None
    override def mkMirTxCert(cert: MIRCert): TxCert[E] = of(ShelleyTxCertMir(cert))
    override def getMirTxCert(cert: TxCert[E]): Option[MIRCert] = rep(cert) match
      case ShelleyTxCertMir(c) => Some(c)
      case ShelleyTxCertDelegCert(_) | ShelleyTxCertPool(_) | ShelleyTxCertGenesisDeleg(_) => None
