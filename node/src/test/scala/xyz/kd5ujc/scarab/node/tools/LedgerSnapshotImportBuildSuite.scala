// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.rules.{GenesisStartError, TickFailure}
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, ReferenceBuildNotYet, StateLayout}

/** `import-ledger-snapshot --reference-build`: each build gets the codec of its layout, 11.2's
  * among them (#1002), for a genesis whose start this build makes under that build.
  */
class LedgerSnapshotImportBuildSuite extends FunSuite:
  private def options(build: String, network: String = "preview") =
    LedgerSnapshotImportCommand
      .parse(
        List(
          "--haskell-ledger",
          "/l",
          "--db",
          "/d",
          "--genesis-dir",
          s"fixtures/$network/genesis",
          "--no-verify-ancillary",
          "--reference-build",
          build
        )
      )
      .fold(e => fail(e.message), identity)

  test("11.1 and 11.2 get their codecs; 11.2's start of a chain after Byron is refused") {
    assertEquals(
      LedgerSnapshotImportCommand.inputs(options("11.1")).map(_._2.layout.build),
      Right(ReferenceBuild.Release11_1)
    )
    assertEquals(
      LedgerSnapshotImportCommand
        .inputs(options("11.2", "preprod"))
        .map(i => (i._2.layout.build, i._2.layout.layout)),
      Right((ReferenceBuild.Release11_2, StateLayout.Node11_2))
    )
    // preview starts in Alonzo, a start 11.2's rules seed otherwise than 11.1's
    // (`seedInitialStakeSnapshots`), which this build does not follow yet
    assertEquals(
      LedgerSnapshotImportCommand.inputs(options("11.2")).map(_ => ()),
      Left(
        ConfigError(
          ConfigProblem.GenesisStart(
            GenesisStartError.Translation(
              TickFailure.LayoutNotYet(ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2))
            )
          )
        )
      )
    )
  }
