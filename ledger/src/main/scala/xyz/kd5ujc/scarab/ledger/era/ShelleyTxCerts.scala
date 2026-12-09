// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.collection.immutable.TreeMap
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Unique}
import xyz.kd5ujc.scarab.ledger.{
  ByteStrings,
  CborRead,
  Credential as FlatCredential,
  DecodeField,
  DecoderVersion,
  LedgerDecodeError,
  PoolParams,
  PoolRelays,
  RewardAccount
}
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
  * f649f975).
  */
object ShelleyTxCerts:
  private[ledger] enum Parsed:
    case Reg(credential: FlatCredential)
    case Unreg(credential: FlatCredential)
    case Deleg(credential: FlatCredential, pool: Bytes)
    case RegPool(params: PoolParams)
    case RetirePool(pool: Bytes, epoch: BigInt)
    case GenesisDelegate(genesisKey: Bytes, delegate: Bytes, vrf: Bytes)
    case MoveRewards(pot: MIRPot, transfer: Either[BigInt, Map[FlatCredential, BigInt]])

  private val shelleyArities: Map[Int, Int] =
    Map(0 -> 2, 1 -> 2, 2 -> 3, 3 -> 10, 4 -> 3, 5 -> 4, 6 -> 2)

  /** Shared pool registration parameter reader for transaction certificates (tags 3). */
  private[ledger] def readPoolParams(
      xs: Vector[Node],
      version: DecoderVersion
  )(using ByteStrings): Either[LedgerDecodeError, PoolParams] =
    xs match
      case Vector(
            operatorNode,
            vrfNode,
            pledgeNode,
            costNode,
            marginNode,
            accountNode,
            ownersNode,
            relaysNode,
            metadataNode
          ) =>
        for
          operator <- CborRead.bytesN(operatorNode, 28, DecodeField.PoolOperator)
          vrf <- CborRead.bytesN(vrfNode, 32, DecodeField.PoolVrf)
          pledge <- CborRead.uint(pledgeNode, DecodeField.PoolPledge)
          cost <- CborRead.uint(costNode, DecodeField.PoolCost)
          margin <- CborRead.rational(
            marginNode,
            DecodeField.PoolMargin,
            CborRead.Bound.Unit,
            version
          )
          account <- CborRead
            .bytes(accountNode, DecodeField.PoolRewardAccount)
            .flatMap(RewardAccount.decode)
          owners <- CborRead.set(ownersNode, DecodeField.PoolOwners, version)(
            CborRead.bytesN(_, 28, DecodeField.PoolOwner)
          )
          _ <- PoolRelays.fromBody(relaysNode, version).leftMap(LedgerDecodeError.PoolRelay(_))
          metadata <-
            if CborRead.isNull(metadataNode.value) then Right(None)
            else
              PoolParams
                .decodeMetadata(metadataNode.original, version)
                .map(_ => Some(metadataNode.original))
        yield PoolParams(
          operator,
          vrf,
          pledge,
          cost,
          margin,
          account,
          scala.collection.immutable.SortedSet.from(owners),
          if relaysNode.original == Bytes(Vector(0x80.toByte)) then Bytes.empty
          else relaysNode.original,
          metadata
        )
      case other =>
        Left(LedgerDecodeError.ArrayLength(DecodeField.Certificate, 9, other.size))

  private def moveRewards(
      n: Node,
      version: DecoderVersion
  )(using ByteStrings): Either[LedgerDecodeError, Parsed] =
    CborRead.arrayN(n, 2, DecodeField.MoveInstantaneousRewards).flatMap {
      case Vector(potNode, transferNode) =>
        for
          pot <- CborRead.uint(potNode, DecodeField.MIRPot).flatMap {
            case p if p == 0 => Right(MIRPot.ReservesMIR)
            case p if p == 1 => Right(MIRPot.TreasuryMIR)
            case p           => Left(LedgerDecodeError.UnknownTag(DecodeField.MIRPot, p))
          }
          transfer <- CborRead.mapOrElse(transferNode) {
            CborRead
              .map(transferNode, DecodeField.MIRMap)
              .flatMap(_.traverse { case (k, v) =>
                (
                  FlatCredential.decode(k, DecodeField.MIRCredential),
                  CborRead.integer(v, DecodeField.MIRAmount)
                ).tupled
              })
              .flatMap(kvs =>
                Either.cond(
                  !version.atLeast(9) || !Unique.repeats(kvs.map(_._1)),
                  Right(TreeMap.from(kvs)),
                  LedgerDecodeError.DuplicateKey(DecodeField.MIRMap)
                )
              )
          }(CborRead.uint(transferNode, DecodeField.MIRTransfer).map(Left(_)))
        yield Parsed.MoveRewards(pot, transfer)
      case other =>
        Left(LedgerDecodeError.ArrayLength(DecodeField.MoveInstantaneousRewards, 2, other.size))
    }

  /** First-pass CBOR read of a Shelley..Babbage certificate (`DecCBOR (ShelleyTxCert era)`). */
  private[ledger] def read(n: Node, version: DecoderVersion): Either[LedgerDecodeError, Parsed] =
    given ByteStrings = ByteStrings.of(version)
    def cred(node: Node) = FlatCredential.decode(node, DecodeField.CertificateCredential)
    def pool(node: Node) = CborRead.bytesN(node, 28, DecodeField.PoolId)
    CborRead.array(n, DecodeField.Certificate).flatMap { xs =>
      for
        tag <- xs.headOption
          .toRight(LedgerDecodeError.Empty(DecodeField.Certificate))
          .flatMap(CborRead.uint(_, DecodeField.CertificateTag))
        small <- CborRead
          .small(tag)
          .filter(t => shelleyArities.get(t).contains(xs.size))
          .toRight(LedgerDecodeError.TaggedArity(DecodeField.Certificate, tag, xs.size))
        cert <- (small, xs) match
          case (0, Vector(_, c))    => cred(c).map(Parsed.Reg(_))
          case (1, Vector(_, c))    => cred(c).map(Parsed.Unreg(_))
          case (2, Vector(_, c, p)) => (cred(c), pool(p)).mapN(Parsed.Deleg(_, _))
          case (3, _ +: params)     => readPoolParams(params, version).map(Parsed.RegPool(_))
          case (4, Vector(_, p, e)) =>
            (pool(p), CborRead.uint(e, DecodeField.RetirementEpoch)).mapN(Parsed.RetirePool(_, _))
          case (5, Vector(_, g, d, v)) =>
            (
              CborRead.bytesN(g, 28, DecodeField.GenesisKey),
              CborRead.bytesN(d, 28, DecodeField.GenesisDelegate),
              CborRead.bytesN(v, 32, DecodeField.GenesisVrf)
            ).mapN(Parsed.GenesisDelegate(_, _, _))
          case (6, Vector(_, mir)) => moveRewards(mir, version)
          case (0 | 1 | 2 | 3 | 4 | 5 | 6, _) =>
            Left(LedgerDecodeError.TaggedArity(DecodeField.Certificate, tag, xs.size))
          case (t, _) => Left(LedgerDecodeError.UnknownTag(DecodeField.Certificate, t))
      yield cert
    }

  /** Second-pass projection of a parsed certificate into `ShelleyTxCertRep` in `layout`. */
  private[era] def build(
      c: Parsed,
      version: DecoderVersion,
      layout: StateLayout
  ): Either[EraTxError, ShelleyTxCertRep] =
    import ShelleyTxCertRep.*
    c match
      case Parsed.Reg(cred) =>
        credential[Staking](cred).map(c =>
          ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyRegCert(c))
        )
      case Parsed.Unreg(cred) =>
        credential[Staking](cred).map(c =>
          ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyUnRegCert(c))
        )
      case Parsed.Deleg(cred, pool) =>
        (credential[Staking](cred), keyHash[StakePool](pool)).mapN((c, p) =>
          ShelleyTxCertDelegCert(ShelleyDelegCert.ShelleyDelegCert(c, p))
        )
      case Parsed.RegPool(params) =>
        for
          metadata <- params.metadata
            .traverse(PoolMetadata.read(_, version, layout))
            .leftMap(EraTxError.Decode(_))
          p <- Convert
            .stakePoolParams(params, PoolParamsBlsKey.certified(layout), metadata)
            .leftMap(EraTxError.Vocab(_))
        yield ShelleyTxCertPool(PoolCert.RegPool(p))
      case Parsed.RetirePool(pool, epoch) =>
        (keyHash[StakePool](pool), EpochNo.fromBigInt(epoch).leftMap(EraTxError.Vocab(_)))
          .mapN((p, e) => ShelleyTxCertPool(PoolCert.RetirePool(p, e)))
      case Parsed.GenesisDelegate(genesis, delegate, vrf) =>
        (
          keyHash[Genesis](genesis),
          keyHash[GenesisDelegate](delegate),
          VRFVerKeyHash.fromBytes(vrf).leftMap(EraTxError.Vocab(_))
        ).mapN((g, d, v) => ShelleyTxCertGenesisDeleg(GenesisDelegCert(g, d, v)))
      case Parsed.MoveRewards(mirPot, transfer) =>
        transfer
          .bitraverse(
            coin => Right(MIRTarget.SendToOppositePotMIR(Coin(coin))),
            rewards =>
              rewards.toVector
                .traverse((cred, delta) => credential[Staking](cred).map(_ -> DeltaCoin(delta)))
                .map(rs => MIRTarget.StakeAddressesMIR(Sorted.map(rs)))
          )
          .map(target => ShelleyTxCertMir(MIRCert(mirPot, target.merge)))

  /** Direct CBOR decode of a Shelley..Babbage certificate at `version` in `layout`. */
  private[ledger] def decode(
      n: Node,
      version: DecoderVersion,
      layout: StateLayout
  ): Either[EraTxError, ShelleyTxCertRep] =
    read(n, version).leftMap(EraTxError.Decode(_)).flatMap(build(_, version, layout))

  // A credential of role `R`: the decoder read its hash as 28 bytes, so it is one.
  private def credential[R <: KeyRole](
      c: FlatCredential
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
