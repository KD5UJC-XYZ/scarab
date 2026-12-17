// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.tools

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, PlutusReleases}
import xyz.kd5ujc.scarab.node.Main
import xyz.kd5ujc.scarab.plutus.PlutusVm
import xyz.kd5ujc.scarab.plutus.scalus.ScalusSupport
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

class DevnetScalusForgeMainSuite extends FunSuite:
  private val baseForgeArgs = List(
    "follow",
    "--genesis-dir",
    "/genesis",
    "--peer",
    "127.0.0.1:3001",
    "--forge",
    "--vrf-skey",
    "/keys/vrf.skey",
    "--kes-skey",
    "/keys/kes.skey",
    "--opcert",
    "/keys/opcert.cert"
  )

  test("shipping CLI parse still refuses --forge with --plutus-vm scalus") {
    val args = baseForgeArgs ++ List("--plutus-vm", "scalus")
    val result = Main.parseWith(args, Main.ForgingVmPolicy.Production)
    assert(result match {
      case Left(
            ConfigError(
              ConfigProblem.WithUsage(ConfigProblem.PlutusVmForgingUnsupported(PlutusVm.Scalus), _)
            )
          ) =>
        true
      case _ => false
    })
  }

  test("DevnetScalusForgeMain admits --forge with --plutus-vm scalus and refuses everything else") {
    val scalusForge = baseForgeArgs ++ List("--plutus-vm", "scalus")
    assertEquals(DevnetScalusForgeMain.admit(scalusForge), Right(()))

    // Refuses default/scarab forging
    assertEquals(
      DevnetScalusForgeMain.admit(baseForgeArgs),
      Left(DevnetScalusForgeMain.Refusal.NotScalusForging)
    )
    assertEquals(
      DevnetScalusForgeMain.admit(baseForgeArgs ++ List("--plutus-vm", "scarab")),
      Left(DevnetScalusForgeMain.Refusal.NotScalusForging)
    )

    // Refuses non-forging scalus follower
    val scalusFollow = List(
      "follow",
      "--genesis-dir",
      "/genesis",
      "--peer",
      "127.0.0.1:3001",
      "--plutus-vm",
      "scalus"
    )
    assertEquals(
      DevnetScalusForgeMain.admit(scalusFollow),
      Left(DevnetScalusForgeMain.Refusal.NotScalusForging)
    )

    // Build eligibility for Leios follows artifact eligibility (matching MainArgsSuite):
    // Scalus 1.5.0 lacks Plutus 1.73 support; the pinned snapshot supports it for evaluation.
    val leiosForge =
      scalusForge ++ List("--reference-build", ReferenceBuild.Leios.name)
    if ScalusSupport.supportsPlutus1_73 then
      assertEquals(DevnetScalusForgeMain.admit(leiosForge), Right(()))
    else
      assert(DevnetScalusForgeMain.admit(leiosForge) match {
        case Left(
              DevnetScalusForgeMain.Refusal.InvalidArguments(
                ConfigError(
                  ConfigProblem.WithUsage(
                    ConfigProblem.PlutusVmBuildUnsupported(
                      PlutusVm.Scalus,
                      ReferenceBuild.Leios,
                      release
                    ),
                    _
                  )
                )
              )
            ) =>
          release == PlutusReleases.of(ReferenceBuild.Leios)
        case _ => false
      })
  }
