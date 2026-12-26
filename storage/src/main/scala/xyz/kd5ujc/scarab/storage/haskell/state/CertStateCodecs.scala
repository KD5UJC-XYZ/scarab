// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.syntax.either.*
import cats.syntax.traverse.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational, Value}
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, ProofOfPossession, VerificationKey}
import xyz.kd5ujc.scarab.ledger.{LedgerDecodeError, PoolParams, PoolRelays}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.given
import xyz.kd5ujc.scarab.models.runtime.{
  Codec,
  ConstraintViolation,
  DecodeError,
  Decoded,
  Node,
  Writer,
  at
}
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, StateLayout}

import DecodeError.Kind
import Wire.*

/** `StakePoolState` without the voting key: the ten fields of the 11.1 layout, in their order. */
private[state] final case class StakePoolState11(
    vrf: VRFVerKeyHash,
    pledge: Coin,
    cost: Coin,
    margin: Rational,
    accountId: Credential[Staking],
    owners: SortedSet[KeyHash[Staking]],
    relays: Bytes,
    metadata: Option[Bytes],
    deposit: CompactCoin,
    delegators: SortedSet[Credential[Staking]]
)

/** The certificate state: accounts, delegation, pools, DReps and the committee state (the
  * `State/CertState.hs`, `State/Account.hs` and `State/StakePool.hs` of `cardano-ledger-core`, and
  * the era packages' `CertState` s). Every codec takes the encoding version, which decides the tags
  * of its sets and the shape of its pointers.
  */
trait CertStateCodecs extends NodeTypeCodecs:
  /** `FutureGenDeleg` (`CertState.hs:110-112`): `[slot, genesis key hash]`. */
  given futureGenDeleg: Codec[FutureGenDeleg] = Record.auto[FutureGenDeleg]

  /** `InstantaneousRewards` (`CertState.hs:403-405`): the two pots' rewards and the two deltas. */
  given instantaneousRewards(using ProtVer): Codec[InstantaneousRewards] =
    Record.of[InstantaneousRewards](
      (
        mapOf(credential[Staking], coin),
        mapOf(credential[Staking], coin),
        deltaCoin,
        deltaCoin
      )
    )

  /** `ShelleyAccountState` (`Shelley/State/Account.hs:60-66`): `[pointer, balance, deposit, pool]`,
    * the pool `null` when there is no delegation.
    */
  given shelleyAccountState(using ProtVer): Codec[ShelleyAccountState] =
    Record.of[ShelleyAccountState](
      (ptr, compactCoin, compactCoin, nullable(keyHash[StakePool]))
    )

  /** `ConwayAccountState` (`Conway/State/Account.hs:127-134`): `[balance, deposit, pool, DRep]`,
    * each delegation `null` when there is none.
    */
  given conwayAccountState: Codec[ConwayAccountState] =
    Record.of[ConwayAccountState](
      (compactCoin, compactCoin, nullable(keyHash[StakePool]), nullable(drep))
    )

  /** `ShelleyAccounts` (`Shelley/State/Account.hs:108-110`): the accounts and the pointer map. */
  given shelleyAccounts(using ProtVer): Codec[ShelleyAccounts] =
    Record.of[ShelleyAccounts](
      (mapOf(credential[Staking], shelleyAccountState), mapOf(ptr, credential[Staking]))
    )

  /** `ConwayAccounts` (`Conway/State/Account.hs:160-164`): the account map itself. */
  given conwayAccounts(using ProtVer): Codec[ConwayAccounts] =
    mapOf(credential[Staking], conwayAccountState).imap(ConwayAccounts(_))(_.states)

  /** `GenDelegPair`s keyed by the genesis key hash. */
  private def genDelegs(using ProtVer) = mapOf(keyHash[Genesis], genDelegPair)

  /** `DState` (`CertState.hs:189-196`): `[accounts, future genesis delegations, genesis
    * delegations, instantaneous rewards]`. The accounts are those of the era (`A`).
    */
  given dState[A <: AccountsRecord](using accounts: Codec[A], v: ProtVer): Codec[DState[A]] =
    Record.of[DState[A]](
      (
        accounts,
        mapOf(futureGenDeleg, genDelegPair),
        genDelegs,
        instantaneousRewards
      )
    )

  // ---- the Leios voting keys (cardano-ledger cf400247 `State/StakePool.hs:522-617`)

  /** A byte string `decodeFixedSized` reads (cardano-ledger 9df9f98c `Binary/Decoding/Decoder.hs:
    * 355-367`): definite below version 12, either form from it (`decodeBytes`), in the 12.0 layout
    * definite at every version (89d02d31 `Decoder.hs:354-362`), `size` bytes that `valid` accepts
    * (`rawDecodeFixedSized`), kept as `valid` re-encodes them; written definite
    * (`encodeFixedSized`). The 12.0 layout writes only bytes that `valid` accepts, as the
    * reference's key and proof are points it has read; the Leios layout writes any of the size.
    */
  private def fixedSized(size: Int, valid: Bytes => Either[BlsError, Bytes])(using
      v: ProtVer
  ): Codec[Bytes] =
    new Codec[Bytes]:
      private val sized = Codec.bytesSized(size, size)
      def decode(n: Node): Decoded[Bytes] =
        val chunked = stateLayout match
          case StateLayout.Node12                                              => false
          case StateLayout.Leios | StateLayout.Node11_1 | StateLayout.Node11_2 => v.atLeast(12)
        if n.isIndefinite && !chunked then Left(Codec.mismatch("definite byte string", n))
        else
          sized
            .decode(n)
            .flatMap(b =>
              valid(b)
                .leftMap(e => DecodeError.at(n, Kind.Domain(LedgerDecodeError.LeiosCertificate(e))))
            )
      def encode(a: Bytes, out: Writer): Unit = out.bytes(a)
      override def check(a: Bytes): Option[ConstraintViolation] =
        sized
          .check(a)
          .orElse(stateLayout match
            case StateLayout.Node12 =>
              valid(a).left.toOption
                .flatMap(e => Codec.refuse(true, "a voting key or its proof", "a curve point", e))
            case StateLayout.Leios | StateLayout.Node11_1 | StateLayout.Node11_2 => None)

  /** A BLS12-381 MinSig verification key (`LeiosVerificationKey`, `EncCBOR` and `DecCBOR` of
    * cardano-ledger cf400247 `Binary/Encoding/EncCBOR.hs:487-488`, `Binary/Decoding/DecCBOR.hs:
    * 722-723`): 192 bytes, an uncompressed G2 point on the curve, not the identity, not checked for
    * the subgroup (cardano-base 3446787a `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/
    * Internal.hs:464-478`).
    */
  def blsVerificationKey(using ProtVer): Codec[Bytes] =
    fixedSized(VerificationKey.size, b => VerificationKey.fromBytes(b).map(_.bytes))

  /** `BlsKey` (cardano-ledger cf400247 `State/StakePool.hs:578-588`): `[verification key, proof of
    * possession]`, the proof 96 bytes, an uncompressed G1 point on the curve, not the identity
    * (cardano-base 3446787a `Internal.hs:652-665`). Only registration parameters hold one.
    */
  given blsKey(using ProtVer): Codec[BlsKey] =
    Record.of[BlsKey](
      (
        blsVerificationKey,
        fixedSized(ProofOfPossession.size, b => ProofOfPossession.fromBytes(b).map(_.bytes))
      )
    )

  /** `BlsKeyState` (cardano-ledger cf400247 `State/StakePool.hs:605-617`): `[verification key,
    * registration epoch]`, the key alone (ledger#6226).
    */
  given blsKeyState(using ProtVer): Codec[BlsKeyState] =
    Record.of[BlsKeyState]((blsVerificationKey, epochNo))

  /** The voting key of a pool in the Leios and 12.0 layouts, `StrictMaybe BlsKeyState`
    * (`spsBlsKey`, `spssBlsKey`); a value of the 11.1 layout is not written.
    */
  def leiosPoolBlsKey(using ProtVer): Codec[PoolBlsKey] = new Codec[PoolBlsKey]:
    private val key = strictMaybe(blsKeyState)
    def decode(n: Node): Decoded[PoolBlsKey] =
      key
        .decode(n)
        .map(k =>
          stateLayout match
            case StateLayout.Node12 => PoolBlsKey.Node12(k)
            case StateLayout.Leios | StateLayout.Node11_1 | StateLayout.Node11_2 =>
              PoolBlsKey.Leios(k)
        )
    def encode(a: PoolBlsKey, out: Writer): Unit = a match
      case PoolBlsKey.Leios(k)                       => key.encode(k, out)
      case PoolBlsKey.Node12(k)                      => key.encode(k, out)
      case PoolBlsKey.Node11_1 | PoolBlsKey.Node11_2 => () // refused by `check`
    override def check(a: PoolBlsKey): Option[ConstraintViolation] =
      ofThisLayout("PoolBlsKey", a).orElse(key.check(a.held))

  /** The voting key of a pool in the 11.2 layout, `StrictMaybe BlsKeyState` (`spsBlsKey`,
    * `spssBlsKey`, cardano-ledger 29a7d656 `State/StakePool.hs:220-262`, `State/SnapShots.hs:197`),
    * which this build holds only empty: a present key is refused ([[DijkstraNotYet.BlsKey]]).
    */
  val node11_2PoolBlsKey: Codec[PoolBlsKey] = new Codec[PoolBlsKey]:
    private val key = emptyStrictMaybe(DijkstraNotYet.BlsKey)
    def decode(n: Node): Decoded[PoolBlsKey] = key.decode(n).map(_ => PoolBlsKey.Node11_2)
    def encode(a: PoolBlsKey, out: Writer): Unit = a match
      case PoolBlsKey.Node11_2 => key.encode(None, out)
      case PoolBlsKey.Node11_1 | PoolBlsKey.Leios(_) | PoolBlsKey.Node12(_) =>
        () // refused by `check`
    override def check(a: PoolBlsKey): Option[ConstraintViolation] = a match
      case PoolBlsKey.Node11_2 => None
      case PoolBlsKey.Node11_1 | PoolBlsKey.Leios(_) | PoolBlsKey.Node12(_) =>
        Some(ConstraintViolation("PoolBlsKey", "a part of the 11.2 layout", a.stateLayout.toString))

  /** A registered pool's metadata, `spsMetadata :: StrictMaybe PoolMetadata` (cardano-ledger
    * f649f975 `State/StakePool.hs:207-236`, 9df9f98c `:236-267`), read with `DecCBOR PoolMetadata`
    * at the state's version and in this layout's build ([[PoolMetadata.read]]: a record of a `Url`
    * and a hash, f649f975 `:522-524`, 9df9f98c `:683-685`), as the future parameters' metadata is
    * read ([[stakePoolParams]]). The term is kept as the bytes it was read from and written as
    * [[poolMetadata]] writes it.
    */
  private def stakePoolMetadata(using ProtVer): Codec[Bytes] = new Codec[Bytes]:
    def decode(n: Node): Decoded[Bytes] =
      decoderVersionAt(n).flatMap(version =>
        PoolMetadata
          .read(n.original, version, stateLayout)
          .bimap(e => DecodeError.at(n, Kind.Domain(e)), _.bytes)
      )
    def encode(a: Bytes, out: Writer): Unit = poolMetadata.encode(a, out)
    override def check(a: Bytes): Option[ConstraintViolation] = poolMetadata.check(a)

  /** `StakePoolState` (`State/StakePool.hs:192-205`, cardano-ledger f649f975): the pool parameters
    * less its id, with the deposit and the delegators. Here the relays are a sequence and the
    * metadata a `StrictMaybe` (a list of zero or one), where `StakePoolParams` writes it `null`
    * able. The 11.1 layout writes ten fields; the Leios layout eleven, the voting key after the VRF
    * key hash (9df9f98c `State/StakePool.hs:220-266`).
    */
  given stakePoolState(using ProtVer): Codec[StakePoolState] = stateLayout match
    case StateLayout.Node11_1 =>
      val record = Record.of[StakePoolState11](
        (
          vrfVerKeyHash,
          coin,
          coin,
          unitIntervalAt,
          credential[Staking],
          setOf(keyHash[Staking]),
          relays,
          strictMaybe(stakePoolMetadata),
          compactCoin,
          setOf(credential[Staking])
        )
      )
      new Codec[StakePoolState]:
        def decode(n: Node): Decoded[StakePoolState] = record.decode(n).map { p =>
          StakePoolState(
            p.vrf,
            PoolBlsKey.Node11_1,
            p.pledge,
            p.cost,
            p.margin,
            p.accountId,
            p.owners,
            p.relays,
            p.metadata,
            p.deposit,
            p.delegators
          )
        }
        private def view(p: StakePoolState): StakePoolState11 =
          StakePoolState11(
            p.vrf,
            p.pledge,
            p.cost,
            p.margin,
            p.accountId,
            p.owners,
            p.relays,
            p.metadata,
            p.deposit,
            p.delegators
          )
        def encode(a: StakePoolState, out: Writer): Unit = record.encode(view(a), out)
        override def check(a: StakePoolState): Option[ConstraintViolation] =
          ofThisLayout("StakePoolState", a.blsKey)
            .map(_.at("blsKey"))
            .orElse(record.check(view(a)))
    case StateLayout.Leios | StateLayout.Node12 =>
      Record.of[StakePoolState](
        (
          vrfVerKeyHash,
          leiosPoolBlsKey,
          coin,
          coin,
          unitIntervalAt,
          credential[Staking],
          setOf(keyHash[Staking]),
          relays,
          strictMaybe(stakePoolMetadata),
          compactCoin,
          setOf(credential[Staking])
        )
      )
    // cardano-ledger 29a7d656 `State/StakePool.hs:220-262`: the Leios layout's eleven fields, the
    // key's place held only empty
    case StateLayout.Node11_2 =>
      Record.of[StakePoolState](
        (
          vrfVerKeyHash,
          node11_2PoolBlsKey,
          coin,
          coin,
          unitIntervalAt,
          credential[Staking],
          setOf(keyHash[Staking]),
          relays,
          strictMaybe(stakePoolMetadata),
          compactCoin,
          setOf(credential[Staking])
        )
      )

  /** `StakePoolParams` of the future parameters (`State/StakePool.hs:540-589`, cardano-ledger
    * f649f975; `:701-772` at 9df9f98c) at the state's types: written as the node's parameters'
    * codec ([[poolParams]]) writes them, and read by it and then as the reference reads the two
    * fields that codec keeps unread: the metadata is `DecCBOR PoolMetadata` at the state's version
    * and in this layout's build ([[PoolMetadata.read]]: a record of a `Url`, bounded by the
    * version, its text chunked only in the Leios layout from version 12, and a hash), and the
    * account's network is 0 or 1 (`decodeAccountAddressT`, `Address.hs:930-948`). Reading them so
    * was decided by the owner on 2026-11-19 (#85 item 38).
    *
    * They hold the voting key's place of this layout: the 11.1 layout has none; in the Leios layout
    * from version 12 a key is the third of ten items (`decodeStakePoolParamsFlat`, `:746-771`: a
    * list is a key, `null` or nine items none), written there as `withStakePoolParamsFlatEncoding`
    * writes it (`:716-736`: ten items with a key, nine without) and below version 12 not written,
    * as the reference drops it. Reading and writing the key was approved under the format freeze on
    * 2026-11-20 (#54). Parameters of another layout are not written.
    */
  given stakePoolParams(using v: ProtVer): Codec[StakePoolParams] = new Codec[StakePoolParams]:
    private val flat = poolParams
    private val keyed = poolParamsWithSlot(blsKey)

    /** The parameters and their key, where `n` holds one: in the Leios layout from version 12, ten
      * items whose third is a list (`decodeBlsKeyBackwardsCompatible`, `:764-771`). Their relays,
      * the ninth item, are read as the reference reads them ([[PoolRelays.fromState]]), so that
      * parameters it refuses are refused here; in the 12.0 layout the parameters' codec reads them
      * so itself ([[relays]]).
      */
    private def withKey(n: Node): Option[Decoded[(PoolParams, PoolParamsBlsKey)]] =
      def held(n: Node): Option[Vector[Node]] = n.value match
        case Value.Arr(xs) if v.atLeast(12) && xs.sizeIs == 10 =>
          xs.lift(2).map(_.value).collect { case Value.Arr(_) => xs }
        case _ => None
      stateLayout match
        // the 11.2 layout holds no key: from version 12 its parameters' codec refuses one
        // (`NodeTypeCodecs.poolParams`, cardano-ledger 29a7d656 `State/StakePool.hs:735-765`)
        case StateLayout.Node11_1 | StateLayout.Node11_2 => None
        case StateLayout.Leios =>
          held(n).map(xs =>
            for
              p <- keyed.decode(n)
              version <- decoderVersionAt(n)
              _ <- xs
                .lift(8)
                .traverse(r =>
                  PoolRelays
                    .fromState(r, version, stateLayout)
                    .leftMap(e => DecodeError.at(r, Kind.Domain(LedgerDecodeError.PoolRelay(e))))
                )
            yield (p.params, PoolParamsBlsKey.Leios(Some(p.blsKey)))
          )
        case StateLayout.Node12 =>
          held(n).map(_ =>
            keyed.decode(n).map(p => (p.params, PoolParamsBlsKey.Node12(Some(p.blsKey))))
          )

    def decode(n: Node): Decoded[StakePoolParams] =
      withKey(n)
        .getOrElse(flat.decode(n).map((_, PoolParamsBlsKey.certified(stateLayout))))
        .flatMap { (p, key) =>
          decoderVersionAt(n)
            .flatMap(version =>
              p.metadata
                .traverse(PoolMetadata.read(_, version, stateLayout))
                .leftMap(e => DecodeError.at(n, Kind.Domain(e)))
            )
            .flatMap(metadata =>
              Convert
                .stakePoolParams(p, key, metadata)
                .leftMap(e => DecodeError.at(n, Kind.Domain(e)))
            )
        }

    def encode(a: StakePoolParams, out: Writer): Unit = a.blsKey.named match
      case Some(k) if v.atLeast(12) =>
        out.arrayHead(10)
        ConwayCodecs.poolFieldsWith(Convert.poolParamsBack(a), out)(blsKey.encode(k, out))
      case _ =>
        flat.encode(Convert.poolParamsBack(a), out)

    override def check(a: StakePoolParams): Option[ConstraintViolation] =
      Option
        .when(a.blsKey.stateLayout != stateLayout)(
          ConstraintViolation(
            "StakePoolParams",
            s"a part of the ${stateLayout.toString} layout",
            a.blsKey.stateLayout.toString
          )
        )
        .orElse(a.blsKey.named.flatMap(blsKey.check).map(_.at("blsKey")))
        .orElse(flat.check(Convert.poolParamsBack(a)))

  /** `BlsVerKeyHash` (`Hashes.hs:237-251`, cardano-ledger 2db03976): 32 bytes. */
  given blsVerKeyHash: Codec[BlsVerKeyHash] =
    hash(32).validated(BlsVerKeyHash.fromBytes)(h => BlsVerKeyHash.bytes(h))

  /** `PState`: the VRF key hashes with their number of registrations, the pools, their future
    * parameters and their retirements (`CertState.hs:253-255`, cardano-ledger f649f975), and in the
    * Leios layout the hashes of the pools' BLS keys as a fifth field (`CertState.hs:247-284`,
    * cardano-ledger 2db03976). The 11.1 layout holds no BLS key hash.
    */
  given pState(using ProtVer): Codec[PState] =
    val vrf = mapOf(vrfVerKeyHash, nonZero[Word64])
    val pools = mapOf(keyHash[StakePool], stakePoolState)
    val future = mapOf(keyHash[StakePool], stakePoolParams)
    val retiring = mapOf(keyHash[StakePool], epochNo)
    stateLayout match
      // cardano-ledger 29a7d656 `State/CertState.hs:259-262`: four fields, as 11.1
      case StateLayout.Node11_1 | StateLayout.Node11_2 =>
        val record = Record
          .of[PStateFields]((vrf, pools, future, retiring))
          .imap(f =>
            PState(
              f.vrfKeyHashes,
              f.stakePools,
              f.future,
              f.retiring,
              Sorted.emptySet[BlsVerKeyHash]
            )
          )(s => PStateFields(s.vrfKeyHashes, s.stakePools, s.future, s.retiring))
        new Codec[PState]:
          def decode(n: Node): Decoded[PState] = record.decode(n)
          def encode(a: PState, out: Writer): Unit = record.encode(a, out)
          override def check(a: PState): Option[ConstraintViolation] =
            Option
              .when(a.blsKeyHashes.nonEmpty)(
                ConstraintViolation(
                  "PState",
                  "no BLS key hash in the 11.1 layout",
                  s"${a.blsKeyHashes.size} BLS key hashes"
                )
              )
              .orElse(record.check(a))
      case StateLayout.Leios | StateLayout.Node12 =>
        Record
          .of[PStateFieldsLeios]((vrf, pools, future, retiring, setOf(blsVerKeyHash)))
          .imap(f => PState(f.vrfKeyHashes, f.stakePools, f.future, f.retiring, f.blsKeyHashes))(
            s =>
              PStateFieldsLeios(s.vrfKeyHashes, s.stakePools, s.future, s.retiring, s.blsKeyHashes)
          )

  /** `DRepState` (`DRep.hs:165-198`): `[expiry, anchor, deposit, delegators]`. */
  given drepState(using ProtVer): Codec[DRepState] =
    Record.of[DRepState](
      (epochNo, strictMaybe(anchor), compactCoin, setOf(credential[Staking]))
    )

  /** `CommitteeAuthorization` (`CertState.hs:315-319`): `[0, hot credential]` or `[1, anchor]`. */
  given committeeAuthorization(using ProtVer): Codec[CommitteeAuthorization] =
    new Codec[CommitteeAuthorization]:
      private val hot = credential[HotCommittee]
      private val resigned = strictMaybe(anchor)
      def decode(n: Node): Decoded[CommitteeAuthorization] =
        variant(n).flatMap {
          case (t, Vector(c)) if t == 0 =>
            hot.decode(c).map(CommitteeAuthorization.CommitteeHotCredential(_)).at("credential")
          case (t, Vector(a)) if t == 1 =>
            resigned.decode(a).map(CommitteeAuthorization.CommitteeMemberResigned(_)).at("anchor")
          case (t, xs) => unknownVariant(n, "CommitteeAuthorization", t, xs.size)
        }
      def encode(a: CommitteeAuthorization, out: Writer): Unit =
        out.arrayHead(2)
        a match
          case CommitteeAuthorization.CommitteeHotCredential(c) =>
            out.uint(0L)
            hot.encode(c, out)
          case CommitteeAuthorization.CommitteeMemberResigned(x) =>
            out.uint(1L)
            resigned.encode(x, out)

  /** `CommitteeState` (`CertState.hs:328-331`, a newtype over the map). */
  given committeeState(using ProtVer): Codec[CommitteeState] =
    mapOf(credential[ColdCommittee], committeeAuthorization).imap(CommitteeState(_))(_.creds)

  /** `VState` (`VState.hs:101-107`): `[DReps, committee state, dormant epochs]`. */
  given vState(using ProtVer): Codec[VState] =
    Record.of[VState](
      (mapOf(credential[DRepRole], drepState), committeeState, epochNo)
    )

  /** `ShelleyCertState` (`Shelley/State/CertState.hs:118-122`): `[PState, DState]`. */
  given shelleyCertState(using ProtVer): Codec[ShelleyCertState] =
    Record.of[ShelleyCertState]((pState, dState[ShelleyAccounts]))

  /** `ConwayCertState` (`Conway/State/CertState.hs:142-147`): `[VState, PState, DState]`. */
  given conwayCertState(using ProtVer): Codec[ConwayCertState] =
    Record.of[ConwayCertState]((vState, pState, dState[ConwayAccounts]))

/** `PState` as the 11.1 layout writes it, its fields named as the reference's for error paths. */
private[state] final case class PStateFields(
    vrfKeyHashes: SortedMap[VRFVerKeyHash, NonZero[Word64]],
    stakePools: SortedMap[KeyHash[StakePool], StakePoolState],
    future: SortedMap[KeyHash[StakePool], StakePoolParams],
    retiring: SortedMap[KeyHash[StakePool], EpochNo]
)

/** `PState` as the Leios layout writes it, the BLS key hashes fifth (cardano-ledger 2db03976). */
private[state] final case class PStateFieldsLeios(
    vrfKeyHashes: SortedMap[VRFVerKeyHash, NonZero[Word64]],
    stakePools: SortedMap[KeyHash[StakePool], StakePoolState],
    future: SortedMap[KeyHash[StakePool], StakePoolParams],
    retiring: SortedMap[KeyHash[StakePool], EpochNo],
    blsKeyHashes: SortedSet[BlsVerKeyHash]
)
