// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, ReferenceBuildNotYet}

/** The voting key of a pool that Conway's POOL, on the era types, registers before Dijkstra, by the
  * layout of the build the node mirrors: none in the Leios layout (`mkStakePoolState cEpoch
  * SNothing` of parameters with `sppBlsKey = SNothing`, cardano-ledger 9df9f98c
  * `Shelley/Rules/Pool.hs:262-266`), no field in the 11.1 layout. POOLREAP's re-registration is
  * compared with the native tick in `LeiosEpochReferenceSuite`.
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

  private def judgedOn(
      build: ReferenceBuild,
      before: PState,
      incoming: Option[PoolParamsBlsKey] = None
  ) =
    val globals =
      TestLedger.globals.copy(ledger = TestLedger.globals.ledger.copy(referenceBuild = build))
    val env = era.rules.PoolEnv[Conway](
      EpochNo.fromBigInt(5).fold(e => fail(s"$e"), identity),
      era.PParams[Conway](era.conway.ConwayPParams.fromStored(pp).fold(e => fail(s"$e"), identity))
    )
    // the parameters as the build's decoder reads them: the Leios layout's with no voting key
    // (`sppBlsKey = SNothing`), the 11.1 layout's without the field
    val layout = incoming.getOrElse(build match
      case ReferenceBuild.Leios => PoolParamsBlsKey.Leios(None)
      case _                    => PoolParamsBlsKey.Node11_1)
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

  test("a pool POOL registers in the 11.1 layout has no voting-key field") {
    assertEquals(registered(ReferenceBuild.Default), Vector(PoolBlsKey.Node11_1))
  }

  test(
    "a build whose rules are not followed yet is a defect, not a verdict, which setup refuses"
  ) {
    assertEquals(
      judged(ReferenceBuild.Release11_2).map(_.map(_.stakePools.size)),
      Left(LedgerFailure.LayoutNotYet(ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2)))
    )
  }

  test("a re-registration under a build whose rules are not followed yet is the same defect") {
    // a pool of the 11.2 layout registered before, as an imported 11.2 state holds it, its VRF
    // key counted once: without the build's refusal the certificate would re-register it
    val pool = Convert
      .poolState(
        params,
        PoolBlsKey.Node11_2,
        CompactCoin.zero,
        Sorted.emptySet[state.Credential[state.Staking]]
      )
      .fold(e => fail(s"$e"), identity)
    val before = Translate.populateVRFKeyHashes(
      initial.copy(stakePools = initial.stakePools.updated(Build.stakePoolParams(params).id, pool))
    )
    assertEquals(
      judgedOn(ReferenceBuild.Release11_2, before, Some(PoolParamsBlsKey.Node11_2))
        .map(_.map(_.future.size)),
      Left(LedgerFailure.LayoutNotYet(ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2)))
    )
  }
