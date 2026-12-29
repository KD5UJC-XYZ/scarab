// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.{Eq, Show}
import cats.derived.*
import cats.syntax.eq.*
import monocle.{Focus, Lens}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{LayoutPart, StateLayout}

// The stake snapshots of the epoch state (mark, set, go) and the pool distribution derived from
// one: `State/SnapShots.hs`, `State/Stake.hs`, `State/PoolDistr.hs` of the pinned ledger
// (cardano-ledger-core 1.21.0.0, rev f649f97; the Preview chain is Conway, so this is the shape
// 11.1.3 reads and writes). The mirror keeps the fields Haskell encodes; the two it derives
// (`ssTotalActiveStake`, `ssStakeMarkPoolDistr`) are derived, so a mirror cannot disagree with
// itself about them.

/** `StakeWithDelegation` (`State/Stake.hs:104-108` (cardano-ledger f649f975), encoding `116-117`:
  * `array(2)[stake, pool]`): the non-zero stake of one credential, and the pool it is delegated to.
  */
final case class StakeWithDelegation(stake: NonZero[CompactCoin], delegation: KeyHash[StakePool])
    derives Eq,
      Show,
      Diff

object StakeWithDelegation:
  val stake: Lens[StakeWithDelegation, NonZero[CompactCoin]] = Focus[StakeWithDelegation](_.stake)
  val delegation: Lens[StakeWithDelegation, KeyHash[StakePool]] =
    Focus[StakeWithDelegation](_.delegation)

/** `ActiveStake` (`State/Stake.hs:146-148` (cardano-ledger f649f975), a newtype over a map): the
  * stake of the credentials that are registered, delegated and have some stake.
  */
final case class ActiveStake(entries: SortedMap[Credential[Staking], StakeWithDelegation])
    derives Eq,
      Show,
      Diff

object ActiveStake:
  val empty: ActiveStake = ActiveStake(Sorted.empty)

  val entries: Lens[ActiveStake, SortedMap[Credential[Staking], StakeWithDelegation]] =
    Focus[ActiveStake](_.entries)

  extension (a: ActiveStake)
    /** `sumAllActiveStake` (`State/Stake.hs:157-160`, cardano-ledger f649f975): the total, which is
      * one lovelace when there is none, because the total is a denominator. Each compact amount is
      * converted to Coin before the fold, so this total has arbitrary precision.
      */
    def total: NonZero[Coin] =
      val sum = a.entries.valuesIterator.foldLeft(BigInt(0))(_ + _.stake.value.toBigInt)
      NonZero.from(Coin(sum)).getOrElse(Coin.oneNonZero)

/** `BlsKey` (cardano-ledger cf400247 `State/StakePool.hs:522-526`, encoding `:578-588`): a pool's
  * Leios voting key as its registration parameters carry it, a BLS12-381 MinSig verification key
  * and its proof of possession, as their uncompressed encodings (192 and 96 bytes, cardano-base
  * 3446787a).
  */
final case class BlsKey(key: Bytes, proofOfPossession: Bytes) derives Eq, Show, Diff

object BlsKey:
  /** `hashBlsKey` (`State/StakePool.hs:543-544`, cardano-ledger cf400247): the hash of the key
    * alone, `hashLeiosVerificationKey . blsPubKey`; the proof of possession is not hashed, so two
    * keys that differ only in it hash alike.
    */
  def hash(k: BlsKey): BlsVerKeyHash = hashKey(k.key)

  /** `hashLeiosVerificationKey` (`State/StakePool.hs:546-547`, cardano-ledger cf400247):
    * `BlsVerKeyHash . hashVerKeyDSIGN`, Blake2b-256 of the key's uncompressed encoding (the bytes
    * `rawEncodeFixedSized` writes, cardano-base 3446787a `cardano-crypto-class/src/Cardano/Crypto/
    * DSIGN/BLS12381/Internal.hs:464-469`).
    */
  def hashKey(key: Bytes): BlsVerKeyHash = BlsVerKeyHash.ofDigest(Blake2b.hash256.hash(key))

/** `BlsKeyState` (cardano-ledger cf400247 `State/StakePool.hs:593-617`): a registered voting key,
  * its verification key alone (`LeiosVerificationKey ProvenPossession`, uncompressed, 192 bytes:
  * the proof of possession was checked at registration and is not kept, ledger#6226), and the epoch
  * its registration took effect in.
  */
final case class BlsKeyState(key: Bytes, registeredIn: EpochNo) derives Eq, Show, Diff

object BlsKeyState:
  /** `registerBlsKey` of `mkStakePoolState epoch current` (cardano-ledger cf400247
    * `State/StakePool.hs:314-348`): the state of `key` registered at `epoch` for a pool that holds
    * `current`. A pool that already holds the key's public key keeps the epoch it was first
    * registered in, whatever its proof; any other key starts its lifetime at `epoch`, its proof
    * dropped (`unsafeProveLeiosVerificationKey`).
    */
  def register(epoch: EpochNo, current: Option[BlsKeyState])(key: BlsKey): BlsKeyState =
    current.filter(_.key === key.key).getOrElse(BlsKeyState(key.key, epoch))

/** The voting key of a pool, in its state and in a stake snapshot, by layout: the 11.1 layout has
  * no such field; the Leios layout has `spsBlsKey` /`spssBlsKey`, a `StrictMaybe BlsKeyState`,
  * after the VRF key hash (9df9f98c `State/StakePool.hs:165`, `State/SnapShots.hs:197`). The 11.2
  * layout has the field too (cardano-ledger 29a7d656 `State/StakePool.hs:220-262`,
  * `State/SnapShots.hs:197`), and this build holds it only empty: a key reaches it only from a
  * registration read at protocol 12 (`decodeStakePoolParamsFlat`, `State/StakePool.hs:686-765`),
  * which the 11.2 build never reaches (Dijkstra stays refused), so a state that holds one is
  * refused when it is read.
  */
enum PoolBlsKey extends LayoutPart derives Eq, Show, Diff:
  case Node11_1
  case Leios(key: Option[BlsKeyState])
  case Node11_2

  /** The 12.0 layout has the Leios layout's field (cardano-ledger 89d02d31). */
  case Node12(key: Option[BlsKeyState])

  def stateLayout: StateLayout = this match
    case Node11_1  => StateLayout.Node11_1
    case Leios(_)  => StateLayout.Leios
    case Node11_2  => StateLayout.Node11_2
    case Node12(_) => StateLayout.Node12

  /** The key held, in the layouts with a place for one; the 11.2 layout's is always empty. */
  def held: Option[BlsKeyState] = this match
    case Leios(key)          => key
    case Node12(key)         => key
    case Node11_1 | Node11_2 => None

object PoolBlsKey:
  /** The voting key of a pool that a certificate registers or re-registers before Dijkstra, in
    * `layout`: none in the Leios layout. `mkStakePoolState` keeps the key of the parameters
    * (9df9f98c `State/StakePool.hs:299-320`), and the parameters read one from protocol version 12
    * only (`decodeStakePoolParamsFlat`, `:746-762`); an era's blocks and transactions are read at
    * its lowest version (`eraDecoder`, `Core/Era.hs:259-260`; Conway's is 9,
    * `Internal/Definition/Era.hs:132`), so up to Conway `sppBlsKey` is `SNothing`.
    */
  def certified(layout: StateLayout): PoolBlsKey = layout match
    case StateLayout.Node11_1 => Node11_1
    case StateLayout.Leios    => Leios(None)
    case StateLayout.Node11_2 => Node11_2
    case StateLayout.Node12   => Node12(None)

/** The voting key of a pool's registration parameters, by layout: the 11.1 build's
  * `StakePoolParams` has no such field; the Leios build's has `sppBlsKey`, a `StrictMaybe BlsKey`
  * (9df9f98c `State/StakePool.hs:479`).
  */
enum PoolParamsBlsKey derives Eq, Show:
  case Node11_1
  case Leios(key: Option[BlsKey])

  /** The 11.2 build's parameters: `sppBlsKey` is read only at protocol 12 (cardano-ledger 29a7d656
    * `State/StakePool.hs:686-765`), so before Dijkstra it is always empty.
    */
  case Node11_2

  /** The 12.0 build's parameters: the Leios build's field (cardano-ledger 89d02d31). */
  case Node12(key: Option[BlsKey])

  /** The key the parameters name, in the layouts with a place for one. */
  def named: Option[BlsKey] = this match
    case Leios(key)          => key
    case Node12(key)         => key
    case Node11_1 | Node11_2 => None

  /** The pool's voting key when it is registered at `epoch` holding none:
    * `mkStakePoolState epoch SNothing` (9df9f98c `State/StakePool.hs:299-320`) starts the key's
    * lifetime at `epoch`.
    */
  def registered(epoch: EpochNo): PoolBlsKey = this match
    case Node11_1    => PoolBlsKey.Node11_1
    case Leios(key)  => PoolBlsKey.Leios(key.map(BlsKeyState.register(epoch, None)))
    case Node11_2    => PoolBlsKey.Node11_2
    case Node12(key) => PoolBlsKey.Node12(key.map(BlsKeyState.register(epoch, None)))

object PoolParamsBlsKey:
  /** The voting key of parameters that a certificate before Dijkstra registers, in `layout`: none
    * in the Leios layout, where the parameters read one from protocol version 12 only
    * (`decodeStakePoolParamsFlat`, 9df9f98c `State/StakePool.hs:746-762`; see
    * [[PoolBlsKey.certified]]).
    */
  def certified(layout: StateLayout): PoolParamsBlsKey = layout match
    case StateLayout.Node11_1 => Node11_1
    case StateLayout.Leios    => Leios(None)
    case StateLayout.Node11_2 => Node11_2
    case StateLayout.Node12   => Node12(None)

  /** The layout of a value: the 11.1 layout has no key's place. */
  extension (k: PoolParamsBlsKey)
    def stateLayout: StateLayout = k match
      case Node11_1  => StateLayout.Node11_1
      case Leios(_)  => StateLayout.Leios
      case Node11_2  => StateLayout.Node11_2
      case Node12(_) => StateLayout.Node12

/** `StakePoolSnapShot` (`State/SnapShots.hs:156-183` (cardano-ledger f649f975), encoding `239-252`:
  * `array(10)` in this order): what the reward calculation needs of one pool, resolved when the
  * snapshot is taken. The Leios layout has the voting key after the VRF key hash, `array(11)`
  * ([[PoolBlsKey]]).
  *
  * `numDelegators` is an `Int` in Haskell, only ever a count; the word is its non-negative range.
  * Its only use is the pool-distribution filter (`SnapShots.hs:453`).
  */
final case class StakePoolSnapShot(
    stake: CompactCoin,
    stakeRatio: Rational,
    selfDelegatedOwners: SortedSet[KeyHash[Staking]],
    selfDelegatedOwnersStake: Coin,
    vrf: VRFVerKeyHash,
    blsKey: PoolBlsKey,
    pledge: Coin,
    cost: Coin,
    margin: Rational,
    numDelegators: Word64,
    accountId: Credential[Staking]
) derives Eq,
      Show,
      Diff

object StakePoolSnapShot:
  val stake: Lens[StakePoolSnapShot, CompactCoin] = Focus[StakePoolSnapShot](_.stake)
  val stakeRatio: Lens[StakePoolSnapShot, Rational] = Focus[StakePoolSnapShot](_.stakeRatio)
  val selfDelegatedOwners: Lens[StakePoolSnapShot, SortedSet[KeyHash[Staking]]] =
    Focus[StakePoolSnapShot](_.selfDelegatedOwners)
  val selfDelegatedOwnersStake: Lens[StakePoolSnapShot, Coin] =
    Focus[StakePoolSnapShot](_.selfDelegatedOwnersStake)
  val vrf: Lens[StakePoolSnapShot, VRFVerKeyHash] = Focus[StakePoolSnapShot](_.vrf)
  val blsKey: Lens[StakePoolSnapShot, PoolBlsKey] = Focus[StakePoolSnapShot](_.blsKey)
  val pledge: Lens[StakePoolSnapShot, Coin] = Focus[StakePoolSnapShot](_.pledge)
  val cost: Lens[StakePoolSnapShot, Coin] = Focus[StakePoolSnapShot](_.cost)
  val margin: Lens[StakePoolSnapShot, Rational] = Focus[StakePoolSnapShot](_.margin)
  val numDelegators: Lens[StakePoolSnapShot, Word64] = Focus[StakePoolSnapShot](_.numDelegators)
  val accountId: Lens[StakePoolSnapShot, Credential[Staking]] =
    Focus[StakePoolSnapShot](_.accountId)

/** `SnapShot` (`State/SnapShots.hs:273-282` (cardano-ledger f649f975), encoding `290-296`:
  * `array(2)[activeStake, pools]`). The pinned shape holds the delegations inside the active stake
  * and the pools as a map of [[StakePoolSnapShot]]; the older `[stake, delegations, pools]` shape
  * is decode-only (`SnapShots.hs:310-325`). `ssTotalActiveStake` is not encoded and is
  * [[ActiveStake.total]] here.
  */
final case class SnapShot(
    activeStake: ActiveStake,
    pools: SortedMap[KeyHash[StakePool], StakePoolSnapShot]
) derives Eq,
      Show,
      Diff:
  /** Share the derived distribution for this immutable snapshot. The reference retains it with
    * mark/set snapshots (9df9f98c `State/SnapShots.hs:444-459, 495-505`) or the enclosing mark
    * field (f649f975 `:341-347`).
    */
  lazy val poolDistr: PoolDistr = PoolDistr.calculate(this)

object SnapShot:
  /** `emptySnapShot` (`State/SnapShots.hs:390-391`, cardano-ledger f649f975). */
  val empty: SnapShot = SnapShot(ActiveStake.empty, Sorted.empty)

  val activeStake: Lens[SnapShot, ActiveStake] = Focus[SnapShot](_.activeStake)
  val pools: Lens[SnapShot, SortedMap[KeyHash[StakePool], StakePoolSnapShot]] =
    Focus[SnapShot](_.pools)

  extension (s: SnapShot)
    /** `ssTotalActiveStake`, derived (`mkSnapShot`, `State/SnapShots.hs:397-403`, cardano-ledger
      * f649f975).
      */
    def totalActiveStake: NonZero[Coin] = s.activeStake.total

/** `IndividualPoolStake` (`State/PoolDistr.hs:54-62`, encoding `70-77`: `array(3)`): the stake of
  * one pool, as a ratio of the total and as an amount, and the hash of its VRF key. The Leios build
  * also retains its voting key (cardano-ledger cf400247 `State/PoolDistr.hs:65-75`), its
  * verification key alone (`LeiosVerificationKey ProvenPossession`, uncompressed), without the
  * epoch at which it was registered.
  */
final case class IndividualPoolStake(
    stake: Rational,
    totalPoolStake: CompactCoin,
    vrf: VRFVerKeyHash,
    blsKey: Option[Bytes] = None
) derives Eq,
      Show,
      Diff

object IndividualPoolStake:
  val stake: Lens[IndividualPoolStake, Rational] = Focus[IndividualPoolStake](_.stake)
  val totalPoolStake: Lens[IndividualPoolStake, CompactCoin] =
    Focus[IndividualPoolStake](_.totalPoolStake)
  val vrf: Lens[IndividualPoolStake, VRFVerKeyHash] = Focus[IndividualPoolStake](_.vrf)
  val blsKey: Lens[IndividualPoolStake, Option[Bytes]] = Focus[IndividualPoolStake](_.blsKey)

/** `PoolDistr` (`State/PoolDistr.hs:98-104` (cardano-ledger f649f975), encoding `117-122`:
  * `array(2)[distribution, total]`).
  */
final case class PoolDistr(
    distribution: SortedMap[KeyHash[StakePool], IndividualPoolStake],
    totalActiveStake: NonZero[Coin]
) derives Eq,
      Show,
      Diff

object PoolDistr:
  /** `def` (`State/PoolDistr.hs:108-109`, cardano-ledger f649f975). */
  val empty: PoolDistr = PoolDistr(Sorted.empty, Coin.oneNonZero)

  val distribution: Lens[PoolDistr, SortedMap[KeyHash[StakePool], IndividualPoolStake]] =
    Focus[PoolDistr](_.distribution)
  val totalActiveStake: Lens[PoolDistr, NonZero[Coin]] = Focus[PoolDistr](_.totalActiveStake)

  /** `calculatePoolDistr` (`State/SnapShots.hs:446-465`, cardano-ledger f649f975): the pools of the
    * snapshot that have at least one delegator, with their stake and VRF key, over the snapshot's
    * total.
    */
  def of(snapshot: SnapShot): PoolDistr = snapshot.poolDistr

  private[state] def calculate(snapshot: SnapShot): PoolDistr =
    PoolDistr(
      Sorted.map(snapshot.pools.iterator.collect {
        case (id, p) if !p.numDelegators.isZero =>
          val key = p.blsKey.held.map(_.key)
          id -> IndividualPoolStake(p.stakeRatio, p.stake, p.vrf, key)
      }),
      snapshot.totalActiveStake
    )

/** `LeiosSeat` (cardano-base 3446787a `cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:181-189`,
  * encoding cardano-ledger cf400247 `Binary/Encoding/EncCBOR.hs:496-500`: `array(2)`): a seat of a
  * Leios voting committee, its weight and, if it has one, its BLS12-381 MinSig verification key
  * (`LeiosVerificationKey ProvenPossession`, 192 bytes, uncompressed).
  */
final case class LeiosSeat(weight: Rational, verificationKey: Option[Bytes]) derives Eq, Show, Diff

/** `LeiosCommittee` (cardano-base c1e1ed8d `Leios.hs:140`, encoding 9df9f98c `EncCBOR.hs:493-496`:
  * the list of the seats): the voting committee of an epoch, seats in order. Empty before Dijkstra.
  */
final case class LeiosCommittee(seats: Vector[LeiosSeat]) derives Eq, Show, Diff

object LeiosCommittee:
  /** `emptyLeiosCommittee` (9df9f98c `State/LeiosCommittee.hs:39-41`). */
  val empty: LeiosCommittee = LeiosCommittee(Vector.empty)

/** `SnapShots` (`State/SnapShots.hs:341-347` (cardano-ledger f649f975), encoding `355-362`:
  * `array(4)[mark, set, go, fee]`). Haskell also holds `ssStakeMarkPoolDistr`, lazily, and does not
  * encode it; here it is [[SnapShots.markPoolDistr]]. What the Leios layout adds is in
  * [[SnapShots.Layout]].
  */
final case class SnapShots(
    mark: SnapShot,
    set: SnapShot,
    go: SnapShot,
    fee: Coin,
    layout: SnapShots.Layout
) derives Eq,
      Show,
      Diff

object SnapShots:
  /** The snapshots by layout. The 11.1 layout writes the three snapshots bare. The Leios layout
    * (cardano-ledger 9df9f98c `State/SnapShots.hs:386-582`) wraps them: the mark snapshot as
    * `MarkSnapShot [snapshot, epoch, committee size, maximum key age]`, the epoch at whose start it
    * was taken and the parameters its committee is selected with (`Word16`, `EpochInterval`, both
    * zero before Dijkstra); the set snapshot as `SetSnapShot [snapshot, committee]`, the Leios
    * committee of the epoch it is the leader-election distribution of; the go snapshot as
    * `GoSnapShot [snapshot]`. The pool distributions and the mark snapshot's committee are derived
    * there and not written (`:414-432`, `:485-505`).
    */
  enum Layout extends LayoutPart derives Eq, Show, Diff:
    case Node11_1
    case Leios(
        markEpoch: EpochNo,
        markCommitteeSize: BigInt,
        markMaxKeyAge: BigInt,
        setCommittee: LeiosCommittee
    ) extends Layout, CommitteeLayout

    /** The 11.2 layout (cardano-ledger 29a7d656 `State/SnapShots.hs:378-560`, the same code as
      * 29a7d656): the mark snapshot as `MarkSnapShot [snapshot, epoch, committee size]`, the set
      * snapshot as `SetSnapShot [snapshot, committee]`, the go snapshot as `GoSnapShot [snapshot]`.
      * Before Dijkstra the committee size is zero and the committee empty (the size is a Dijkstra
      * parameter), so this build holds only the mark's epoch; a state with another size or a seat
      * is refused when it is read.
      */
    case Node11_2(markEpoch: EpochNo)

    /** The 12.0 layout: the Leios layout's parts, encoded as they are there (cardano-ledger
      * 48bf9494 `State/SnapShots.hs:417-422, 489-495, 580-582`).
      */
    case Node12(
        markEpoch: EpochNo,
        markCommitteeSize: BigInt,
        markMaxKeyAge: BigInt,
        setCommittee: LeiosCommittee
    ) extends Layout, CommitteeLayout

    def stateLayout: StateLayout = this match
      case Node11_1           => StateLayout.Node11_1
      case Leios(_, _, _, _)  => StateLayout.Leios
      case Node11_2(_)        => StateLayout.Node11_2
      case Node12(_, _, _, _) => StateLayout.Node12

  /** The layouts whose snapshots hold a Leios committee, and the parameters the next one is
    * selected with.
    */
  sealed trait CommitteeLayout:
    def markEpoch: EpochNo
    def markCommitteeSize: BigInt
    def markMaxKeyAge: BigInt
    def setCommittee: LeiosCommittee

    /** The part of the same layout with other contents. */
    def having(
        markEpoch: EpochNo,
        markCommitteeSize: BigInt,
        markMaxKeyAge: BigInt,
        setCommittee: LeiosCommittee
    ): Layout & CommitteeLayout = this match
      case _: Layout.Leios =>
        new Layout.Leios(markEpoch, markCommitteeSize, markMaxKeyAge, setCommittee)
      case _: Layout.Node12 =>
        new Layout.Node12(markEpoch, markCommitteeSize, markMaxKeyAge, setCommittee)

    def seating(committee: LeiosCommittee): Layout & CommitteeLayout =
      having(markEpoch, markCommitteeSize, markMaxKeyAge, committee)

  /** `emptySnapShots` (`State/SnapShots.hs:393-395`, cardano-ledger f649f975), in the 11.1 layout.
    */
  val empty: SnapShots =
    SnapShots(SnapShot.empty, SnapShot.empty, SnapShot.empty, Coin.zero, Layout.Node11_1)

  /** `emptySnapShots` in `layout`. In the Leios layout (9df9f98c `State/SnapShots.hs:611-617`) the
    * mark is taken at epoch zero with a committee size and a key age of zero, so the set snapshot's
    * committee, selected from no pool, is empty.
    */
  def emptyOf(layout: StateLayout): SnapShots = layout match
    case StateLayout.Node11_1 => empty
    case StateLayout.Leios =>
      empty.copy(layout =
        Layout.Leios(EpochNo.fromUnsigned(0), BigInt(0), BigInt(0), LeiosCommittee.empty)
      )
    case StateLayout.Node11_2 =>
      empty.copy(layout = Layout.Node11_2(EpochNo.fromUnsigned(0)))
    case StateLayout.Node12 =>
      empty.copy(layout =
        Layout.Node12(EpochNo.fromUnsigned(0), BigInt(0), BigInt(0), LeiosCommittee.empty)
      )

  val mark: Lens[SnapShots, SnapShot] = Focus[SnapShots](_.mark)
  val set: Lens[SnapShots, SnapShot] = Focus[SnapShots](_.set)
  val go: Lens[SnapShots, SnapShot] = Focus[SnapShots](_.go)
  val fee: Lens[SnapShots, Coin] = Focus[SnapShots](_.fee)
  val layout: Lens[SnapShots, Layout] = Focus[SnapShots](_.layout)

  extension (s: SnapShots)
    /** `ssStakeMarkPoolDistr`, derived (`decSharePlusCBOR`, `State/SnapShots.hs:374`,
      * cardano-ledger f649f975).
      */
    def markPoolDistr: PoolDistr = PoolDistr.of(s.mark)
