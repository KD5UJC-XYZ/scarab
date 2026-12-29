// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}

/** The pools a mark snapshot's Leios committee is selected from (`leiosCandidates`): every pool of
  * the snapshot in the Leios build (cardano-ledger 9df9f98c `State/SnapShots.hs:630-636`), and the
  * pools of its pool distribution, those with a delegator, in 12.0 (cardano-ledger 48bf9494
  * `State/SnapShots.hs:470, 634-645, 689-704`).
  */
class LeiosCommitteeCandidatesSuite extends FunSuite:
  private def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)
  private def bytes(size: Int, n: Int): Bytes = Bytes(Vector.fill(size)(n.toByte))
  private val markEpoch = EpochNo.fromUnsigned(5L)

  private def key(n: Int): Bytes = bytes(192, n)

  /** Pool `n` with `stake` lovelace of a hundred, `delegators` delegators and the voting key `n`.
    */
  private def pool(n: Int, stake: Long, delegators: Long)(
      layout: Option[BlsKeyState] => PoolBlsKey
  ): (KeyHash[StakePool], StakePoolSnapShot) =
    right(KeyHash.fromBytes[StakePool](bytes(28, n))) -> StakePoolSnapShot(
      stake = CompactCoin.fromUnsigned(stake),
      stakeRatio = Rational(stake, 100),
      selfDelegatedOwners = Sorted.emptySet,
      selfDelegatedOwnersStake = Coin.zero,
      vrf = right(VRFVerKeyHash.fromBytes(bytes(32, n))),
      blsKey = layout(Some(BlsKeyState(key(n), markEpoch))),
      pledge = Coin.zero,
      cost = Coin.zero,
      margin = Rational.zero,
      numDelegators = Word64.fromUnsigned(delegators),
      accountId = Credential.KeyHashObj(right(KeyHash.fromBytes[Staking](bytes(28, n))))
    )

  /** Pool 1 has no delegator, pools 2 and 4 have stake, and pool 3 a delegator without stake. */
  private def mark(layout: Option[BlsKeyState] => PoolBlsKey): SnapShot =
    SnapShot.empty.copy(pools =
      Sorted.map(
        List(
          pool(1, 0, 0)(layout),
          pool(2, 40, 1)(layout),
          pool(3, 0, 2)(layout),
          pool(4, 60, 1)(layout)
        )
      )
    )

  private def leios(size: Int): SnapShots.CommitteeLayout =
    new SnapShots.Layout.Leios(markEpoch, size, 10, LeiosCommittee.empty)
  private def node12(size: Int): SnapShots.CommitteeLayout =
    new SnapShots.Layout.Node12(markEpoch, size, 10, LeiosCommittee.empty)

  private def seated(mark: SnapShot, layout: SnapShots.CommitteeLayout): Vector[Option[Bytes]] =
    right(LeiosCommitteeSelection.ofMark(mark, layout)).seats.map(_.verificationKey)

  test("12.0 seats no pool without a delegator; the Leios build seats it") {
    assertEquals(
      seated(mark(PoolBlsKey.Leios(_)), leios(4)),
      Vector(4, 2, 1, 3).map(n => Some(key(n)))
    )
    // a pool whose delegators hold no stake is still a candidate
    assertEquals(
      seated(mark(PoolBlsKey.Node12(_)), node12(4)),
      Vector(4, 2, 3).map(n => Some(key(n)))
    )
  }

  test("12.0 gives the seat of a pool without a delegator to the next candidate") {
    assertEquals(
      seated(mark(PoolBlsKey.Leios(_)), leios(3)),
      Vector(4, 2, 1).map(n => Some(key(n)))
    )
    assertEquals(
      seated(mark(PoolBlsKey.Node12(_)), node12(3)),
      Vector(4, 2, 3).map(n => Some(key(n)))
    )
  }

  test("the candidates are the pools of the mark's pool distribution") {
    val snapshot = mark(PoolBlsKey.Node12(_))
    assertEquals(
      right(LeiosCommitteeSelection.ofMark(snapshot, node12(4))).seats.size,
      PoolDistr.of(snapshot).distribution.size
    )
  }

  test("a snapshot of pools nobody delegates to has an empty committee in 12.0") {
    val lone = SnapShot.empty.copy(pools = Sorted.map(List(pool(1, 0, 0)(PoolBlsKey.Node12(_)))))
    assertEquals(seated(lone, node12(2)), Vector.empty)
  }

  test("a committee of no seats does not look at its candidates") {
    // `selectLeiosCommittee _ _ 0 _` (`State/Leios.hs:92-95`, cardano-ledger 48bf9494)
    val none = right(LeiosCommitteeSize.fromBigInt(0))
    assertEquals(
      LeiosCommitteeSelection
        .select(markEpoch, EpochInterval.one, none, fail("the candidates were evaluated")),
      Right(LeiosCommittee.empty)
    )
  }
