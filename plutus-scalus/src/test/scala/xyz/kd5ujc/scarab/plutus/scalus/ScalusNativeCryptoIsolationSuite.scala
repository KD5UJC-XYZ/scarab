// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.mtl.Handle
import munit.FunSuite
import xyz.kd5ujc.scarab.crypto.bls.{Blst, BlstProblem}
import xyz.kd5ujc.scarab.plutus.{
  BackendFailure,
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  FlatProgram,
  PlutusData,
  PlutusLanguage,
  ScarabEvaluator
}
import xyz.kd5ujc.scarab.plutus.FlatProgram.*

/** Fresh-JVM isolation suite for Option 2b native cryptography (ADR 0020, amended 2026-12-14):
  *
  * Places a corrupted `libscalus_crypto` file on `java.library.path` and launches two fresh JVMs:
  *   1. [[ScarabIsolationProbe]] verifies that `Blst.verify` (`jblst`) and [[ScarabEvaluator]]
  *      still start and evaluate crypto scripts cleanly without loading `libscalus_crypto`.
  *   2. [[ScalusIsolationProbe]] verifies that [[ScalusNativeCrypto.verify]] refuses cleanly with
  *      typed [[NativeCryptoProblem.Shadowed]] before touching `CryptoJni` and never leaks
  *      `LinkageError` or `IllegalStateException`.
  */
final class ScalusNativeCryptoIsolationSuite extends FunSuite:

  private val jitOptions: Seq[String] =
    Seq("-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges")

  private def fullTestClasspath: String =
    def collectUrls(cl: ClassLoader, acc: List[String]): List[String] =
      if cl == null then acc
      else
        val here = cl match
          case ucl: java.net.URLClassLoader =>
            ucl.getURLs.toList.map(u => Paths.get(u.toURI).toString)
          case _ => Nil
        collectUrls(cl.getParent, acc ++ here)
    val urls = collectUrls(getClass.getClassLoader, Nil)
    if urls.nonEmpty then urls.distinct.mkString(java.io.File.pathSeparator)
    else System.getProperty("java.class.path")

  private val javaExecutable: java.nio.file.Path =
    Paths.get(System.getProperty("java.home"), "bin", "java")

  private def runProbe(
      mainClass: String,
      libraryPathProperty: Option[String],
      workingDir: Option[java.nio.file.Path] = None,
      extraJvmArgs: Seq[String] = Nil,
      openBootstrapPaths: Boolean = true,
      javaBinaryOverride: Option[java.nio.file.Path] = None
  ): (Int, String) =
    val javaBin = javaBinaryOverride.getOrElse(javaExecutable).toString
    val cp = fullTestClasspath
    val libPathArg = libraryPathProperty.map(p => s"-Djava.library.path=$p").toSeq
    val opensArg =
      if openBootstrapPaths then Seq("--add-opens=java.base/jdk.internal.util=ALL-UNNAMED")
      else Nil
    val command = Seq(
      javaBin,
      "--enable-native-access=ALL-UNNAMED",
      "--sun-misc-unsafe-memory-access=allow"
    ) ++ jitOptions ++ opensArg ++ libPathArg ++ extraJvmArgs ++ Seq(
      "-cp",
      cp,
      mainClass
    )
    val pb = new ProcessBuilder(command*).redirectErrorStream(true)
    if !openBootstrapPaths then
      val env = pb.environment()
      env.remove("JDK_JAVA_OPTIONS")
      env.remove("JAVA_TOOL_OPTIONS")
      env.remove("_JAVA_OPTIONS")
    workingDir.foreach(d => pb.directory(d.toFile))
    val process = pb.start()
    val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    val exitCode = process.waitFor()
    (exitCode, output)

  private def withShadowedScalusLib(body: java.nio.file.Path => Unit): Unit =
    val dir = Files.createTempDirectory("scarab-scalus-shadow-")
    try
      val libName = System.mapLibraryName("scalus_crypto")
      val fake = dir.resolve(libName)
      Files.write(fake, "not-a-valid-elf-shared-library".getBytes(StandardCharsets.UTF_8))
      body(dir)
    finally
      Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists)

  test("broken shadowed libscalus_crypto does not affect ScarabEvaluator or jblst in a fresh JVM") {
    withShadowedScalusLib { dir =>
      val (code, out) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScarabIsolationProbe",
        Some(dir.toAbsolutePath.toString)
      )
      assertEquals(code, 0, s"ScarabIsolationProbe failed:\n$out")
      assert(out.contains("SCARAB_OK"), s"unexpected probe output:\n$out")
    }
  }

  test("broken shadowed libscalus_crypto is refused cleanly by ScalusNativeCrypto.verify") {
    withShadowedScalusLib { dir =>
      val (code, out) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusIsolationProbe",
        Some(dir.toAbsolutePath.toString)
      )
      assertEquals(code, 0, s"ScalusIsolationProbe failed:\n$out")
      assert(out.contains("SCALUS_SHADOWED_OK"), s"unexpected probe output:\n$out")
    }
  }

  test(
    "public ScalusEvaluator.default refuses shadowed libscalus_crypto without loading unverified JNI"
  ) {
    withShadowedScalusLib { dir =>
      val (code, out) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusEvaluatorIsolationProbe",
        Some(dir.toAbsolutePath.toString)
      )
      assertEquals(code, 0, s"ScalusEvaluatorIsolationProbe failed:\n$out")
      assert(out.contains("SCALUS_EVAL_UNAVAILABLE_OK"), s"unexpected probe output:\n$out")
    }
  }

  test(
    "public ScalusEvaluator.default detects shadowed libscalus_crypto in cwd via empty java.library.path segment"
  ) {
    withShadowedScalusLib { dir =>
      val sep = java.io.File.pathSeparator
      val (code, out) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusEvaluatorIsolationProbe",
        Some(s"$sep/nonexistent-scarab-dir"),
        workingDir = Some(dir)
      )
      assertEquals(code, 0, s"ScalusEvaluatorIsolationProbe (empty segment) failed:\n$out")
      assert(out.contains("SCALUS_EVAL_UNAVAILABLE_OK"), s"unexpected probe output:\n$out")
    }
  }

  test(
    "ScalusNativeCrypto.verify succeeds in a fresh clean JVM independent of test suite ordering"
  ) {
    val (code, out) = runProbe(
      "xyz.kd5ujc.scarab.plutus.scalus.ScalusLiveVerifyProbe",
      libraryPathProperty = None
    )
    assertEquals(code, 0, s"ScalusLiveVerifyProbe failed:\n$out")
    assert(out.contains("SCALUS_LIVE_VERIFY_OK"), s"unexpected probe output:\n$out")
  }

  test(
    "ScalusNativeCrypto.verify refuses a writable java.library.path directory before loading CryptoJni"
  ) {
    val writableDir = Files.createTempDirectory("scarab-scalus-writable-")
    try
      val (code, out) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusWritablePathProbe",
        Some(writableDir.toAbsolutePath.toString)
      )
      assertEquals(code, 0, s"ScalusWritablePathProbe failed:\n$out")
      assert(out.contains("SCALUS_WRITABLE_REFUSED_OK"), s"unexpected probe output:\n$out")
    finally Files.deleteIfExists(writableDir)
  }

  test(
    "ScalusNativeCrypto.verify accepts single and repeated -Dsun.boot.library.path options in fresh JVMs"
  ) {
    val (code1, out1) = runProbe(
      "xyz.kd5ujc.scarab.plutus.scalus.ScalusLiveVerifyProbe",
      libraryPathProperty = None,
      extraJvmArgs = Seq("-Dsun.boot.library.path=/usr/lib")
    )
    assertEquals(code1, 0, s"ScalusLiveVerifyProbe (single boot path) failed:\n$out1")
    assert(out1.contains("SCALUS_LIVE_VERIFY_OK"), s"unexpected probe output:\n$out1")

    val (code2, out2) = runProbe(
      "xyz.kd5ujc.scarab.plutus.scalus.ScalusLiveVerifyProbe",
      libraryPathProperty = None,
      extraJvmArgs = Seq("-Dsun.boot.library.path=/usr/lib", "-Dsun.boot.library.path=/usr/lib64")
    )
    assertEquals(code2, 0, s"ScalusLiveVerifyProbe (repeated boot path) failed:\n$out2")
    assert(out2.contains("SCALUS_LIVE_VERIFY_OK"), s"unexpected probe output:\n$out2")

    // Empty -Dsun.boot.library.path= and bare -Dsun.boot.library.path append a trailing separator
    // (cwd on Unix): accepted in an immutable cwd, refused when cwd is writable
    val immutableCwd = Paths.get("/usr/lib")
    for arg <- Seq("-Dsun.boot.library.path=", "-Dsun.boot.library.path") do
      val (codeEmpty, outEmpty) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusLiveVerifyProbe",
        libraryPathProperty = None,
        workingDir = Some(immutableCwd),
        extraJvmArgs = Seq(arg)
      )
      assertEquals(codeEmpty, 0, s"ScalusLiveVerifyProbe ($arg in /usr/lib) failed:\n$outEmpty")
      assert(outEmpty.contains("SCALUS_LIVE_VERIFY_OK"), s"unexpected probe output:\n$outEmpty")

    val writableCwd = Files.createTempDirectory("scarab-boot-writable-cwd-")
    try
      val (codeW, outW) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusWritablePathProbe",
        libraryPathProperty = None,
        workingDir = Some(writableCwd),
        extraJvmArgs = Seq("-Dsun.boot.library.path=")
      )
      assertEquals(
        codeW,
        0,
        s"ScalusWritablePathProbe (-Dsun.boot.library.path= in writable cwd) failed:\n$outW"
      )
      assert(outW.contains("SCALUS_WRITABLE_REFUSED_OK"), s"unexpected probe output:\n$outW")
    finally Files.deleteIfExists(writableCwd)
  }

  test(
    "ScalusNativeCrypto.verify refuses with UnverifiedMapping when java.base/jdk.internal.util is not opened"
  ) {
    val (code, out) = runProbe(
      "xyz.kd5ujc.scarab.plutus.scalus.ScalusNoAddOpensProbe",
      libraryPathProperty = None,
      openBootstrapPaths = false
    )
    assertEquals(code, 0, s"ScalusNoAddOpensProbe failed:\n$out")
    assert(out.contains("SCALUS_NO_OPENS_REFUSED_OK"), s"unexpected probe output:\n$out")
  }

  test(
    "ScalusNativeCrypto.verify detects consistent live java.home + sun.boot.library.path mutation against cached StaticProperty"
  ) {
    // Launch via an indirect symlink path (not <java_home>/bin/java) that the prior argv[0]
    // heuristic could not corroborate, proving StaticProperty still establishes the exact cached
    // boot path and reports PathMutated (not UnverifiedMapping).
    val linkDir = Files.createTempDirectory("scarab-indirect-java-")
    val indirectJava = linkDir.resolve("indirect-java")
    try
      Files.createSymbolicLink(indirectJava, javaExecutable)
      val (code, out) = runProbe(
        "xyz.kd5ujc.scarab.plutus.scalus.ScalusMutatedBootPropertyProbe",
        libraryPathProperty = None,
        javaBinaryOverride = Some(indirectJava)
      )
      assertEquals(code, 0, s"ScalusMutatedBootPropertyProbe failed:\n$out")
      assert(out.contains("SCALUS_BOOT_MUTATED_OK"), s"unexpected probe output:\n$out")
    finally
      Files.deleteIfExists(indirectJava)
      Files.deleteIfExists(linkDir)
  }

object ScarabIsolationProbe:
  def main(args: Array[String]): Unit =
    val blstOk = Handle
      .allowF[IO, BlstProblem] { implicit h =>
        Blst.verify[IO].as(true)
      }
      .rescue(_ => IO.pure(false))
      .unsafeRunSync()
    if !blstOk then System.exit(10)
    // Verify Scarab's own evaluator runs an Ed25519 builtin without touching libscalus_crypto.
    def bsConst(bs: Array[Byte]): Tm = Const(Vector(1), _.byteString(bs))
    val edVerify = Lam(
      Ap(
        Ap(
          Ap(Builtin(21), bsConst(ScalusNativeCrypto.KnownAnswers.edKey)),
          bsConst(Array.emptyByteArray)
        ),
        bsConst(ScalusNativeCrypto.KnownAnswers.edSig)
      )
    )
    // Wrap in IfThenElse (tag 26): Force(IfThenElse(edVerify, Delay(()), Delay(Error)))
    val checkUnit = Lam(
      Force(
        Ap(
          Ap(Ap(Force(Builtin(26)), Ap(edVerify, Var(1))), Delay(unit)),
          Delay(Error)
        )
      )
    )
    val req = EvalRequest(
      PlutusLanguage.V3,
      11,
      FlatProgram.script((1, 1, 0), checkUnit),
      Vector(PlutusData.unit),
      Vector.fill(297)(100L),
      ExUnits(10_000_000L, 10_000_000_000L)
    )
    val res = ScarabEvaluator.default.evaluate(req)
    if !res.isSuccess then
      System.err.println(s"ScarabEvaluator failed: $res")
      System.exit(11)
    println("SCARAB_OK")

object ScalusIsolationProbe:
  def main(args: Array[String]): Unit =
    val outcome: Either[NativeCryptoProblem, NativeCryptoReport] = Handle
      .allowF[IO, NativeCryptoProblem] { implicit h =>
        ScalusNativeCrypto.verify[IO].map(Right(_))
      }
      .rescue(err => IO.pure(Left(err)))
      .unsafeRunSync()
    outcome match
      case Left(NativeCryptoProblem.Shadowed(_, _, _)) =>
        println("SCALUS_SHADOWED_OK")
      case other =>
        System.err.println(s"expected Shadowed, got $other")
        System.exit(12)

object ScalusEvaluatorIsolationProbe:
  def main(args: Array[String]): Unit =
    // Call the public ScalusEvaluator.default directly without calling ScalusNativeCrypto.verify
    // first: it must enforce verification before touching CryptoJni and refuse with typed
    // NativeCryptoUnavailable.
    def bsConst(bs: Array[Byte]): Tm = Const(Vector(1), _.byteString(bs))
    val edVerify = Lam(
      Ap(
        Ap(
          Ap(Builtin(21), bsConst(ScalusNativeCrypto.KnownAnswers.edKey)),
          bsConst(Array.emptyByteArray)
        ),
        bsConst(ScalusNativeCrypto.KnownAnswers.edSig)
      )
    )
    val checkUnit = Lam(
      Force(
        Ap(
          Ap(Ap(Force(Builtin(26)), Ap(edVerify, Var(1))), Delay(unit)),
          Delay(Error)
        )
      )
    )
    val req = EvalRequest(
      PlutusLanguage.V3,
      11,
      FlatProgram.script((1, 1, 0), checkUnit),
      Vector(PlutusData.unit),
      Vector.fill(297)(100L),
      ExUnits(10_000_000L, 10_000_000_000L)
    )
    ScalusEvaluator.default.evaluate(req) match
      case EvalResult.Failure(
            EvalFailure.Unsupported(BackendFailure.NativeCryptoUnavailable(_)),
            _,
            _
          ) =>
        println("SCALUS_EVAL_UNAVAILABLE_OK")
      case other =>
        System.err.println(s"expected NativeCryptoUnavailable, got $other")
        System.exit(13)

object ScalusLiveVerifyProbe:
  def main(args: Array[String]): Unit =
    val detected = ScalusNativeCrypto.platform[IO].unsafeRunSync()
    val outcome: Either[NativeCryptoProblem, NativeCryptoReport] = Handle
      .allowF[IO, NativeCryptoProblem] { implicit h =>
        ScalusNativeCrypto.verify[IO].map(Right(_))
      }
      .rescue(err => IO.pure(Left(err)))
      .unsafeRunSync()
    detected match
      case Right(p) if ScalusNativeCrypto.canVerifyMappings(p).isRight =>
        outcome match
          case Right(report)
              if report.library.digest.contains(report.platform.sha256) &&
                ScalusNativeCrypto.available =>
            println("SCALUS_LIVE_VERIFY_OK")
          case other =>
            System.err.println(s"expected verified report in clean JVM, got $other")
            System.exit(14)
      case Right(p) =>
        outcome match
          case Left(NativeCryptoProblem.UnverifiedMapping(`p`, _, _))
              if !ScalusNativeCrypto.available =>
            println("SCALUS_LIVE_VERIFY_OK")
          case other =>
            System.err.println(
              s"expected UnverifiedMapping($p) on host without /proc/self/maps, got $other"
            )
            System.exit(15)
      case Left(expectedErr) =>
        if outcome == Left(expectedErr) && !ScalusNativeCrypto.available then
          println("SCALUS_LIVE_VERIFY_OK")
        else
          System.err.println(s"expected $expectedErr, got $outcome")
          System.exit(16)

object ScalusWritablePathProbe:
  def main(args: Array[String]): Unit =
    val outcome: Either[NativeCryptoProblem, NativeCryptoReport] = Handle
      .allowF[IO, NativeCryptoProblem] { implicit h =>
        ScalusNativeCrypto.verify[IO].map(Right(_))
      }
      .rescue(err => IO.pure(Left(err)))
      .unsafeRunSync()
    outcome match
      case Left(NativeCryptoProblem.UnverifiedMapping(_, _, _)) if !ScalusNativeCrypto.available =>
        val procMaps = Paths.get("/proc/self/maps")
        if Files.isReadable(procMaps) &&
          ScalusNativeCrypto.extractMappedCryptoLibraries(Files.readString(procMaps)).nonEmpty
        then
          System.err.println("unexpected scalus_crypto mapping in /proc/self/maps after refusal")
          System.exit(17)
        println("SCALUS_WRITABLE_REFUSED_OK")
      case other =>
        System.err.println(s"expected UnverifiedMapping refusal for writable path, got $other")
        System.exit(18)

object ScalusNoAddOpensProbe:
  def main(args: Array[String]): Unit =
    val located = ScalusNativeCrypto.locate[IO].unsafeRunSync()
    if located.nonEmpty then
      System.err.println(s"expected locate to return None without --add-opens, got $located")
      System.exit(18)
    val outcome: Either[NativeCryptoProblem, NativeCryptoReport] = Handle
      .allowF[IO, NativeCryptoProblem] { implicit h =>
        ScalusNativeCrypto.verify[IO].map(Right(_))
      }
      .rescue(err => IO.pure(Left(err)))
      .unsafeRunSync()
    outcome match
      case Left(
            NativeCryptoProblem.UnverifiedMapping(
              _,
              _,
              Some(_: java.lang.reflect.InaccessibleObjectException)
            )
          ) if !ScalusNativeCrypto.available =>
        val procMaps = Paths.get("/proc/self/maps")
        if Files.isReadable(procMaps) &&
          ScalusNativeCrypto.extractMappedCryptoLibraries(Files.readString(procMaps)).nonEmpty
        then
          System.err.println("unexpected scalus_crypto mapping after missing --add-opens refusal")
          System.exit(19)
        println("SCALUS_NO_OPENS_REFUSED_OK")
      case other =>
        System.err.println(s"expected UnverifiedMapping(Some(cause)), got $other")
        System.exit(20)

object ScalusMutatedBootPropertyProbe:
  def main(args: Array[String]): Unit =
    // Warm up Cats Effect's global runtime before mutating java.home so JDK's jimage loader is
    // already initialized when we test consistent live java.home + sun.boot.library.path mutation
    // against HotSpot's cached StaticProperty.sunBootLibraryPath().
    IO.unit.unsafeRunSync()
    val originalBoot = System.getProperty("sun.boot.library.path")
    System.setProperty("java.home", "/usr")
    System.setProperty("sun.boot.library.path", "/usr/lib")
    val outcome: Either[NativeCryptoProblem, NativeCryptoReport] = Handle
      .allowF[IO, NativeCryptoProblem] { implicit h =>
        ScalusNativeCrypto.verify[IO].map(Right(_))
      }
      .rescue(err => IO.pure(Left(err)))
      .unsafeRunSync()
    outcome match
      case Left(NativeCryptoProblem.PathMutated(_, "sun.boot.library.path", startup, "/usr/lib"))
          if startup == originalBoot && !ScalusNativeCrypto.available =>
        val procMaps = Paths.get("/proc/self/maps")
        if Files.isReadable(procMaps) &&
          ScalusNativeCrypto.extractMappedCryptoLibraries(Files.readString(procMaps)).nonEmpty
        then
          System.err.println("unexpected scalus_crypto mapping after boot-path mutation refusal")
          System.exit(21)
        println("SCALUS_BOOT_MUTATED_OK")
      case other =>
        System.err.println(
          s"expected PathMutated(sun.boot.library.path, $originalBoot, /usr/lib), got $other"
        )
        System.exit(22)
