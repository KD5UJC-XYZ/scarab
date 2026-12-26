// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The voting key of a pool that Conway's POOL, on the era types, registers before Dijkstra, by the
  * layout of the build the node mirrors: none in the Leios layout (`mkStakePoolState cEpoch
  * SNothing` of parameters with `sppBlsKey = SNothing`, cardano-ledger 9df9f98c
  * `Shelley/Rules/Pool.hs:262-266`), the empty place of one in the 11.2 layout, no field in the
  * 11.1 layout. POOLREAP's re-registration is compared with the native tick in
  * `LeiosEpochReferenceSuite`.
  */
class PoolBlsKeyLayoutSuite extends FunSuite:
  private val owner = TestLedger.key()
  private val params = PoolParams(
    owner.hash,
    Bytes(Vector.fill(32)(3.toByte)),
    0,
    1,
    Rational.zero,
    RewardAccount(0, owner.credential),
    Set(owner.hash),
    Bytes.empty,
    None
  )
  private val pp = TestLedger.params(10)
  private val initial = Empty.ledgerState[Conway](pp).cert.pState

  /** Conway's POOL on the era types ([[xyz.kd5ujc.scarab.ledger.era.EraCertsRun.pool]]) under
    * `build`: a defect, the failures, or the pool state after.
    */
  private def judged(build: ReferenceBuild) = judgedOn(build, initial)

  private def judgedOn(build: ReferenceBuild, before: PState) =
    val globals =
      TestLedger.globals.copy(ledger = TestLedger.globals.ledger.copy(referenceBuild = build))
    val env = era.rules.PoolEnv[Conway](
      EpochNo.fromBigInt(5).fold(e => fail(s"$e"), identity),
      era.PParams[Conway](era.conway.ConwayPParams.fromStored(pp).fold(e => fail(s"$e"), identity))
    )
    // the parameters as the build's decoder reads them: the Leios layout's with no voting key
    // (`sppBlsKey = SNothing`), the 11.2 layout's with its place empty, the 11.1 layout's without
    // the field
    val layout = build match
      case ReferenceBuild.Leios       => PoolParamsBlsKey.Leios(None)
      case ReferenceBuild.Release11_2 => PoolParamsBlsKey.Node11_2
      case ReferenceBuild.Release11_1 => PoolParamsBlsKey.Node11_1
      case ReferenceBuild.Release12_0 => PoolParamsBlsKey.Node12(None)
    era.EraCertsRun
      .pool(globals, env, before, era.PoolCert.RegPool(Build.stakePoolParams(params, layout)))
      .map(_.map(_._1))

  private def registered(build: ReferenceBuild): Vector[PoolBlsKey] =
    judged(build) match
      case Right(Right(state)) => state.stakePools.values.toVector.map(_.blsKey)
      case other               => fail(s"not registered: $other")

  test("a pool POOL registers in Conway holds no voting key in the Leios layout") {
    assertEquals(registered(ReferenceBuild.Leios), Vector(PoolBlsKey.Leios(None)))
  }

  test("a pool POOL registers in Conway holds no voting key in the 12.0 layout") {
    assertEquals(registered(ReferenceBuild.Release12_0), Vector(PoolBlsKey.Node12(None)))
  }

  test("a pool POOL registers in the 11.1 layout has no voting-key field") {
    assertEquals(registered(ReferenceBuild.Default), Vector(PoolBlsKey.Node11_1))
  }

  test("a pool POOL registers in the 11.2 layout has the place of a voting key empty") {
    assertEquals(registered(ReferenceBuild.Release11_2), Vector(PoolBlsKey.Node11_2))
  }

  test("a re-registration under 11.2 waits with the parameters of the 11.2 layout") {
    val before = judged(ReferenceBuild.Release11_2) match
      case Right(Right(state)) => state
      case other               => fail(s"not registered: $other")
    val after = judgedOn(ReferenceBuild.Release11_2, before)
    assertEquals(
      after.map(_.map(_.future.values.toVector.map(_.blsKey))),
      Right(Right(Vector(PoolParamsBlsKey.Node11_2)))
    )
  }
