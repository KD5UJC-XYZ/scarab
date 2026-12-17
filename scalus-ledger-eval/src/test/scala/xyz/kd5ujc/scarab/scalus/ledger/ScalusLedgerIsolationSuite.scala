// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.plutus.scalus.ScalusNativeCrypto

/** Isolation and native-crypto guard for the downstream `scalus-ledger-eval` module (ADR 0027
  * amendment of 2026-12-14).
  *
  * Verifies that:
  *   1. `ScalusNativeCrypto.verifySync()` passes cleanly under this module's forked JVM.
  *   2. `scalus-cardano-ledger`, `com.bloxbean.cardano`, `scribe`, and `sttp` are permanently
  *      excluded from `node` 's runtime classpath and `docs/licenses.md` runtime inventory.
  */
final class ScalusLedgerIsolationSuite extends FunSuite:
  private val forbiddenNodeArtifacts = Vector(
    "org.scalus:scalus_3",
    "scalus_3",
    "scalus-crypto-jni",
    "plutus-scalus",
    "scalus-ledger-eval",
    "scalus-cardano-ledger",
    "com.bloxbean.cardano",
    "cardano-client-lib",
    "com.outr:scribe",
    "scribe_3",
    "com.softwaremill.sttp"
  )

  test("ScalusNativeCrypto passes verification in scalus-ledger-eval's forked JVM") {
    ScalusNativeCrypto.ensureVerified() match
      case Right(()) =>
        assert(ScalusNativeCrypto.available, "expected verified native crypto availability")
      case Left(problem) =>
        fail(s"ScalusNativeCrypto verification failed: ${problem.message}")
  }

  test("node runtime inventory and licenses table stay free of scalus-cardano-ledger transitives") {
    val licensesDoc = Files.readString(Path.of("docs/licenses.md"))
    val runtimeSection =
      licensesDoc.split("## Runtime classpath", 2).last.split("\n## ", 2).head
    for forbidden <- forbiddenNodeArtifacts do
      assert(
        !runtimeSection.contains(forbidden),
        s"forbidden evaluation dependency '$forbidden' reached docs/licenses.md Runtime classpath"
      )

    val releaseInventoryPath = sys.props
      .get("scarab.node.releaseInventory")
      .map(Path.of(_))
      .getOrElse(
        fail(
          "missing -Dscarab.node.releaseInventory system property; build.sbt must wire node/releaseInventory"
        )
      )
    assert(
      Files.isRegularFile(releaseInventoryPath),
      s"expected freshly generated node release inventory at $releaseInventoryPath"
    )
    val inventoryJson = parse(Files.readString(releaseInventoryPath))
      .fold(e => fail(s"failed to parse $releaseInventoryPath: ${e.message}"), identity)
    val modules = inventoryJson.hcursor
      .downField("modules")
      .as[Vector[Json]]
      .fold(e => fail(s"missing modules array in $releaseInventoryPath: ${e.message}"), identity)
    val classpath = inventoryJson.hcursor
      .downField("classpath")
      .as[Vector[String]]
      .fold(e => fail(s"missing classpath array in $releaseInventoryPath: ${e.message}"), identity)
    assert(modules.nonEmpty, s"expected non-empty modules in $releaseInventoryPath")
    assert(classpath.nonEmpty, s"expected non-empty classpath in $releaseInventoryPath")

    val checkoutRoot = Path.of("").toAbsolutePath.normalize
    def inspectablePath(raw: String): String =
      val p = Path.of(raw).toAbsolutePath.normalize
      if raw.endsWith(".jar") then Option(p.getFileName).map(_.toString).getOrElse(raw)
      else if p.startsWith(checkoutRoot) then checkoutRoot.relativize(p).toString
      else Option(p.getFileName).map(_.toString).getOrElse(raw)

    val moduleEntries = modules.zipWithIndex.flatMap { (m, idx) =>
      val coord = m.hcursor
        .downField("coordinate")
        .as[String]
        .fold(
          e =>
            fail(
              s"modules[$idx].coordinate missing or invalid in $releaseInventoryPath: ${e.message}"
            ),
          identity
        )
      val artifacts = m.hcursor
        .downField("artifacts")
        .as[Vector[Json]]
        .fold(
          e =>
            fail(
              s"modules[$idx].artifacts missing or invalid in $releaseInventoryPath: ${e.message}"
            ),
          identity
        )
      val artifactNames = artifacts.zipWithIndex.map { (a, aIdx) =>
        val rawPath = a.hcursor
          .downField("path")
          .as[String]
          .fold(
            e =>
              fail(
                s"modules[$idx].artifacts[$aIdx].path missing or invalid in $releaseInventoryPath: ${e.message}"
              ),
            identity
          )
        inspectablePath(rawPath)
      }
      Vector(coord) ++ artifactNames
    }
    val classpathEntries = classpath.map(inspectablePath)
    val allEntries = moduleEntries ++ classpathEntries
    for
      entry <- allEntries
      forbidden <- forbiddenNodeArtifacts
    do
      assert(
        !entry.contains(forbidden),
        s"forbidden evaluation dependency '$forbidden' reached node release inventory entry '$entry'"
      )
  }

  test(
    "build.sbt keeps checkUplcClasspath guarding node against scalus and scalus-cardano-ledger"
  ) {
    val buildSbt = Files.readString(Path.of("build.sbt"))
    assert(buildSbt.contains("\"org.scalus\""))
    assert(buildSbt.contains("\"plutus-scalus\""))
    assert(buildSbt.contains("\"scalus-cardano-ledger\""))
    assert(buildSbt.contains("\"bloxbean\""))
    assert(buildSbt.contains("\"scribe\""))
    assert(buildSbt.contains("\"sttp\""))
  }
