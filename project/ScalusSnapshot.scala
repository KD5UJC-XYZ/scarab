// SPDX-License-Identifier: Apache-2.0
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import sbt.ModuleID
import sbt.io.IO

/** Opt-in Scalus snapshot evaluation lane (ADR 0027, amendment of 2026-12-14).
  *
  * Release builds (including frozen release identities via `BuildIdentity`) always use the Maven
  * Central release in `Dependencies.V.scalus`. Snapshot mode (`-Dscarab.scalus.snapshot=true`) is
  * refused before resolution on any release identity or release environment, and verifies the
  * resolved timestamped `scalus_3` JAR, its sibling Coursier POM, and `scalus-crypto-jni` against
  * the SHA-256 digests pinned in `project/scalus-snapshot.json`.
  */
object ScalusSnapshot {
  val manifestRelativePath = "project/scalus-snapshot.json"
  private val sha256Pattern = "[0-9a-f]{64}".r

  final case class Manifest(
      version: String,
      timestampedVersion: String,
      jarSha256: String,
      pomSha256: String,
      nativeJarSha256: String,
      ledgerTimestampedVersion: String,
      ledgerJarSha256: String,
      ledgerPomSha256: String
  )

  def isEnabled(props: Map[String, String]): Boolean =
    props.get("scarab.scalus.snapshot").contains("true")

  def loadManifest(manifestFile: File): Manifest = {
    if (!manifestFile.isFile) {
      sys.error(s"missing Scalus snapshot manifest: ${manifestFile.getPath}")
    }
    val text = IO.read(manifestFile)
    def topField(field: String): String = {
      val pattern = ("(?m)^  \"" + field + "\"\\s*:\\s*\"([^\"]+)\"").r
      pattern
        .findFirstMatchIn(text)
        .map(_.group(1))
        .getOrElse(sys.error(s"${manifestFile.getName}: missing top-level string field $field"))
    }
    def nestedField(section: String, key: String): String = {
      val pattern = ("\"" + section + "\"\\s*:\\s*\\{[^{}]*\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").r
      pattern
        .findFirstMatchIn(text)
        .map(_.group(1))
        .getOrElse(sys.error(s"${manifestFile.getName}: missing $section.$key"))
    }
    def nestedSha256(section: String, key: String): String = {
      val pattern = ("\"" + section + "\"\\s*:\\s*\\{[^{}]*\"" + key + "\"\\s*:\\s*\"([0-9a-f]{64})\"").r
      pattern
        .findFirstMatchIn(text)
        .map(_.group(1))
        .getOrElse(sys.error(s"${manifestFile.getName}: missing $section.$key"))
    }
    val version = topField("version")
    if (!version.endsWith("-SNAPSHOT")) {
      sys.error(s"${manifestFile.getName}: version must end with -SNAPSHOT, got $version")
    }
    val timestamped = topField("timestampedVersion")
    val jarSha = nestedSha256("jar", "sha256")
    val pomSha = nestedSha256("pom", "sha256")
    val nativeSha = nestedSha256("nativeCrypto", "jarSha256")
    val ledgerTs = nestedField("ledger", "timestampedVersion")
    val ledgerJarSha = nestedSha256("ledger", "jarSha256")
    val ledgerPomSha = nestedSha256("ledger", "pomSha256")
    if (
      !sha256Pattern.pattern.matcher(jarSha).matches() ||
      !sha256Pattern.pattern.matcher(pomSha).matches() ||
      !sha256Pattern.pattern.matcher(nativeSha).matches() ||
      !sha256Pattern.pattern.matcher(ledgerJarSha).matches() ||
      !sha256Pattern.pattern.matcher(ledgerPomSha).matches()
    ) {
      sys.error(s"${manifestFile.getName}: invalid SHA-256 digest")
    }
    Manifest(version, timestamped, jarSha, pomSha, nativeSha, ledgerTs, ledgerJarSha, ledgerPomSha)
  }

  def selectVersion(
      root: File,
      isReleaseIdentity: Boolean,
      env: Map[String, String],
      props: Map[String, String]
  ): String =
    if (isEnabled(props)) {
      val ref = env.getOrElse("GITHUB_REF", "")
      if (
        isReleaseIdentity ||
        env.get("SCARAB_RELEASE_BUILD").contains("1") ||
        ref.startsWith("refs/heads/release/") ||
        ref.startsWith("refs/tags/v")
      ) {
        sys.error("SCARAB_SCALUS_SNAPSHOT is refused on release/stable builds")
      }
      loadManifest(new File(root, manifestRelativePath)).version
    } else {
      Dependencies.V.scalus
    }

  def sha256(file: File): String = {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.digest(IO.readBytes(file)).map("%02x".format(_)).mkString
  }

  def verifyResolved(manifest: Manifest, cp: Seq[(Option[ModuleID], File)]): Unit = {
    def singleJar(label: String, names: Set[String]): File = {
      val jars = cp
        .collect {
          case (Some(m), file) if m.organization == "org.scalus" && names.contains(m.name) => file
        }
        .distinct
      if (jars.size != 1) {
        sys.error(s"expected exactly one $label JAR in snapshot mode, found: ${jars.mkString(", ")}")
      }
      jars.head
    }

    val scalusJar = singleJar("org.scalus:scalus_3", Set("scalus", "scalus_3"))
    val decodedName = URLDecoder.decode(scalusJar.getName, StandardCharsets.UTF_8.name())
    val expectedJarName = s"scalus_3-${manifest.timestampedVersion}.jar"
    if (decodedName != expectedJarName) {
      sys.error(
        s"resolved scalus_3 snapshot JAR filename mismatch: got $decodedName, expected $expectedJarName (${scalusJar.getPath})"
      )
    }
    val actualJarSha = sha256(scalusJar)
    if (actualJarSha != manifest.jarSha256) {
      sys.error(
        s"resolved org.scalus:scalus_3 snapshot JAR SHA-256 mismatch: got $actualJarSha, expected ${manifest.jarSha256} (${scalusJar.getPath})"
      )
    }

    val siblingPom = new File(scalusJar.getParentFile, scalusJar.getName.stripSuffix(".jar") + ".pom")
    if (!siblingPom.isFile) {
      sys.error(
        s"resolved org.scalus:scalus_3 snapshot POM missing beside JAR: expected ${siblingPom.getPath}"
      )
    }
    val actualPomSha = sha256(siblingPom)
    if (actualPomSha != manifest.pomSha256) {
      sys.error(
        s"resolved org.scalus:scalus_3 snapshot POM SHA-256 mismatch: got $actualPomSha, expected ${manifest.pomSha256} (${siblingPom.getPath})"
      )
    }

    val nativeJar = singleJar("org.scalus:scalus-crypto-jni", Set("scalus-crypto-jni"))
    val actualNativeSha = sha256(nativeJar)
    if (actualNativeSha != manifest.nativeJarSha256) {
      sys.error(
        s"resolved org.scalus:scalus-crypto-jni JAR SHA-256 mismatch: got $actualNativeSha, expected ${manifest.nativeJarSha256} (${nativeJar.getPath})"
      )
    }
  }

  def verifyLedgerResolved(manifest: Manifest, cp: Seq[(Option[ModuleID], File)]): Unit = {
    val jars = cp
      .collect {
        case (Some(m), file)
            if m.organization == "org.scalus" &&
              Set("scalus-cardano-ledger", "scalus-cardano-ledger_3").contains(m.name) =>
          file
      }
      .distinct
    if (jars.size != 1) {
      sys.error(
        s"expected exactly one org.scalus:scalus-cardano-ledger_3 JAR in snapshot mode, found: ${jars.mkString(", ")}"
      )
    }
    val ledgerJar = jars.head
    val decodedName = URLDecoder.decode(ledgerJar.getName, StandardCharsets.UTF_8.name())
    val expectedJarName = s"scalus-cardano-ledger_3-${manifest.ledgerTimestampedVersion}.jar"
    if (decodedName != expectedJarName) {
      sys.error(
        s"resolved scalus-cardano-ledger_3 snapshot JAR filename mismatch: got $decodedName, expected $expectedJarName (${ledgerJar.getPath})"
      )
    }
    val actualJarSha = sha256(ledgerJar)
    if (actualJarSha != manifest.ledgerJarSha256) {
      sys.error(
        s"resolved org.scalus:scalus-cardano-ledger_3 snapshot JAR SHA-256 mismatch: got $actualJarSha, expected ${manifest.ledgerJarSha256} (${ledgerJar.getPath})"
      )
    }
    val siblingPom =
      new File(ledgerJar.getParentFile, ledgerJar.getName.stripSuffix(".jar") + ".pom")
    if (!siblingPom.isFile) {
      sys.error(
        s"resolved org.scalus:scalus-cardano-ledger_3 snapshot POM missing beside JAR: expected ${siblingPom.getPath}"
      )
    }
    val actualPomSha = sha256(siblingPom)
    if (actualPomSha != manifest.ledgerPomSha256) {
      sys.error(
        s"resolved org.scalus:scalus-cardano-ledger_3 snapshot POM SHA-256 mismatch: got $actualPomSha, expected ${manifest.ledgerPomSha256} (${siblingPom.getPath})"
      )
    }
  }

  /** Fast regression check for the sbt-side snapshot controls (release-identity refusal before
    * resolution, timestamped filename enforcement, and POM-only / JNI-only tamper detection).
    */
  def selfTest(root: File): Unit = {
    val snapshotProps = Map("scarab.scalus.snapshot" -> "true")
    def assertFails(label: String, expectedFragment: String)(thunk: => Any): Unit = {
      val outcome = scala.util.Try(thunk)
      outcome match {
        case scala.util.Success(_) =>
          sys.error(s"ScalusSnapshot.selfTest failed: expected failure for $label")
        case scala.util.Failure(err) =>
          val msg = Option(err.getMessage).getOrElse("")
          if (!msg.contains(expectedFragment)) {
            sys.error(s"ScalusSnapshot.selfTest failed for $label: expected '$expectedFragment' in '$msg'")
          }
      }
    }

    assertFails("frozen release identity without env vars", "refused on release/stable builds") {
      selectVersion(root, isReleaseIdentity = true, env = Map.empty, props = snapshotProps)
    }

    val tmpDir = Files.createTempDirectory("scarab-scalus-snapshot-selftest").toFile
    try {
      val ts = "1.5.0+339-86b3bfa6-20261214.141235-1"
      val encodedName = "scalus_3-1.5.0%2B339-86b3bfa6-20261214.141235-1"
      val jarFile = new File(tmpDir, encodedName + ".jar")
      val pomFile = new File(tmpDir, encodedName + ".pom")
      val jniFile = new File(tmpDir, "scalus-crypto-jni-0.1.0.jar")
      val ledgerTs = "1.5.0+339-86b3bfa6-20261214.141254-1"
      val ledgerEncoded = "scalus-cardano-ledger_3-1.5.0%2B339-86b3bfa6-20261214.141254-1"
      val ledgerJar = new File(tmpDir, ledgerEncoded + ".jar")
      val ledgerPom = new File(tmpDir, ledgerEncoded + ".pom")
      IO.write(jarFile, "jar-bytes")
      IO.write(pomFile, "pom-bytes")
      IO.write(jniFile, "jni-bytes")
      IO.write(ledgerJar, "ledger-jar-bytes")
      IO.write(ledgerPom, "ledger-pom-bytes")
      val manifest = Manifest(
        version = "1.5.0+339-86b3bfa6-SNAPSHOT",
        timestampedVersion = ts,
        jarSha256 = sha256(jarFile),
        pomSha256 = sha256(pomFile),
        nativeJarSha256 = sha256(jniFile),
        ledgerTimestampedVersion = ledgerTs,
        ledgerJarSha256 = sha256(ledgerJar),
        ledgerPomSha256 = sha256(ledgerPom)
      )
      val cp = Seq(
        Some(ModuleID("org.scalus", "scalus_3", manifest.version)) -> jarFile,
        Some(ModuleID("org.scalus", "scalus-crypto-jni", "0.1.0")) -> jniFile
      )
      verifyResolved(manifest, cp)
      val ledgerCp = Seq(Some(ModuleID("org.scalus", "scalus-cardano-ledger_3", manifest.version)) -> ledgerJar)
      verifyLedgerResolved(manifest, ledgerCp)

      // Regression: ledger POM tamper while ledger JAR matches.
      IO.write(ledgerPom, "tampered-ledger-pom")
      assertFails("ledger POM-only tamper", "scalus-cardano-ledger_3 snapshot POM SHA-256 mismatch") {
        verifyLedgerResolved(manifest, ledgerCp)
      }
      IO.write(ledgerPom, "ledger-pom-bytes")

      // Regression: only the POM differs while both JARs match.
      IO.write(pomFile, "tampered-pom-bytes")
      assertFails("POM-only tamper", "POM SHA-256 mismatch") {
        verifyResolved(manifest, cp)
      }
      IO.write(pomFile, "pom-bytes")

      // Regression: wrong timestamped filename even with matching bytes.
      val wrongNameJar = new File(tmpDir, "scalus_3-1.5.0%2B339-86b3bfa6-20261214.141235-2.jar")
      IO.write(wrongNameJar, "jar-bytes")
      assertFails("wrong timestamped filename", "filename mismatch") {
        verifyResolved(
          manifest,
          Seq(
            Some(ModuleID("org.scalus", "scalus_3", manifest.version)) -> wrongNameJar,
            Some(ModuleID("org.scalus", "scalus-crypto-jni", "0.1.0")) -> jniFile
          )
        )
      }

      // Regression: JNI JAR tamper while scalus_3 JAR and POM match.
      IO.write(jniFile, "tampered-jni-bytes")
      assertFails("JNI-only tamper", "scalus-crypto-jni JAR SHA-256 mismatch") {
        verifyResolved(manifest, cp)
      }
    } finally {
      IO.delete(tmpDir)
    }
  }
}
