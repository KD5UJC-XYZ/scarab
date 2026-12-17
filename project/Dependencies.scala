// SPDX-License-Identifier: Apache-2.0
import sbt._

/** Every version and every library of the build. `build.sbt` only picks from here. */
object Dependencies {

  object V {
    val cats = "2.13.0"
    val catsEffect = "3.7.1"
    val catsMtl = "1.7.0"
    val fs2 = "3.14.0"
    val circe = "0.14.16" // brings jawn-parser 1.7.0 (fixes jawn advisories)
    val http4s = "0.23.37"
    val catsParse = "1.1.0"
    val monocle = "3.3.0"
    val kittens = "3.5.0"
    val scodec = "2.3.3" // needs scodec-bits 1.2.4; fs2 already brings 1.2.5
    // The API the node's own SLF4J backend implements (node/log/LibraryLogs.scala); http4s brings
    // 1.7.36 through log4cats, whose calls 2.0 keeps.
    val slf4j = "2.0.17"
    val dnsjava = "3.6.5"

    val bouncyCastle = "1.86"
    // Consensys jblst: blst v0.3.17 with its portable native libraries (ADR 0025)
    val jblst = "0.3.18"
    val rocksdb = "10.2.1"
    val sqliteJdbc = "3.54.1.0"
    // Opt-in compatible Plutus VM (ADR 0027, amendment of 2026-12-14); main pins the Maven Central
    // release, while the opt-in snapshot evaluation lane resolves `project/scalus-snapshot.json`.
    val scalus = "1.5.0"

    val munit = "1.0.2"
    val munitScalaCheck = "1.0.0"
    val munitCatsEffect = "2.0.0"
    val disciplineMunit = "2.0.0"
  }

  object Libraries {
    val cats = "org.typelevel" %% "cats-core" % V.cats
    val catsKernel = "org.typelevel" %% "cats-kernel" % V.cats
    val catsEffect = "org.typelevel" %% "cats-effect" % V.catsEffect
    val catsMtl = "org.typelevel" %% "cats-mtl" % V.catsMtl
    val fs2Core = "co.fs2" %% "fs2-core" % V.fs2
    val fs2Io = "co.fs2" %% "fs2-io" % V.fs2
    val circeParser = "io.circe" %% "circe-parser" % V.circe
    val http4sEmberServer = "org.http4s" %% "http4s-ember-server" % V.http4s
    val http4sDsl = "org.http4s" %% "http4s-dsl" % V.http4s
    val http4sCirce = "org.http4s" %% "http4s-circe" % V.http4s
    val catsParse = "org.typelevel" %% "cats-parse" % V.catsParse
    val slf4jApi = "org.slf4j" % "slf4j-api" % V.slf4j
    // DNS SRV and address records with answer TTLs for the node's relay-root resolver.
    val dnsjava = "dnsjava" % "dnsjava" % V.dnsjava
    // Optics and derived Eq/Show for the ledger-state mirror (ledger/state).
    val monocleCore = "dev.optics" %% "monocle-core" % V.monocle
    val monocleMacro = "dev.optics" %% "monocle-macro" % V.monocle
    val kittens = "org.typelevel" %% "kittens" % V.kittens
    // Read-once fixed layouts such as ImmutableDB indices; hot-path framing and CBOR use their own codecs.
    val scodecCore = "org.scodec" %% "scodec-core" % V.scodec

    val bouncyCastle = "org.bouncycastle" % "bcprov-jdk18on" % V.bouncyCastle
    // BLS12-381 (MinSig voting keys of Leios); Apache-2.0, bundles libblst.
    // Guava is a runtime dependency of the POM that no jblst class uses (issue 651)
    val jblst = ("tech.pegasys" % "jblst" % V.jblst).exclude("com.google.guava", "guava")
    // The on-disk UTxO set (an embedded LSM tree; native library bundled in the jar).
    val rocksdb = "org.rocksdb" % "rocksdbjni" % V.rocksdb
    // SQLite, only to read a Leios reference node's `leios.vol.db` and `leios.imm.db` in the
    // offline import of its Leios database (native library bundled in the jar).
    val sqliteJdbc = "org.xerial" % "sqlite-jdbc" % V.sqliteJdbc
    // Opt-in compatible Plutus VM in `plutus-scalus` only (not on `uplc`, `plutus`, `ledger` or
    // `node` yet; ADR 0027, amendment of 2026-12-14).
    val scalus = "org.scalus" %% "scalus" % V.scalus
    // Downstream evaluation-only Conway ledger cross-check in `scalus-ledger-eval` (never on
    // `uplc`, `plutus`, `ledger` or `node`'s runtime classpath; ADR 0027, amendment of 2026-12-14).
    val scalusCardanoLedger = "org.scalus" %% "scalus-cardano-ledger" % V.scalus
    // Declared by http4s-core but referenced by no class on the node's runtime classpath (#214);
    // http4s logs through log4cats, which stays (docs/licenses.md).
    val unusedLog4s = ExclusionRule("org.log4s", "log4s_3")

    // The tests of every module: munit, ScalaCheck, and the cats law and effect test kits.
    val catsLawsTest = "org.typelevel" %% "cats-laws" % V.cats % Test
    val catsKernelLawsTest = "org.typelevel" %% "cats-kernel-laws" % V.cats % Test
    val catsMtlLawsTest = "org.typelevel" %% "cats-mtl-laws" % V.catsMtl % Test
    val disciplineMunitTest = "org.typelevel" %% "discipline-munit" % V.disciplineMunit % Test
    val munitCatsEffectTest = "org.typelevel" %% "munit-cats-effect" % V.munitCatsEffect % Test
    val catsEffectTestkitTest = "org.typelevel" %% "cats-effect-testkit" % V.catsEffect % Test
    val munitScalaCheckTest = "org.scalameta" %% "munit-scalacheck" % V.munitScalaCheck % Test
    val munitTest = "org.scalameta" %% "munit" % V.munit % Test
    val monocleLawTest = "dev.optics" %% "monocle-law" % V.monocle % Test
    val circeParserTest = "io.circe" %% "circe-parser" % V.circe % Test
    // WartRemover, at the version of the sbt plugin and for this exact Scala version: the API the design
    // rules' own warts are written against (`warts`), and its test traverser, for the suites that show each
    // disallowed wart fires (warts and tools tests).
    val wartremoverApi =
      ("org.wartremover" % "wartremover" % wartremover.Wart.PluginVersion).cross(CrossVersion.full)
    val wartremoverTest = wartremoverApi % Test
  }

  // Scala 3 has no compiler plugins in use here: better-monadic-for and kind-projector (the two of
  // the Scala 2 builds of this owner) do not apply, since for-comprehension patterns, `*` type
  // lambdas and `?` placeholders are built into the language.
  object CompilerPlugin {}
}
