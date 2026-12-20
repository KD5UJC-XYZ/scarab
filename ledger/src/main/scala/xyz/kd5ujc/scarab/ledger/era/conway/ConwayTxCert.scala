// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{
  Anchor,
  ByteStrings,
  CborRead,
  Credential as FlatCredential,
  DRep,
  DecodeField,
  DecoderVersion,
  IdentityOrder,
  LedgerDecodeError,
  PoolIdentity,
  PoolParams
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayDelegCert,
  ConwayEraTxCert,
  ShelleyEraTxCert,
  ShelleyTxCerts,
  ConwayGovCert,
  Delegatee,
  EraTxError,
  PParams,
  PoolCert
}
import xyz.kd5ujc.scarab.ledger.state.{
  ColdCommittee,
  Coin,
  Conway,
  Credential,
  DRepRole,
  EpochNo,
  HotCommittee,
  KeyHash,
  KeyRole,
  PoolMetadata,
  PoolParamsBlsKey,
  StakePool,
  StakePoolParams,
  Staking
}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Conway certificate (`data ConwayTxCert era`, cardano-ledger f649f975
  * `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:643-647`): a staking, a pool or a
  * governance certificate. Genesis delegation and moving instantaneous rewards are not Conway
  * certificates (`ConwayTxCertUpgradeError`, `Conway/TxCert.hs:100-102`).
  */
enum ConwayTxCert:
  case ConwayTxCertDeleg(cert: ConwayDelegCert)
  case ConwayTxCertPool(cert: PoolCert)
  case ConwayTxCertGov(cert: ConwayGovCert)

object ConwayTxCert:
  given CanEqual[ConwayTxCert, ConwayTxCert] = CanEqual.derived

  /** First-pass CBOR read of a Conway certificate (`ConwayTxCert`). */
  private[ledger] enum Parsed:
    case Reg(credential: FlatCredential, deposit: Option[BigInt])
    case Unreg(credential: FlatCredential, refund: Option[BigInt])
    case Deleg(
        credential: FlatCredential,
        pool: Option[Bytes],
        drep: Option[DRep],
        deposit: Option[BigInt]
    )
    case RegPool(params: PoolParams)
    case RetirePool(pool: Bytes, epoch: BigInt)
    case RegDRep(credential: FlatCredential, deposit: BigInt, anchor: Option[Anchor])
    case UnregDRep(credential: FlatCredential, refund: BigInt)
    case UpdateDRep(credential: FlatCredential, anchor: Option[Anchor])
    case CommitteeAuthorize(cold: FlatCredential, hot: FlatCredential)
    case CommitteeResign(cold: FlatCredential, anchor: Option[Anchor])

  private[ledger] object Parsed:
    def identity(p: Parsed): Either[PoolIdentity, Parsed] = p match
      case RegPool(params) => Left(PoolParams.identity(params))
      case p @ (_: Reg | _: Unreg | _: Deleg | _: RetirePool | _: RegDRep | _: UnregDRep |
          _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign) =>
        Right(p)

    private def rank(p: Parsed): Int = p match
      case _: Reg                => 0
      case _: Unreg              => 1
      case _: Deleg              => 2
      case _: RegPool            => 3
      case _: RetirePool         => 4
      case _: RegDRep            => 5
      case _: UnregDRep          => 6
      case _: UpdateDRep         => 7
      case _: CommitteeAuthorize => 8
      case _: CommitteeResign    => 9

    given Ordering[Parsed] = (a, b) =>
      def by[A](x: A, y: A)(using o: Ordering[A]): Int = o.compare(x, y)
      import IdentityOrder.given
      val cmp = Integer.compare(rank(a), rank(b))
      if cmp != 0 then cmp
      else
        a match
          case Reg(c, d) =>
            b match
              case Reg(e, f) => by((c, d), (e, f))
              case _: Unreg | _: Deleg | _: RegPool | _: RetirePool | _: RegDRep | _: UnregDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case Unreg(c, d) =>
            b match
              case Unreg(e, f) => by((c, d), (e, f))
              case _: Reg | _: Deleg | _: RegPool | _: RetirePool | _: RegDRep | _: UnregDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case Deleg(c, p, d, x) =>
            b match
              case Deleg(e, q, f, y) => by((c, p, d, x), (e, q, f, y))
              case _: Reg | _: Unreg | _: RegPool | _: RetirePool | _: RegDRep | _: UnregDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case RegPool(p) =>
            b match
              case RegPool(q) => by(p, q)
              case _: Reg | _: Unreg | _: Deleg | _: RetirePool | _: RegDRep | _: UnregDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case RetirePool(p, e) =>
            b match
              case RetirePool(q, f) => by((p, e), (q, f))
              case _: Reg | _: Unreg | _: Deleg | _: RegPool | _: RegDRep | _: UnregDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case RegDRep(c, d, x) =>
            b match
              case RegDRep(e, f, y) => by((c, d, x), (e, f, y))
              case _: Reg | _: Unreg | _: Deleg | _: RegPool | _: RetirePool | _: UnregDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case UnregDRep(c, d) =>
            b match
              case UnregDRep(e, f) => by((c, d), (e, f))
              case _: Reg | _: Unreg | _: Deleg | _: RegPool | _: RetirePool | _: RegDRep |
                  _: UpdateDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case UpdateDRep(c, x) =>
            b match
              case UpdateDRep(e, y) => by((c, x), (e, y))
              case _: Reg | _: Unreg | _: Deleg | _: RegPool | _: RetirePool | _: RegDRep |
                  _: UnregDRep | _: CommitteeAuthorize | _: CommitteeResign =>
                cmp
          case CommitteeAuthorize(c, h) =>
            b match
              case CommitteeAuthorize(e, k) => by((c, h), (e, k))
              case _: Reg | _: Unreg | _: Deleg | _: RegPool | _: RetirePool | _: RegDRep |
                  _: UnregDRep | _: UpdateDRep | _: CommitteeResign =>
                cmp
          case CommitteeResign(c, x) =>
            b match
              case CommitteeResign(e, y) => by((c, x), (e, y))
              case _: Reg | _: Unreg | _: Deleg | _: RegPool | _: RetirePool | _: RegDRep |
                  _: UnregDRep | _: UpdateDRep | _: CommitteeAuthorize =>
                cmp

    given identityOrder: Ordering[Either[PoolIdentity, Parsed]] =
      IdentityOrder.either(using IdentityOrder.poolIdentity, summon[Ordering[Parsed]])

  private val conwayArities: Map[Int, Int] = Map(
    0 -> 2,
    1 -> 2,
    2 -> 3,
    3 -> 10,
    4 -> 3,
    7 -> 3,
    8 -> 3,
    9 -> 3,
    10 -> 4,
    11 -> 4,
    12 -> 4,
    13 -> 5,
    14 -> 3,
    15 -> 3,
    16 -> 4,
    17 -> 3,
    18 -> 3
  )

  /** Phase-1 CBOR reader for `ConwayTxCert` (`DecCBOR (ConwayTxCert era)`,
    * `Conway/TxCert.hs:672-719`, cardano-ledger f649f975).
    */
  private[ledger] def read(
      n: Node,
      version: DecoderVersion = DecoderVersion.of(Era.Conway),
      layout: StateLayout = StateLayout.Node11_1
  ): Either[LedgerDecodeError, Parsed] =
    given ByteStrings = ByteStrings.forLayout(version, layout)
    def cred(node: Node) = FlatCredential.decode(node, DecodeField.CertificateCredential)
    def pool(node: Node) = CborRead.bytesN(node, 28, DecodeField.PoolId)
    def coin(node: Node) = CborRead.uint(node, DecodeField.CertificateCoin)
    def drep(node: Node) = DRep.decode(node)
    CborRead.array(n, DecodeField.Certificate).flatMap { xs =>
      for
        tag <- xs.headOption
          .toRight(LedgerDecodeError.Empty(DecodeField.Certificate))
          .flatMap(CborRead.uint(_, DecodeField.CertificateTag))
        _ <- CborRead
          .small(tag)
          .flatMap(t => LedgerDecodeError.Retired.values.find(_.tag == t))
          .map(LedgerDecodeError.RetiredCertificate(_))
          .toLeft(())
        small <- CborRead
          .small(tag)
          .filter(t => conwayArities.get(t).contains(xs.size))
          .toRight(LedgerDecodeError.TaggedArity(DecodeField.Certificate, tag, xs.size))
        cert <- (small, xs) match
          case (0, Vector(_, c)) => cred(c).map(Parsed.Reg(_, None))
          case (1, Vector(_, c)) => cred(c).map(Parsed.Unreg(_, None))
          case (2, Vector(_, c, p)) =>
            (cred(c), pool(p)).mapN((c, p) => Parsed.Deleg(c, Some(p), None, None))
          case (3, _ +: params) =>
            ShelleyTxCerts.readPoolParams(params, version).map(Parsed.RegPool(_))
          case (4, Vector(_, p, e)) =>
            (pool(p), CborRead.uint(e, DecodeField.RetirementEpoch))
              .mapN(Parsed.RetirePool(_, _))
          case (7, Vector(_, c, d)) => (cred(c), coin(d)).mapN((c, d) => Parsed.Reg(c, Some(d)))
          case (8, Vector(_, c, d)) => (cred(c), coin(d)).mapN((c, d) => Parsed.Unreg(c, Some(d)))
          case (9, Vector(_, c, dr)) =>
            (cred(c), drep(dr)).mapN((c, d) => Parsed.Deleg(c, None, Some(d), None))
          case (10, Vector(_, c, p, dr)) =>
            (cred(c), pool(p), drep(dr))
              .mapN((c, p, d) => Parsed.Deleg(c, Some(p), Some(d), None))
          case (11, Vector(_, c, p, d)) =>
            (cred(c), pool(p), coin(d))
              .mapN((c, p, d) => Parsed.Deleg(c, Some(p), None, Some(d)))
          case (12, Vector(_, c, dr, d)) =>
            (cred(c), drep(dr), coin(d))
              .mapN((c, v, d) => Parsed.Deleg(c, None, Some(v), Some(d)))
          case (13, Vector(_, c, p, dr, d)) =>
            (cred(c), pool(p), drep(dr), coin(d))
              .mapN((c, p, v, d) => Parsed.Deleg(c, Some(p), Some(v), Some(d)))
          case (14, Vector(_, c, h)) => (cred(c), cred(h)).mapN(Parsed.CommitteeAuthorize(_, _))
          case (15, Vector(_, c, a)) =>
            (cred(c), Anchor.optional(a, version)).mapN(Parsed.CommitteeResign(_, _))
          case (16, Vector(_, c, d, a)) =>
            (cred(c), coin(d), Anchor.optional(a, version)).mapN(Parsed.RegDRep(_, _, _))
          case (17, Vector(_, c, d)) => (cred(c), coin(d)).mapN(Parsed.UnregDRep(_, _))
          case (18, Vector(_, c, a)) =>
            (cred(c), Anchor.optional(a, version)).mapN(Parsed.UpdateDRep(_, _))
          case (0 | 1 | 2 | 3 | 4 | 7 | 8 | 9 | 10 | 11 | 12 | 13 | 14 | 15 | 16 | 17 | 18, _) =>
            Left(LedgerDecodeError.TaggedArity(DecodeField.Certificate, tag, xs.size))
          case (t, _) => Left(LedgerDecodeError.UnknownTag(DecodeField.Certificate, t))
      yield cert
    }

  /** Second-pass projection of a parsed Conway certificate into `ConwayTxCert` in `layout`. */
  private[ledger] def build(
      c: Parsed,
      version: DecoderVersion,
      layout: StateLayout
  ): Either[EraTxError, ConwayTxCert] =
    c match
      case Parsed.Reg(cred, deposit) =>
        credential[Staking](cred).map(c =>
          ConwayTxCertDeleg(ConwayDelegCert.ConwayRegCert(c, deposit.map(Coin(_))))
        )
      case Parsed.Unreg(cred, refund) =>
        credential[Staking](cred).map(c =>
          ConwayTxCertDeleg(ConwayDelegCert.ConwayUnRegCert(c, refund.map(Coin(_))))
        )
      case Parsed.Deleg(cred, pool, drep, deposit) =>
        val delegatee =
          (
            pool.traverse(poolKey),
            drep.traverse(Convert.drep(_).leftMap(EraTxError.Vocab(_)))
          ).tupled
            .flatMap {
              case (Some(p), Some(d)) => Right(Delegatee.DelegStakeVote(p, d))
              case (Some(p), None)    => Right(Delegatee.DelegStake(p))
              case (None, Some(d))    => Right(Delegatee.DelegVote(d))
              case (None, None)       => Left(EraTxError.NoDelegatee)
            }
        (credential[Staking](cred), delegatee).mapN((c, to) =>
          deposit match
            case Some(d) => ConwayTxCertDeleg(ConwayDelegCert.ConwayRegDelegCert(c, to, Coin(d)))
            case None    => ConwayTxCertDeleg(ConwayDelegCert.ConwayDelegCert(c, to))
        )
      case Parsed.RegPool(params) =>
        for
          metadata <- params.metadata
            .traverse(PoolMetadata.read(_, version, layout))
            .leftMap(EraTxError.Decode(_))
          p <- Convert
            .stakePoolParams(params, PoolParamsBlsKey.certified(layout), metadata)
            .leftMap(EraTxError.Vocab(_))
        yield ConwayTxCertPool(PoolCert.RegPool(p))
      case Parsed.RetirePool(pool, epoch) =>
        (poolKey(pool), EpochNo.fromBigInt(epoch).leftMap(EraTxError.Vocab(_)))
          .mapN((p, e) => ConwayTxCertPool(PoolCert.RetirePool(p, e)))
      case Parsed.RegDRep(cred, deposit, anchor) =>
        credential[DRepRole](cred).map(c =>
          ConwayTxCertGov(ConwayGovCert.ConwayRegDRep(c, Coin(deposit), anchor))
        )
      case Parsed.UnregDRep(cred, refund) =>
        credential[DRepRole](cred).map(c =>
          ConwayTxCertGov(ConwayGovCert.ConwayUnRegDRep(c, Coin(refund)))
        )
      case Parsed.UpdateDRep(cred, anchor) =>
        credential[DRepRole](cred).map(c =>
          ConwayTxCertGov(ConwayGovCert.ConwayUpdateDRep(c, anchor))
        )
      case Parsed.CommitteeAuthorize(cold, hot) =>
        (credential[ColdCommittee](cold), credential[HotCommittee](hot)).mapN((c, h) =>
          ConwayTxCertGov(ConwayGovCert.ConwayAuthCommitteeHotKey(c, h))
        )
      case Parsed.CommitteeResign(cold, anchor) =>
        credential[ColdCommittee](cold).map(c =>
          ConwayTxCertGov(ConwayGovCert.ConwayResignCommitteeColdKey(c, anchor))
        )

  /** A certificate as Conway's decoder reads it (`tags` 0–4 and 7–18; 5 and 6 are refused before
    * their fields are read). A pool registration's parameters are in `layout`.
    */
  def decode(n: Node, layout: StateLayout): Either[EraTxError, ConwayTxCert] =
    decodeAt(n, layout, DecoderVersion.of(Era.Conway))

  /** [[decode]] at an explicit `version`. */
  private[scarab] def decodeAt(
      n: Node,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ConwayTxCert] =
    read(n, version, layout).leftMap(EraTxError.Decode(_)).flatMap(build(_, version, layout))

  // A credential of role `R`: the decoder read its hash as 28 bytes, so it is one.
  private def credential[R <: KeyRole](c: FlatCredential): Either[EraTxError, Credential[R]] =
    Convert.credential[R](c).leftMap(EraTxError.Vocab(_))

  // The decoder read a pool's key hash as 28 bytes (`PoolId`), so it is one.
  private def poolKey(pool: Bytes): Either[EraTxError, KeyHash[StakePool]] =
    KeyHash.fromBytes[StakePool](pool).leftMap(EraTxError.Vocab(_))

  // The credential a staking certificate is witnessed by: none for a registration without a
  // deposit, kept from Shelley through Conway (`Conway/TxCert.hs:756-761`, cardano-ledger
  // f649f975).
  private def delegWitness(c: ConwayDelegCert): Option[Credential[Staking]] = c match
    case ConwayDelegCert.ConwayRegCert(_, None)         => None
    case ConwayDelegCert.ConwayRegCert(cred, Some(_))   => Some(cred)
    case ConwayDelegCert.ConwayUnRegCert(cred, _)       => Some(cred)
    case ConwayDelegCert.ConwayDelegCert(cred, _)       => Some(cred)
    case ConwayDelegCert.ConwayRegDelegCert(cred, _, _) => Some(cred)

  private def keyHash(c: Credential[? <: KeyRole]): Option[Bytes] = c match
    case Credential.KeyHashObj(h)    => Some(h.bytes)
    case Credential.ScriptHashObj(_) => None

  private def scriptHash(c: Credential[? <: KeyRole]): Option[Bytes] = c match
    case Credential.ScriptHashObj(h) => Some(h.bytes)
    case Credential.KeyHashObj(_)    => None

  // The certificate of each kind, so that each reader matches every case of its kind.
  private def deleg(cert: ConwayTxCert): Option[ConwayDelegCert] = cert match
    case ConwayTxCertDeleg(c)                     => Some(c)
    case ConwayTxCertPool(_) | ConwayTxCertGov(_) => None

  private def poolCert(cert: ConwayTxCert): Option[PoolCert] = cert match
    case ConwayTxCertPool(c)                       => Some(c)
    case ConwayTxCertDeleg(_) | ConwayTxCertGov(_) => None

  private def gov(cert: ConwayTxCert): Option[ConwayGovCert] = cert match
    case ConwayTxCertGov(c)                         => Some(c)
    case ConwayTxCertDeleg(_) | ConwayTxCertPool(_) => None

  val instance: ConwayEraTxCert[Conway] & ShelleyEraTxCert[Conway] =
    new ConwayEraTxCert[Conway] with ShelleyEraTxCert[Conway]:
      // `getVKeyWitnessConwayTxCert`, `Conway/TxCert.hs:786-795`, cardano-ledger f649f975
      override def getVKeyWitnessTxCert(cert: ConwayTxCert): Option[Bytes] = cert match
        case ConwayTxCertDeleg(c) => delegWitness(c).flatMap(keyHash)
        case ConwayTxCertPool(c)  => Some(c.witness)
        case ConwayTxCertGov(c)   => keyHash(c.witness)
      // `getScriptWitnessConwayTxCert`, `Conway/TxCert.hs:763-784`, cardano-ledger f649f975: a pool is never a script
      override def getScriptWitnessTxCert(cert: ConwayTxCert): Option[Bytes] = cert match
        case ConwayTxCertDeleg(c) => delegWitness(c).flatMap(scriptHash)
        case ConwayTxCertPool(_)  => None
        case ConwayTxCertGov(c)   => scriptHash(c.witness)

      override def mkRegPoolTxCert(params: StakePoolParams): ConwayTxCert =
        ConwayTxCertPool(PoolCert.RegPool(params))
      override def getRegPoolTxCert(cert: ConwayTxCert): Option[StakePoolParams] =
        poolCert(cert).flatMap {
          case PoolCert.RegPool(params)  => Some(params)
          case PoolCert.RetirePool(_, _) => None
        }
      override def mkRetirePoolTxCert(pool: KeyHash[StakePool], epoch: EpochNo): ConwayTxCert =
        ConwayTxCertPool(PoolCert.RetirePool(pool, epoch))
      override def getRetirePoolTxCert(cert: ConwayTxCert): Option[(KeyHash[StakePool], EpochNo)] =
        poolCert(cert).flatMap {
          case PoolCert.RetirePool(p, epoch) => Some((p, epoch))
          case PoolCert.RegPool(_)           => None
        }

      // `lookupRegStakeTxCert` and `lookupUnRegStakeTxCert`, `Conway/TxCert.hs:135-144`, cardano-ledger f649f975
      override def lookupRegStakeTxCert(cert: ConwayTxCert): Option[Credential[Staking]] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayRegCert(c, _)         => Some(c)
          case ConwayDelegCert.ConwayRegDelegCert(c, _, _) => Some(c)
          case ConwayDelegCert.ConwayUnRegCert(_, _) | ConwayDelegCert.ConwayDelegCert(_, _) => None
        }
      override def lookupUnRegStakeTxCert(cert: ConwayTxCert): Option[Credential[Staking]] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayUnRegCert(c, _) => Some(c)
          case ConwayDelegCert.ConwayRegCert(_, _) | ConwayDelegCert.ConwayDelegCert(_, _) |
              ConwayDelegCert.ConwayRegDelegCert(_, _, _) =>
            None
        }

      // `getTotalRefundsTxCerts` and `getTotalDepositsTxCerts`, `Conway/TxCert.hs:145-147`, cardano-ledger f649f975
      override def getTotalDepositsTxCerts(
          pp: PParams[Conway],
          isPoolRegistered: KeyHash[StakePool] => Boolean,
          certs: Iterable[ConwayTxCert]
      ): Coin = conwayTotalDepositsTxCerts(pp, isPoolRegistered, certs)
      override def getTotalRefundsTxCerts(
          pp: PParams[Conway],
          lookupStakingDeposit: Credential[Staking] => Option[Coin],
          certs: Iterable[ConwayTxCert]
      ): Coin = conwayTotalRefundsTxCerts(pp, lookupStakingDeposit, certs)

      override def mkRegTxCert(credential: Credential[Staking]): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayRegCert(credential, None))
      override def getRegTxCert(cert: ConwayTxCert): Option[Credential[Staking]] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayRegCert(c, None) => Some(c)
          case ConwayDelegCert.ConwayRegCert(_, Some(_)) | ConwayDelegCert.ConwayUnRegCert(_, _) |
              ConwayDelegCert.ConwayDelegCert(_, _) | ConwayDelegCert.ConwayRegDelegCert(_, _, _) =>
            None
        }
      override def mkUnRegTxCert(credential: Credential[Staking]): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayUnRegCert(credential, None))
      override def getUnRegTxCert(cert: ConwayTxCert): Option[Credential[Staking]] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayUnRegCert(c, None) => Some(c)
          case ConwayDelegCert.ConwayUnRegCert(_, Some(_)) | ConwayDelegCert.ConwayRegCert(_, _) |
              ConwayDelegCert.ConwayDelegCert(_, _) | ConwayDelegCert.ConwayRegDelegCert(_, _, _) =>
            None
        }
      override def mkDelegStakeTxCert(
          credential: Credential[Staking],
          pool: KeyHash[StakePool]
      ): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayDelegCert(credential, Delegatee.DelegStake(pool)))
      override def getDelegStakeTxCert(
          cert: ConwayTxCert
      ): Option[(Credential[Staking], KeyHash[StakePool])] =
        getDelegTxCert(cert).flatMap {
          case (c, Delegatee.DelegStake(p))                                 => Some((c, p))
          case (_, Delegatee.DelegVote(_) | Delegatee.DelegStakeVote(_, _)) => None
        }

      override def mkRegDepositTxCert(
          credential: Credential[Staking],
          deposit: Coin
      ): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayRegCert(credential, Some(deposit)))
      override def getRegDepositTxCert(cert: ConwayTxCert): Option[(Credential[Staking], Coin)] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayRegCert(c, Some(d)) => Some((c, d))
          case ConwayDelegCert.ConwayRegCert(_, None) | ConwayDelegCert.ConwayUnRegCert(_, _) |
              ConwayDelegCert.ConwayDelegCert(_, _) | ConwayDelegCert.ConwayRegDelegCert(_, _, _) =>
            None
        }
      override def mkUnRegDepositTxCert(
          credential: Credential[Staking],
          refund: Coin
      ): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayUnRegCert(credential, Some(refund)))
      override def getUnRegDepositTxCert(cert: ConwayTxCert): Option[(Credential[Staking], Coin)] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayUnRegCert(c, Some(r)) => Some((c, r))
          case ConwayDelegCert.ConwayUnRegCert(_, None) | ConwayDelegCert.ConwayRegCert(_, _) |
              ConwayDelegCert.ConwayDelegCert(_, _) | ConwayDelegCert.ConwayRegDelegCert(_, _, _) =>
            None
        }
      override def mkDelegTxCert(
          credential: Credential[Staking],
          delegatee: Delegatee
      ): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayDelegCert(credential, delegatee))
      override def getDelegTxCert(cert: ConwayTxCert): Option[(Credential[Staking], Delegatee)] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayDelegCert(c, to) => Some((c, to))
          case ConwayDelegCert.ConwayRegCert(_, _) | ConwayDelegCert.ConwayUnRegCert(_, _) |
              ConwayDelegCert.ConwayRegDelegCert(_, _, _) =>
            None
        }
      override def mkRegDepositDelegTxCert(
          credential: Credential[Staking],
          delegatee: Delegatee,
          deposit: Coin
      ): ConwayTxCert =
        ConwayTxCertDeleg(ConwayDelegCert.ConwayRegDelegCert(credential, delegatee, deposit))
      override def getRegDepositDelegTxCert(
          cert: ConwayTxCert
      ): Option[(Credential[Staking], Delegatee, Coin)] =
        deleg(cert).flatMap {
          case ConwayDelegCert.ConwayRegDelegCert(c, to, d) => Some((c, to, d))
          case ConwayDelegCert.ConwayRegCert(_, _) | ConwayDelegCert.ConwayUnRegCert(_, _) |
              ConwayDelegCert.ConwayDelegCert(_, _) =>
            None
        }

      override def mkRegDRepTxCert(
          credential: Credential[DRepRole],
          deposit: Coin,
          anchor: Option[Anchor]
      ): ConwayTxCert = ConwayTxCertGov(ConwayGovCert.ConwayRegDRep(credential, deposit, anchor))
      override def getRegDRepTxCert(
          cert: ConwayTxCert
      ): Option[(Credential[DRepRole], Coin, Option[Anchor])] =
        gov(cert).flatMap {
          case ConwayGovCert.ConwayRegDRep(c, d, a) => Some((c, d, a))
          case ConwayGovCert.ConwayUnRegDRep(_, _) | ConwayGovCert.ConwayUpdateDRep(_, _) |
              ConwayGovCert.ConwayAuthCommitteeHotKey(_, _) |
              ConwayGovCert.ConwayResignCommitteeColdKey(_, _) =>
            None
        }
      override def mkUnRegDRepTxCert(credential: Credential[DRepRole], refund: Coin): ConwayTxCert =
        ConwayTxCertGov(ConwayGovCert.ConwayUnRegDRep(credential, refund))
      override def getUnRegDRepTxCert(cert: ConwayTxCert): Option[(Credential[DRepRole], Coin)] =
        gov(cert).flatMap {
          case ConwayGovCert.ConwayUnRegDRep(c, r) => Some((c, r))
          case ConwayGovCert.ConwayRegDRep(_, _, _) | ConwayGovCert.ConwayUpdateDRep(_, _) |
              ConwayGovCert.ConwayAuthCommitteeHotKey(_, _) |
              ConwayGovCert.ConwayResignCommitteeColdKey(_, _) =>
            None
        }
      override def mkUpdateDRepTxCert(
          credential: Credential[DRepRole],
          anchor: Option[Anchor]
      ): ConwayTxCert =
        ConwayTxCertGov(ConwayGovCert.ConwayUpdateDRep(credential, anchor))
      override def getUpdateDRepTxCert(
          cert: ConwayTxCert
      ): Option[(Credential[DRepRole], Option[Anchor])] =
        gov(cert).flatMap {
          case ConwayGovCert.ConwayUpdateDRep(c, a) => Some((c, a))
          case ConwayGovCert.ConwayRegDRep(_, _, _) | ConwayGovCert.ConwayUnRegDRep(_, _) |
              ConwayGovCert.ConwayAuthCommitteeHotKey(_, _) |
              ConwayGovCert.ConwayResignCommitteeColdKey(_, _) =>
            None
        }
      override def mkAuthCommitteeHotKeyTxCert(
          cold: Credential[ColdCommittee],
          hot: Credential[HotCommittee]
      ): ConwayTxCert =
        ConwayTxCertGov(ConwayGovCert.ConwayAuthCommitteeHotKey(cold, hot))
      override def getAuthCommitteeHotKeyTxCert(
          cert: ConwayTxCert
      ): Option[(Credential[ColdCommittee], Credential[HotCommittee])] =
        gov(cert).flatMap {
          case ConwayGovCert.ConwayAuthCommitteeHotKey(cold, hot) => Some((cold, hot))
          case ConwayGovCert.ConwayRegDRep(_, _, _) | ConwayGovCert.ConwayUnRegDRep(_, _) |
              ConwayGovCert.ConwayUpdateDRep(_, _) |
              ConwayGovCert.ConwayResignCommitteeColdKey(_, _) =>
            None
        }
      override def mkResignCommitteeColdTxCert(
          cold: Credential[ColdCommittee],
          anchor: Option[Anchor]
      ): ConwayTxCert = ConwayTxCertGov(ConwayGovCert.ConwayResignCommitteeColdKey(cold, anchor))
      override def getResignCommitteeColdTxCert(
          cert: ConwayTxCert
      ): Option[(Credential[ColdCommittee], Option[Anchor])] =
        gov(cert).flatMap {
          case ConwayGovCert.ConwayResignCommitteeColdKey(cold, a) => Some((cold, a))
          case ConwayGovCert.ConwayRegDRep(_, _, _) | ConwayGovCert.ConwayUnRegDRep(_, _) |
              ConwayGovCert.ConwayUpdateDRep(_, _) |
              ConwayGovCert.ConwayAuthCommitteeHotKey(_, _) =>
            None
        }
