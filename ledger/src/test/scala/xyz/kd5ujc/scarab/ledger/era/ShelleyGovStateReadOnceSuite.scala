// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.ProtocolParams
import xyz.kd5ujc.scarab.ledger.state.{
  FuturePParams as StoredFuturePParams,
  Shelley,
  ShelleyGovState as StoredShelleyGovState,
  Sorted
}

/** The node's record of Shelley's governance state read with parameters read before
  * ([[ShelleyGovStateRecord.fromStored]] with `known`, #85): their reading is taken only for a
  * record that is the very record they were read from, and the record reads as it reads without
  * them, whichever record they were read from and whether or not the record's parameters read.
  */
class ShelleyGovStateReadOnceSuite extends FunSuite:
  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private val current: ProtocolParams = ProtocolParams.empty.copy(
    minFeeA = 44,
    minFeeB = 155381,
    maxBlockBodySize = 65536,
    maxTxSize = 16384,
    maxBlockHeaderSize = 1100,
    keyDeposit = 2000000,
    poolDeposit = 500000000,
    eMax = 18,
    nOpt = 150,
    a0 = Rational(3, 10),
    rho = Rational(3, 1000),
    tau = Rational(1, 5),
    protocolMajor = 2,
    protocolMinor = 0
  )

  private def record(cur: ProtocolParams, prev: ProtocolParams): StoredShelleyGovState =
    StoredShelleyGovState(
      Sorted.empty,
      Sorted.empty,
      cur,
      prev,
      StoredFuturePParams.NoPParamsUpdate
    )

  private def known(p: ProtocolParams): ShelleyGovStateRecord.ReadPParams[Shelley] =
    right("known")(ShelleyGovStateRecord.readPParams[Shelley](p))

  private def bothWays(g: StoredShelleyGovState, k: ShelleyGovStateRecord.ReadPParams[Shelley]) =
    assertEquals(
      ShelleyGovStateRecord.fromStored[Shelley](g, Some(k)),
      ShelleyGovStateRecord.fromStored[Shelley](g)
    )

  test("parameters read from the very record are taken, and read as the record reads") {
    val g = record(current, current.copy(minFeeA = 43))
    bothWays(g, known(g.curPParams))
    bothWays(g, known(g.prevPParams))
    assertEquals(
      right("read")(
        ShelleyGovStateRecord.fromStored[Shelley](g, Some(known(current)))
      ).sgsCurPParams,
      known(current).pp
    )
  }

  test("parameters read from another record, equal or not, leave the record read as it reads") {
    val g = record(current, current)
    bothWays(g, known(current.copy(minFeeA = 45)))
    bothWays(g, known(current.copy()))
    // one the era does not read is refused as without them
    val unread = record(current.copy(nOpt = 70000), current)
    assert(ShelleyGovStateRecord.fromStored[Shelley](unread).isLeft)
    bothWays(unread, known(current))
  }

  /** The very same value, not an equal one. */
  private def same(a: Any, b: Any): Boolean = (a, b) match
    case (x: AnyRef, y: AnyRef) => x eq y
    case _                      => false

  test("a hit gives the very reading taken; an equal record that is another is read again") {
    val g = record(current, current.copy(minFeeA = 43))
    val hit = known(g.curPParams)
    val read = right("read")(ShelleyGovStateRecord.fromStored[Shelley](g, Some(hit)))
    assert(same(read.sgsCurPParams, hit.pp), "the reading taken")
    val copy = known(current.copy())
    val again = right("read")(ShelleyGovStateRecord.fromStored[Shelley](g, Some(copy)))
    assertEquals(again.sgsCurPParams, copy.pp)
    assert(!same(again.sgsCurPParams, copy.pp), "an equal record that is another is read again")
  }

  test("a future record the era does not read is refused, though the current one is a hit") {
    val g = StoredShelleyGovState(
      Sorted.empty,
      Sorted.empty,
      current,
      current,
      StoredFuturePParams.DefinitePParamsUpdate(current.copy(nOpt = 70000))
    )
    val refused = ShelleyGovStateRecord.fromStored[Shelley](g)
    assert(refused.isLeft)
    assertEquals(ShelleyGovStateRecord.fromStored[Shelley](g, Some(known(g.curPParams))), refused)
  }
