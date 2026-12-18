// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import munit.FunSuite
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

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

  test("11.1 and 11.2 get their codecs, for a chain that starts in Byron or after it") {
    assertEquals(
      LedgerSnapshotImportCommand.inputs(options("11.1")).map(_._2.layout.build),
      Right(ReferenceBuild.Release11_1)
    )
    // preprod starts in Byron, preview in Alonzo, whose start the 11.2 build's consensus seeds
    // (`seedInitialStakeSnapshots`)
    Vector("preprod", "preview").foreach(network =>
      assertEquals(
        LedgerSnapshotImportCommand
          .inputs(options("11.2", network))
          .map(i => (i._2.layout.build, i._2.layout.layout)),
        Right((ReferenceBuild.Release11_2, StateLayout.Node11_2)),
        network
      )
    )
  }
