// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.Order
import cats.syntax.bifunctor.*
import cats.syntax.traverse.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational, Value}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.{
  Arr,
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

/** `StakePoolSnapShot` without the voting key: the ten fields of the 11.1 layout, in their order.
  */
private[state] final case class StakePoolSnapShot11(
    stake: CompactCoin,
    stakeRatio: Rational,
    selfDelegatedOwners: SortedSet[KeyHash[Staking]],
    selfDelegatedOwnersStake: Coin,
    vrf: VRFVerKeyHash,
    pledge: Coin,
    cost: Coin,
    margin: Rational,
    numDelegators: Word64,
    accountId: Credential[Staking]
)

private[state] final case class IndividualPoolStake11(
    stake: Rational,
    totalPoolStake: CompactCoin,
    vrf: VRFVerKeyHash
)

/** `SnapShots` without the Leios fields: the four of the 11.1 layout. */
private[state] final case class SnapShots11(mark: SnapShot, set: SnapShot, go: SnapShot, fee: Coin)

/** The stake snapshots and the pool distribution (`State/SnapShots.hs`, `State/Stake.hs` and
  * `State/PoolDistr.hs` of `cardano-ledger-core`, the pinned shape of 11.1.3).
  */
trait SnapshotCodecs extends GovStateCodecs:
  /** `StakeWithDelegation` (`Stake.hs:116-117`, cardano-ledger f649f975): `[stake, pool]`, the
    * stake not zero.
    */
  given stakeWithDelegation: Codec[StakeWithDelegation] = Record.auto[StakeWithDelegation]

  /** `ActiveStake` (`Stake.hs:146-148` (cardano-ledger f649f975), a newtype over the map). */
  given activeStake(using ProtVer): Codec[ActiveStake] =
    vMapOf(credential[Staking], stakeWithDelegation).imap(ActiveStake(_))(_.entries)

  /** The maps the reference holds as a `VMap`: those of a stake snapshot, in either form, and four
    * of the reward update ([[RewardCodecs]]). 12.0.0's `decodeVMap` refuses a repeated key at every
    * decoder version (`Decoding/Decoder.hs:868-877`, cardano-ledger 48bf9494), so the 12.0 layout
    * reads them as [[mapOf]] does from version 9; the other layouts read them at their own version,
    * below which the last entry wins.
    */
  protected def vMapOf[K: Order, V](key: Codec[K], value: Codec[V])(using
      ProtVer
  ): Codec[SortedMap[K, V]] = stateLayout match
    case StateLayout.Node12 =>
      mapOf(key, value)(using summon[Order[K]], Versions.eraLow(ShelleyBasedEra.SConway))
    case StateLayout.Node11_1 | StateLayout.Node11_2 | StateLayout.Leios => mapOf(key, value)

  /** The `Int` count of delegators (`SnapShots.hs:175`, cardano-ledger f649f975): a non-negative
    * number below 2^63, as the mirror keeps it in a word.
    */
  private val delegatorCount: Codec[Word64] =
    Codec.uintBig(BigInt(Long.MaxValue)).imap(n => Word64.fromUnsigned(n.toLong))(w => w.toBigInt)

  /** `StakePoolSnapShot` (`SnapShots.hs:239-252`): ten fields, the ratio a plain `Rational`. The
    * Leios layout writes eleven, the voting key after the VRF key hash (cardano-ledger 9df9f98c
    * `State/SnapShots.hs:280-315`).
    */
  given stakePoolSnapShot(using ProtVer): Codec[StakePoolSnapShot] = stateLayout match
    case StateLayout.Node11_1 =>
      val record = Record.of[StakePoolSnapShot11](
        (
          compactCoin,
          ratio,
          setOf(keyHash[Staking]),
          coin,
          vrfVerKeyHash,
          coin,
          coin,
          unitIntervalAt,
          delegatorCount,
          credential[Staking]
        )
      )
      new Codec[StakePoolSnapShot]:
        def decode(n: Node): Decoded[StakePoolSnapShot] = record.decode(n).map { p =>
          StakePoolSnapShot(
            p.stake,
            p.stakeRatio,
            p.selfDelegatedOwners,
            p.selfDelegatedOwnersStake,
            p.vrf,
            PoolBlsKey.Node11_1,
            p.pledge,
            p.cost,
            p.margin,
            p.numDelegators,
            p.accountId
          )
        }
        private def view(p: StakePoolSnapShot): StakePoolSnapShot11 =
          StakePoolSnapShot11(
            p.stake,
            p.stakeRatio,
            p.selfDelegatedOwners,
            p.selfDelegatedOwnersStake,
            p.vrf,
            p.pledge,
            p.cost,
            p.margin,
            p.numDelegators,
            p.accountId
          )
        def encode(a: StakePoolSnapShot, out: Writer): Unit = record.encode(view(a), out)
        override def check(a: StakePoolSnapShot): Option[ConstraintViolation] =
          ofThisLayout("StakePoolSnapShot", a.blsKey)
            .map(_.at("blsKey"))
            .orElse(record.check(view(a)))
    case StateLayout.Leios | StateLayout.Node12 =>
      Record.of[StakePoolSnapShot](
        (
          compactCoin,
          ratio,
          setOf(keyHash[Staking]),
          coin,
          vrfVerKeyHash,
          leiosPoolBlsKey,
          coin,
          coin,
          unitIntervalAt,
          delegatorCount,
          credential[Staking]
        )
      )
    // cardano-ledger 29a7d656 `State/SnapShots.hs:184-208, 280-294`: the Leios layout's eleven
    // fields, the key's place held only empty
    case StateLayout.Node11_2 =>
      Record.of[StakePoolSnapShot](
        (
          compactCoin,
          ratio,
          setOf(keyHash[Staking]),
          coin,
          vrfVerKeyHash,
          node11_2PoolBlsKey,
          coin,
          coin,
          unitIntervalAt,
          delegatorCount,
          credential[Staking]
        )
      )

  /** `SnapShot` (`SnapShots.hs:290-296`): `[active stake, pools]`. The older three-field shape
    * (`SnapShots.hs:310-325`, cardano-ledger f649f975) is read in the 12.0 layout only
    * ([[node12SnapShot]]).
    */
  given snapShot(using ProtVer): Codec[SnapShot] =
    val pools = vMapOf(keyHash[StakePool], stakePoolSnapShot)
    val record = Record.of[SnapShot]((activeStake, pools))
    stateLayout match
      case StateLayout.Node12 => node12SnapShot(record, pools)
      case StateLayout.Node11_1 | StateLayout.Node11_2 | StateLayout.Leios => record

  /** `SnapShot` as 12.0.0 reads it (`State/SnapShots.hs:344-372`, cardano-ledger 48bf9494): its
    * length is read with `decodeListLen`, so the list is definite, of two fields or of the older
    * three, `[stake, delegations, pools]`, which it turns into the first: the stake of each
    * credential that has a delegation, with that delegation; stake without one and delegations
    * without stake are dropped. It writes two (`:336-342`), as `record` does.
    *
    * A delegated stake of zero is refused: the reference keeps it as a `NonZero` unchecked
    * (`unsafeNonZero`, `:367`), which it then writes in the two-field form and does not read back.
    */
  private def node12SnapShot(
      record: Codec[SnapShot],
      pools: Codec[SortedMap[KeyHash[StakePool], StakePoolSnapShot]]
  )(using ProtVer): Codec[SnapShot] = new Codec[SnapShot]:
    private val stake = vMapOf(credential[Staking], compactCoin)
    private val delegations = vMapOf(credential[Staking], keyHash[StakePool])

    private def delegated(
        n: Node,
        held: SortedMap[Credential[Staking], CompactCoin],
        to: SortedMap[Credential[Staking], KeyHash[StakePool]]
    ): Decoded[ActiveStake] =
      held.toVector
        .flatMap((c, amount) => to.get(c).map((c, amount, _)))
        .traverse((c, amount, pool) =>
          NonZero.from(amount).map(some => c -> StakeWithDelegation(some, pool))
        )
        .bimap(e => DecodeError.at(n, Kind.Domain(e)), rows => ActiveStake(Sorted.map(rows)))

    // an indefinite list is refused by its head, before a field is read, as `decodeListLen` does
    def decode(n: Node): Decoded[SnapShot] =
      if n.isIndefinite && n.items.nonEmpty then
        Left(DecodeError.at(n, Kind.TypeMismatch("definite array", "indefinite array")))
      else fields(n)

    private def fields(n: Node): Decoded[SnapShot] = n.value match
      case Value.Arr(Vector(_, _)) => record.decode(n)
      case Value.Arr(Vector(held, to, ps)) =>
        for
          amounts <- stake.decode(held).at("stake")
          byCredential <- delegations.decode(to).at("delegations")
          active <- delegated(held, amounts, byCredential).at("stake")
          byPool <- pools.decode(ps).at("pools")
        yield SnapShot(active, byPool)
      case Value.Arr(xs) =>
        Left(DecodeError.at(n, Kind.BadArity(DecodeError.Arity.OneOf(2, 3), xs.size)))
      case _ => Left(Codec.mismatch("array", n))

    def encode(a: SnapShot, out: Writer): Unit = record.encode(a, out)
    override def check(a: SnapShot): Option[ConstraintViolation] = record.check(a)

  /** `LeiosSeat` (cardano-ledger cf400247 `Binary/Encoding/EncCBOR.hs:496-500`,
    * `Binary/Decoding/DecCBOR.hs:743-744`): `[weight, verification key]`, the weight a `Rational`,
    * the key a `StrictMaybe`, uncompressed ([[CertStateCodecs.blsVerificationKey]]).
    */
  given leiosSeat(using ProtVer): Codec[LeiosSeat] =
    Record.of[LeiosSeat]((ratio, strictMaybe(blsVerificationKey)))

  /** `LeiosCommittee` (cf400247 `EncCBOR.hs:502-505`, `DecCBOR.hs:746-747`): the list of the seats,
    * in order (`encodeList`: definite up to 23, indefinite past; either read).
    */
  given leiosCommittee(using ProtVer): Codec[LeiosCommittee] =
    seqOf(leiosSeat).imap(LeiosCommittee(_))(_.seats)

  /** `SnapShots` (`SnapShots.hs:355-362`): `[mark, set, go, fee]`; the pool distribution of the
    * mark snapshot is not written, the mirror derives it. The Leios layout wraps the snapshots
    * (cardano-ledger 9df9f98c `State/SnapShots.hs:414-432, 485-505, 525-536, 576-594`): mark as
    * `[snapshot, epoch, committee size, maximum key age]`, set as `[snapshot, committee]`, go as
    * `[snapshot]`; the fee is fourth in both.
    */
  given snapShots(using ProtVer): Codec[SnapShots] = stateLayout match
    case StateLayout.Node11_1 =>
      val record = Record.auto[SnapShots11]
      new Codec[SnapShots]:
        def decode(n: Node): Decoded[SnapShots] =
          record
            .decode(n)
            .map(s => SnapShots(s.mark, s.set, s.go, s.fee, SnapShots.Layout.Node11_1))
        private def view(s: SnapShots): SnapShots11 = SnapShots11(s.mark, s.set, s.go, s.fee)
        def encode(a: SnapShots, out: Writer): Unit = record.encode(view(a), out)
        override def check(a: SnapShots): Option[ConstraintViolation] =
          ofThisLayout("SnapShots", a.layout).map(_.at("layout")).orElse(record.check(view(a)))
    case StateLayout.Leios    => leiosSnapShots(SnapShots.Layout.Leios(_, _, _, _))
    case StateLayout.Node12   => leiosSnapShots(SnapShots.Layout.Node12(_, _, _, _))
    case StateLayout.Node11_2 => node11_2SnapShots

  /** `SnapShots` of the 11.2 layout (cardano-ledger 29a7d656 `State/SnapShots.hs:378-560`, the
    * Leios layout's code before the maximum key age was added): `[mark [snapshot, epoch, committee
    * size], set [snapshot, committee], go [snapshot], fee]`. The build holds the committee only
    * empty: a size other than zero or a seat is refused ([[DijkstraNotYet.LeiosCommittee]]).
    */
  private def node11_2SnapShots(using ProtVer): Codec[SnapShots] = new Codec[SnapShots]:
    private val snap = snapShot

    /** The mark snapshot's committee size, `Word16`: zero, or refused. */
    private def noCommitteeSize(n: Node): Decoded[Unit] =
      word16
        .decode(n)
        .flatMap(size =>
          Either.cond(size == 0, (), DecodeError.at(n, Kind.Domain(DijkstraNotYet.LeiosCommittee)))
        )

    /** The set snapshot's committee, a list of seats: empty, or refused unread. */
    private def noCommittee(n: Node): Decoded[Unit] = n.value match
      case Value.Arr(xs) if xs.isEmpty => Right(())
      case Value.Arr(_) => Left(DecodeError.at(n, Kind.Domain(DijkstraNotYet.LeiosCommittee)))
      case _            => Left(Codec.mismatch("array", n))

    def decode(n: Node): Decoded[SnapShots] =
      Arr.exact(n, 4).flatMap { xs =>
        for
          mark <- Arr
            .exact(xs(0), 3)
            .flatMap(ms =>
              for
                s <- snap.decode(ms(0)).at("snapShot")
                e <- epochNo.decode(ms(1)).at("epochNo")
                _ <- noCommitteeSize(ms(2)).at("leiosCommitteeSize")
              yield (s, e)
            )
            .at("mark")
          set <- Arr
            .exact(xs(1), 2)
            .flatMap(ss =>
              for
                s <- snap.decode(ss(0)).at("snapShot")
                _ <- noCommittee(ss(1)).at("leiosCommittee")
              yield s
            )
            .at("set")
          go <- Arr.exact(xs(2), 1).flatMap(gs => snap.decode(gs(0)).at("snapShot")).at("go")
          fee <- coin.decode(xs(3)).at("fee")
        yield SnapShots(mark._1, set, go, fee, SnapShots.Layout.Node11_2(mark._2))
      }

    def encode(a: SnapShots, out: Writer): Unit = a.layout match
      case SnapShots.Layout.Node11_2(epoch) =>
        out.arrayHead(4)
        out.arrayHead(3)
        snap.encode(a.mark, out)
        epochNo.encode(epoch, out)
        word16.encode(0, out)
        out.arrayHead(2)
        snap.encode(a.set, out)
        out.arrayHead(0)
        out.arrayHead(1)
        snap.encode(a.go, out)
        coin.encode(a.fee, out)
      case SnapShots.Layout.Node11_1 | _: SnapShots.CommitteeLayout =>
        () // refused by `check`

    override def check(a: SnapShots): Option[ConstraintViolation] = a.layout match
      case SnapShots.Layout.Node11_2(epoch) =>
        snap
          .check(a.mark)
          .map(_.at("mark"))
          .orElse(epochNo.check(epoch).map(_.at("mark")))
          .orElse(snap.check(a.set).map(_.at("set")))
          .orElse(snap.check(a.go).map(_.at("go")))
          .orElse(coin.check(a.fee).map(_.at("fee")))
      case SnapShots.Layout.Node11_1 | _: SnapShots.CommitteeLayout =>
        ofThisLayout("SnapShots", a.layout).map(_.at("layout"))

  /** `SnapShots` of the Leios layout, and of the 12.0 layout, which has its parts
    * (`State/SnapShots.hs:417-422, 489-495, 580-582`, cardano-ledger 48bf9494).
    */
  private def leiosSnapShots(
      part: (EpochNo, BigInt, BigInt, LeiosCommittee) => SnapShots.Layout
  )(using ProtVer): Codec[SnapShots] = new Codec[SnapShots]:
    private val snap = snapShot
    private val committee = leiosCommittee

    def decode(n: Node): Decoded[SnapShots] =
      Arr.exact(n, 4).flatMap { xs =>
        for
          mark <- Arr
            .exact(xs(0), 4)
            .flatMap(ms =>
              for
                s <- snap.decode(ms(0)).at("snapShot")
                e <- epochNo.decode(ms(1)).at("epochNo")
                size <- word16.decode(ms(2)).at("leiosCommitteeSize")
                age <- word32.decode(ms(3)).at("leiosMaxKeyAge")
              yield (s, e, size, age)
            )
            .at("mark")
          set <- Arr
            .exact(xs(1), 2)
            .flatMap(ss =>
              for
                s <- snap.decode(ss(0)).at("snapShot")
                c <- committee.decode(ss(1)).at("leiosCommittee")
              yield (s, c)
            )
            .at("set")
          go <- Arr.exact(xs(2), 1).flatMap(gs => snap.decode(gs(0)).at("snapShot")).at("go")
          fee <- coin.decode(xs(3)).at("fee")
        yield SnapShots(
          mark._1,
          set._1,
          go,
          fee,
          part(mark._2, mark._3, mark._4, set._2)
        )
      }

    def encode(a: SnapShots, out: Writer): Unit = a.layout match
      case l: SnapShots.CommitteeLayout =>
        out.arrayHead(4)
        out.arrayHead(4)
        snap.encode(a.mark, out)
        epochNo.encode(l.markEpoch, out)
        word16.encode(l.markCommitteeSize, out)
        word32.encode(l.markMaxKeyAge, out)
        out.arrayHead(2)
        snap.encode(a.set, out)
        committee.encode(l.setCommittee, out)
        out.arrayHead(1)
        snap.encode(a.go, out)
        coin.encode(a.fee, out)
      case SnapShots.Layout.Node11_1 | SnapShots.Layout.Node11_2(_) => () // refused by `check`

    override def check(a: SnapShots): Option[ConstraintViolation] = a.layout match
      case l: SnapShots.CommitteeLayout =>
        ofThisLayout("SnapShots", l)
          .map(_.at("layout"))
          .orElse(snap.check(a.mark).map(_.at("mark")))
          .orElse(epochNo.check(l.markEpoch).map(_.at("mark")))
          .orElse(word16.check(l.markCommitteeSize).map(_.at("leiosCommitteeSize")))
          .orElse(word32.check(l.markMaxKeyAge).map(_.at("leiosMaxKeyAge")))
          .orElse(snap.check(a.set).map(_.at("set")))
          .orElse(committee.check(l.setCommittee).map(_.at("leiosCommittee")))
          .orElse(snap.check(a.go).map(_.at("go")))
          .orElse(coin.check(a.fee).map(_.at("fee")))
      case SnapShots.Layout.Node11_1 | SnapShots.Layout.Node11_2(_) =>
        ofThisLayout("SnapShots", a.layout).map(_.at("layout"))

  /** `IndividualPoolStake` (`PoolDistr.hs:70-77`, cardano-ledger f649f975): `[ratio of the total,
    * stake, VRF key hash]`; the Leios layout adds a fourth item when the pool has a voting key, its
    * verification key alone as a `StrictMaybe` (cardano-ledger cf400247
    * `State/PoolDistr.hs:86-98`).
    */
  given individualPoolStake(using ProtVer): Codec[IndividualPoolStake] =
    val record = Record.of[IndividualPoolStake11]((ratio, compactCoin, vrfVerKeyHash))
    new Codec[IndividualPoolStake]:
      private val key = strictMaybe(blsVerificationKey)
      private val noKey = emptyStrictMaybe(DijkstraNotYet.BlsKey)
      def decode(n: Node): Decoded[IndividualPoolStake] = stateLayout match
        // no record of a 12.0 state holds an `IndividualPoolStake`; its query replies do, their key
        // in a form of its own (`[key, epoch]`), which belongs to the queries
        case StateLayout.Node11_1 | StateLayout.Node12 =>
          record.decode(n).map(p => IndividualPoolStake(p.stake, p.totalPoolStake, p.vrf))
        // cardano-ledger 29a7d656 `State/PoolDistr.hs:84-117`: three items, or a fourth
        // `StrictMaybe BlsKey`, definite or indefinite; the build holds no key, so a present fourth
        // is refused and an empty one read as three
        case StateLayout.Node11_2 =>
          Arr.between(n, 3, 4).flatMap { xs =>
            for
              stake <- ratio.decode(xs(0)).at("stake")
              total <- compactCoin.decode(xs(1)).at("totalPoolStake")
              vrf <- vrfVerKeyHash.decode(xs(2)).at("vrf")
              _ <- xs.lift(3).traverse(noKey.decode).at("blsKey")
            yield IndividualPoolStake(stake, total, vrf, None)
          }
        case StateLayout.Leios =>
          Arr.between(n, 3, 4).flatMap { xs =>
            for
              stake <- ratio.decode(xs(0)).at("stake")
              total <- compactCoin.decode(xs(1)).at("totalPoolStake")
              vrf <- vrfVerKeyHash.decode(xs(2)).at("vrf")
              bls <- xs.lift(3).fold[Decoded[Option[Bytes]]](Right(None))(key.decode)
            yield IndividualPoolStake(stake, total, vrf, bls)
          }
      private val writesKey = stateLayout match
        case StateLayout.Leios                                                => true
        case StateLayout.Node11_1 | StateLayout.Node11_2 | StateLayout.Node12 => false
      def encode(a: IndividualPoolStake, out: Writer): Unit =
        out.arrayHead(if writesKey && a.blsKey.nonEmpty then 4 else 3)
        ratio.encode(a.stake, out)
        compactCoin.encode(a.totalPoolStake, out)
        vrfVerKeyHash.encode(a.vrf, out)
        if writesKey && a.blsKey.nonEmpty then key.encode(a.blsKey, out)
      override def check(a: IndividualPoolStake): Option[ConstraintViolation] =
        val fields = record.check(IndividualPoolStake11(a.stake, a.totalPoolStake, a.vrf))
        fields.orElse(stateLayout match
          case StateLayout.Node11_1 =>
            Option.when(a.blsKey.nonEmpty)(
              ConstraintViolation(
                "IndividualPoolStake",
                "no voting key in the 11.1 layout",
                "voting key present"
              )
            )
          case StateLayout.Leios => key.check(a.blsKey).map(_.at("blsKey"))
          case StateLayout.Node12 =>
            Option.when(a.blsKey.nonEmpty)(
              ConstraintViolation(
                "IndividualPoolStake",
                "no voting key in a record of the 12.0 layout",
                "voting key present"
              )
            )
          case StateLayout.Node11_2 =>
            Option.when(a.blsKey.nonEmpty)(
              ConstraintViolation(
                "IndividualPoolStake",
                "no voting key in the 11.2 layout before Dijkstra",
                "voting key present"
              )
            ))

  /** `PoolDistr` (`PoolDistr.hs:117-122`, cardano-ledger f649f975): `[distribution, total active
    * stake]`.
    */
  given poolDistr(using ProtVer): Codec[PoolDistr] =
    Record.of[PoolDistr](
      (mapOf(keyHash[StakePool], individualPoolStake), nonZero[Coin])
    )
