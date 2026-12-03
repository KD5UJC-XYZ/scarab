// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Certificate, DecoderVersion, Pot}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.era.{
  EraField,
  EraTxError,
  GenesisDelegCert,
  IsShelleyTxCert,
  MIRCert,
  MIRPot,
  MIRTarget,
  PParams,
  PoolCert,
  ShelleyDelegCert,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCertRep
}
import xyz.kd5ujc.scarab.ledger.state.{
  Shelley,
  Coin,
  Credential,
  DeltaCoin,
  EpochNo,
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
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Shelley certificate: `ShelleyTxCert ShelleyEra` (`type TxCert ShelleyEra = ShelleyTxCert
  * ShelleyEra`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:122`), the representation the reference
  * shares up to Babbage ([[ShelleyTxCertRep]]), a type of its own. Made only by Shelley's body
  * decoder ([[ShelleyTxBody.decode]], through [[fromFlat]]) and the builders of its classes.
  */
opaque type ShelleyTxCert = ShelleyTxCertRep

object ShelleyTxCert:
  given CanEqual[ShelleyTxCert, ShelleyTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Shelley)

  extension (c: ShelleyTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert ShelleyEra ~ ShelleyTxCert ShelleyEra` (`Shelley/TxCert.hs:122`, cardano-ledger
    * f649f975), which DELPL asks for (`Shelley/Rules/Delpl.hs:184`): the representation, read only,
    * of the equality the compiler proves here alone, where the opaque type is its representation.
    */
  val isShelleyTxCert: IsShelleyTxCert[Shelley] = IsShelleyTxCert.of[Shelley]

  /** The Shelley certificate of a flat one that the flat certificate reader read at Shelley
    * (`DecCBOR (ShelleyTxCert era)`,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:469-488`, cardano-ledger f649f975).
    * The flat certificate holds every era's, so one Conway brought is refused, which that reader,
    * reading tags 0 to 6 alone, never gives: the case keeps the conversion total until the flat
    * type goes (stage 6a). A pool registration's parameters are the state's, in `layout`, as
    * Conway's are ([[xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert]]); its metadata's hash is
    * read with it. The key hashes and the epoch were read at their widths, so the vocabulary
    * refuses none of them.
    */
  private[shelley] def fromFlat(
      c: Certificate,
      layout: StateLayout
  ): Either[EraTxError, ShelleyTxCert] =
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

  // The certificate of each kind, so that each reader matches every case of its kind.
  private def deleg(cert: ShelleyTxCert): Option[ShelleyDelegCert] = cert match
    case ShelleyTxCertRep.ShelleyTxCertDelegCert(c) => Some(c)
    case ShelleyTxCertRep.ShelleyTxCertPool(_) | ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(_) |
        ShelleyTxCertRep.ShelleyTxCertMir(_) =>
      None

  private def poolCert(cert: ShelleyTxCert): Option[PoolCert] = cert match
    case ShelleyTxCertRep.ShelleyTxCertPool(c) => Some(c)
    case ShelleyTxCertRep.ShelleyTxCertDelegCert(_) |
        ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(_) | ShelleyTxCertRep.ShelleyTxCertMir(_) =>
      None

  /** `EraTxCert ShelleyEra` and `ShelleyEraTxCert ShelleyEra` (`Shelley/TxCert.hs:121-194`,
    * cardano-ledger f649f975): Shelley's witnesses, deposits and refunds over Shelley's
    * certificates, and the genesis-delegation and instantaneous-reward ones of the eras up to
    * Babbage.
    */
  val instance: ShelleyEraTxCertToBabbage[Shelley] = new ShelleyEraTxCertToBabbage[Shelley]:
    override def getVKeyWitnessTxCert(cert: ShelleyTxCert): Option[Bytes] =
      ShelleyTxCertRep.getVKeyWitnessShelleyTxCert(cert)
    override def getScriptWitnessTxCert(cert: ShelleyTxCert): Option[Bytes] =
      ShelleyTxCertRep.getScriptWitnessShelleyTxCert(cert)

    override def mkRegPoolTxCert(params: StakePoolParams): ShelleyTxCert =
      ShelleyTxCertRep.ShelleyTxCertPool(PoolCert.RegPool(params))
    override def getRegPoolTxCert(cert: ShelleyTxCert): Option[StakePoolParams] =
      poolCert(cert).flatMap {
        case PoolCert.RegPool(params)  => Some(params)
        case PoolCert.RetirePool(_, _) => None
      }
    override def mkRetirePoolTxCert(pool: KeyHash[StakePool], epoch: EpochNo): ShelleyTxCert =
      ShelleyTxCertRep.ShelleyTxCertPool(PoolCert.RetirePool(pool, epoch))
    override def getRetirePoolTxCert(cert: ShelleyTxCert): Option[(KeyHash[StakePool], EpochNo)] =
      poolCert(cert).flatMap {
        case PoolCert.RetirePool(p, epoch) => Some((p, epoch))
        case PoolCert.RegPool(_)           => None
      }

    // `lookupRegStakeTxCert` and `lookupUnRegStakeTxCert`, `Shelley/TxCert.hs:142-147`,
    // cardano-ledger f649f975: the registration and unregistration without a deposit
    override def lookupRegStakeTxCert(cert: ShelleyTxCert): Option[Credential[Staking]] =
      getRegTxCert(cert)
    override def lookupUnRegStakeTxCert(cert: ShelleyTxCert): Option[Credential[Staking]] =
      getUnRegTxCert(cert)

    // `getTotalDepositsTxCerts` and `getTotalRefundsTxCerts`, `Shelley/TxCert.hs:149-151`,
    // cardano-ledger f649f975
    override def getTotalDepositsTxCerts(
        pp: PParams[Shelley],
        isPoolRegistered: KeyHash[StakePool] => Boolean,
        certs: Iterable[ShelleyTxCert]
    ): Coin = shelleyTotalDepositsTxCerts(pp, isPoolRegistered, certs)
    override def getTotalRefundsTxCerts(
        pp: PParams[Shelley],
        lookupStakingDeposit: Credential[Staking] => Option[Coin],
        certs: Iterable[ShelleyTxCert]
    ): Coin = shelleyTotalRefundsTxCerts(pp, lookupStakingDeposit, certs)

    override def mkRegTxCert(credential: Credential[Staking]): ShelleyTxCert =
      ShelleyTxCertRep.ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyRegCert(credential))
    override def getRegTxCert(cert: ShelleyTxCert): Option[Credential[Staking]] =
      deleg(cert).flatMap {
        case ShelleyDelegCert.ShelleyRegCert(c) => Some(c)
        case ShelleyDelegCert.ShelleyUnRegCert(_) | ShelleyDelegCert.ShelleyDelegCert(_, _) => None
      }
    override def mkUnRegTxCert(credential: Credential[Staking]): ShelleyTxCert =
      ShelleyTxCertRep.ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyUnRegCert(credential))
    override def getUnRegTxCert(cert: ShelleyTxCert): Option[Credential[Staking]] =
      deleg(cert).flatMap {
        case ShelleyDelegCert.ShelleyUnRegCert(c)                                         => Some(c)
        case ShelleyDelegCert.ShelleyRegCert(_) | ShelleyDelegCert.ShelleyDelegCert(_, _) => None
      }
    override def mkDelegStakeTxCert(
        credential: Credential[Staking],
        pool: KeyHash[StakePool]
    ): ShelleyTxCert =
      ShelleyTxCertRep.ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyDelegCert(credential, pool))
    override def getDelegStakeTxCert(
        cert: ShelleyTxCert
    ): Option[(Credential[Staking], KeyHash[StakePool])] =
      deleg(cert).flatMap {
        case ShelleyDelegCert.ShelleyDelegCert(c, p) => Some((c, p))
        case ShelleyDelegCert.ShelleyRegCert(_) | ShelleyDelegCert.ShelleyUnRegCert(_) => None
      }

    // `mkGenesisDelegTxCert` to `getMirTxCert`, `Shelley/TxCert.hs:186-194`, cardano-ledger
    // f649f975
    override def mkGenesisDelegTxCert(cert: GenesisDelegCert): ShelleyTxCert =
      ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(cert)
    override def getGenesisDelegTxCert(cert: ShelleyTxCert): Option[GenesisDelegCert] =
      cert match
        case ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(c) => Some(c)
        case ShelleyTxCertRep.ShelleyTxCertDelegCert(_) | ShelleyTxCertRep.ShelleyTxCertPool(_) |
            ShelleyTxCertRep.ShelleyTxCertMir(_) =>
          None
    override def mkMirTxCert(cert: MIRCert): ShelleyTxCert = ShelleyTxCertRep.ShelleyTxCertMir(cert)
    override def getMirTxCert(cert: ShelleyTxCert): Option[MIRCert] = cert match
      case ShelleyTxCertRep.ShelleyTxCertMir(c) => Some(c)
      case ShelleyTxCertRep.ShelleyTxCertDelegCert(_) | ShelleyTxCertRep.ShelleyTxCertPool(_) |
          ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(_) =>
        None
