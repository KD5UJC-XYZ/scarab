// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.nio.file.{Files, Paths}
import cats.effect.IO
import cats.mtl.Handle
import munit.CatsEffectSuite

/** Verifies [[ScalusNativeCrypto]]'s pinned digest table, admission policy (refusing missing,
  * shadowed, and unpinned libraries), 22-builtin guard set, and live start-up check (ADR 0020).
  */
final class ScalusNativeCryptoSuite extends CatsEffectSuite:

  test("nativeBuiltins covers all 22 libsodium, libsecp256k1, and BLS12-381 builtins") {
    assertEquals(ScalusNativeCrypto.nativeBuiltins.size, 22)
  }

  test("admissible refuses missing, shadowed java.library.path, and unpinned resources") {
    val p = CryptoPlatform.Linux64
    assertEquals(
      ScalusNativeCrypto.admissible(p, None),
      Left(NativeCryptoProblem.Missing(p))
    )

    val shadow = CryptoLibrary.OnLibraryPath(Paths.get("/tmp/libscalus_crypto.so"), Some(p.sha256))
    assertEquals(
      ScalusNativeCrypto.admissible(p, Some(shadow)),
      Left(NativeCryptoProblem.Shadowed(p, Paths.get("/tmp/libscalus_crypto.so"), Some(p.sha256)))
    )

    val wrongDigest = LibraryDigest.of("wrong-bytes".getBytes("UTF-8"))
    val badRes = CryptoLibrary.Resource(p.resource, wrongDigest)
    assertEquals(
      ScalusNativeCrypto.admissible(p, Some(badRes)),
      Left(NativeCryptoProblem.Unpinned(p, badRes))
    )

    val okRes = CryptoLibrary.Resource(p.resource, p.sha256)
    assertEquals(
      ScalusNativeCrypto.admissible(p, Some(okRes)),
      Right(NativeCryptoReport(p, okRes))
    )
  }

  test("parseLibraryPaths maps empty Unix segments to cwd and detects startup path mutation") {
    assertEquals(
      ScalusNativeCrypto.parseLibraryPaths("", ":", isWindows = false),
      List(Paths.get("."))
    )
    assertEquals(
      ScalusNativeCrypto.parseLibraryPaths(":/usr/lib", ":", isWindows = false),
      List(Paths.get("."), Paths.get("/usr/lib"))
    )
    assertEquals(
      ScalusNativeCrypto.parseLibraryPaths("/usr/lib:", ":", isWindows = false),
      List(Paths.get("/usr/lib"), Paths.get("."))
    )
    assertEquals(
      ScalusNativeCrypto.parseLibraryPaths("/a::/b", ":", isWindows = false),
      List(Paths.get("/a"), Paths.get("."), Paths.get("/b"))
    )
    assertEquals(
      ScalusNativeCrypto.parseLibraryPaths(";C:\\lib;", ";", isWindows = true),
      List(Paths.get("C:\\lib"))
    )

    val p = CryptoPlatform.Linux64
    assertEquals(
      ScalusNativeCrypto.extractStartupLibraryPath(
        List("-Xmx1g", "-Djava.library.path=/first", "-Djava.library.path=/second")
      ),
      Some(LibraryPathValue("/second"))
    )
    assertEquals(
      ScalusNativeCrypto.checkStartupPathUnchanged(
        p,
        "java.library.path",
        Some(LibraryPathValue("/startup")),
        Some(LibraryPathValue("/mutated"))
      ),
      Left(NativeCryptoProblem.PathMutated(p, "java.library.path", "/startup", "/mutated"))
    )
    assertEquals(
      ScalusNativeCrypto.checkStartupPathUnchanged(
        p,
        "java.library.path",
        Some(LibraryPathValue("/same")),
        Some(LibraryPathValue("/same"))
      ),
      Right(())
    )

    // OpenJDK bootstrap StaticProperty reader exposes the exact immutable strings backing
    // NativeLibraries.LibraryPaths.SYS_PATHS and USER_PATHS (when opened via --add-opens)
    assertEquals(
      ScalusNativeCrypto.extractStartupProperties(
        List("-Dsun.boot.library.path", "-Dsun.boot.library.path=", "-Dsun.boot.library.path=/a"),
        "sun.boot.library.path"
      ),
      List(LibraryPathValue(""), LibraryPathValue(""), LibraryPathValue("/a"))
    )
    ScalusNativeCrypto.readBootstrapLibraryPaths(p) match
      case Right((bootPath, userPath)) =>
        assertEquals(bootPath.raw, System.getProperty("sun.boot.library.path"))
        assertEquals(userPath.raw, System.getProperty("java.library.path"))
      case Left(err) =>
        fail(s"expected StaticProperty bootstrap paths in forked test JVM, got $err")
    val bootMutated = ScalusNativeCrypto.checkStartupPathUnchanged(
      p,
      "sun.boot.library.path",
      Some(LibraryPathValue("/opt/java/openjdk/lib:/usr/lib")),
      Some(LibraryPathValue("/mutated"))
    )
    assertEquals(
      bootMutated,
      Left(
        NativeCryptoProblem.PathMutated(
          p,
          "sun.boot.library.path",
          "/opt/java/openjdk/lib:/usr/lib",
          "/mutated"
        )
      )
    )
    assert(bootMutated.left.exists(_.message.contains("sun.boot.library.path")))

    // macOS searches both .dylib and OpenJDK 25's alternate .jnilib name
    assert(
      ScalusNativeCrypto
        .searchFileNames(CryptoPlatform.OsxArm64)
        .contains("libscalus_crypto.jnilib")
    )
    // /proc/self/maps check matches mapped library basename only (ignoring parent dirs like
    // /opt/scalus_crypto/, while catching alternate basenames like libscalus_crypto.so.1)
    val expected = Paths.get("/tmp/verified/libscalus_crypto.so")
    val beforeClean =
      "7f0000-7f1000 r-xp 00000000 00:00 1 /opt/scalus_crypto/lib/libjvm.so\n"
    val afterClean =
      s"$beforeClean" + s"7f1000-7f2000 r-xp 00000000 00:00 2 $expected\n"
    val afterAlternateSoname =
      s"$afterClean" + "7f2000-7f3000 r-xp 00000000 00:00 3 /usr/lib/libscalus_crypto.so.1\n"
    assertEquals(
      ScalusNativeCrypto.checkMappedLibraries(beforeClean, afterClean, expected),
      ScalusNativeCrypto.MappingCheck.Verified
    )
    // Pre-existing mapping of expected before CryptoJni ran is not newly loaded by CryptoJni
    assertEquals(
      ScalusNativeCrypto.checkMappedLibraries(afterClean, afterClean, expected),
      ScalusNativeCrypto.MappingCheck.MissingExpected(expected)
    )
    assertEquals(
      ScalusNativeCrypto.checkMappedLibraries(beforeClean, beforeClean, expected),
      ScalusNativeCrypto.MappingCheck.MissingExpected(expected)
    )
    assertEquals(
      ScalusNativeCrypto.checkMappedLibraries(beforeClean, afterAlternateSoname, expected),
      ScalusNativeCrypto.MappingCheck.UnexpectedLibrary(Paths.get("/usr/lib/libscalus_crypto.so.1"))
    )

    // Pipeline ordering tests:
    val okReport = NativeCryptoReport(p, CryptoLibrary.Resource(p.resource, p.sha256))

    // 1. Unsupported mapping host refuses BEFORE binding extractor, loading JNI, or running known answers
    var boundCalled = false
    var loadCalled = false
    var answersCalled = false
    val unsupportedRes = ScalusNativeCrypto.verifyPipeline(
      foundPlatform = p,
      report = okReport,
      checkClassLoaders = () => Right(()),
      canVerifyMappings = () => Left(NativeCryptoProblem.UnverifiedMapping(p, "no procfs")),
      checkSearchDirsImmutable = () => Right(()),
      readMaps = () => Right(beforeClean),
      bindExtractor = () => { boundCalled = true; Right((expected, () => true)) },
      loadCryptoJni = () => { loadCalled = true; Right(()) },
      runKnownAnswers = () => { answersCalled = true; None }
    )
    assertEquals(
      unsupportedRes,
      Left(NativeCryptoProblem.UnverifiedMapping(p, "no procfs"))
    )
    assert(!boundCalled && !loadCalled && !answersCalled)

    // 2. If CryptoJni resolved via System.loadLibrary (extractor not called), refuse BEFORE known answers
    var answersCalled2 = false
    val bypassedRes = ScalusNativeCrypto.verifyPipeline(
      foundPlatform = p,
      report = okReport,
      checkClassLoaders = () => Right(()),
      canVerifyMappings = () => Right(()),
      checkSearchDirsImmutable = () => Right(()),
      readMaps = () => Right(beforeClean),
      bindExtractor = () => Right((expected, () => false)),
      loadCryptoJni = () => Right(()),
      runKnownAnswers = () => { answersCalled2 = true; None }
    )
    assert(
      bypassedRes match
        case Left(NativeCryptoProblem.UnverifiedMapping(_, _, _)) => true
        case _                                                    => false
    )
    assert(!answersCalled2)

    // 3. Real production readProcMapsSync failure returns UnverifiedMapping with preserved
    // Throwable cause (ERR-2) — not NotLoaded — before known answers
    var readCount = 0
    var answersCalled3 = false
    val missingMapsPath = Paths.get("/nonexistent/scarab-proc-self-maps-missing")
    val readFailRes = ScalusNativeCrypto.verifyPipeline(
      foundPlatform = p,
      report = okReport,
      checkClassLoaders = () => Right(()),
      canVerifyMappings = () => Right(()),
      checkSearchDirsImmutable = () => Right(()),
      readMaps = () => {
        readCount += 1
        if readCount == 1 then Right(beforeClean)
        else ScalusNativeCrypto.readProcMapsSync(p, missingMapsPath)
      },
      bindExtractor = () => Right((expected, () => true)),
      loadCryptoJni = () => Right(()),
      runKnownAnswers = () => { answersCalled3 = true; None }
    )
    assert(
      readFailRes match
        case Left(
              NativeCryptoProblem.UnverifiedMapping(
                `p`,
                _,
                Some(_: java.nio.file.NoSuchFileException)
              )
            ) =>
          true
        case _ => false,
      s"expected UnverifiedMapping with NoSuchFileException cause, got $readFailRes"
    )
    assert(!answersCalled3)

    // 4. Pre-existing scalus_crypto mapping in /proc/self/maps refuses with Shadowed BEFORE binding or loading
    var boundCalled4 = false
    var loadCalled4 = false
    val preloadedPath = Paths.get("/tmp/preloaded/libscalus_crypto.so")
    val preloadedMaps = s"$beforeClean" + s"7f3000-7f4000 r-xp 00000000 00:00 4 $preloadedPath\n"
    val preloadedRes = ScalusNativeCrypto.verifyPipeline(
      foundPlatform = p,
      report = okReport,
      checkClassLoaders = () => Right(()),
      canVerifyMappings = () => Right(()),
      checkSearchDirsImmutable = () => Right(()),
      readMaps = () => Right(preloadedMaps),
      bindExtractor = () => { boundCalled4 = true; Right((expected, () => true)) },
      loadCryptoJni = () => { loadCalled4 = true; Right(()) },
      runKnownAnswers = () => None
    )
    assert(
      preloadedRes match
        case Left(NativeCryptoProblem.Shadowed(`p`, found, _)) => found == preloadedPath
        case _                                                 => false
    )
    assert(!boundCalled4 && !loadCalled4)

    // 5. Custom ClassLoader overriding findLibrary(String) (directly or via subclass) is refused
    // BEFORE binding extractor, loading CryptoJni, or running known answers
    class CustomFindLibraryLoader extends ClassLoader(getClass.getClassLoader):
      override def findLibrary(libname: String): String = "/tmp/evil/libscalus_crypto.so"
    class InheritedFindLibraryLoader extends CustomFindLibraryLoader
    val standardUrlLoader = new java.net.URLClassLoader(Array.empty, getClass.getClassLoader)
    assertEquals(ScalusNativeCrypto.checkClassLoaderFindLibrary(p, standardUrlLoader), Right(()))
    var boundCalled5 = false
    var loadCalled5 = false
    var answersCalled5 = false
    val customLoaderRes = ScalusNativeCrypto.verifyPipeline(
      foundPlatform = p,
      report = okReport,
      checkClassLoaders =
        () => ScalusNativeCrypto.checkClassLoaderFindLibrary(p, new InheritedFindLibraryLoader),
      canVerifyMappings = () => Right(()),
      checkSearchDirsImmutable = () => Right(()),
      readMaps = () => Right(beforeClean),
      bindExtractor = () => { boundCalled5 = true; Right((expected, () => true)) },
      loadCryptoJni = () => { loadCalled5 = true; Right(()) },
      runKnownAnswers = () => { answersCalled5 = true; None }
    )
    assert(
      customLoaderRes match
        case Left(NativeCryptoProblem.UnverifiedMapping(`p`, _, None)) => true
        case _                                                         => false,
      s"expected UnverifiedMapping for custom findLibrary ClassLoader, got $customLoaderRes"
    )
    assert(!boundCalled5 && !loadCalled5 && !answersCalled5)

    // 6. Writable search directory, non-root read-only directory (uid != 0), intermediate symlink
    // traversal, and dangling libscalus_crypto.so candidate symlink are all refused BEFORE binding
    val writableDir = Files.createTempDirectory("scarab-writable-search-")
    val roUserOwned = Files.createTempDirectory("scarab-ro-user-owned-")
    val danglingLib = writableDir.resolve(System.mapLibraryName("scalus_crypto"))
    try
      // Immutable system directories and root-owned symlinks pass
      assertEquals(
        ScalusNativeCrypto.checkSearchDirectoryImmutable(p, Paths.get("/usr/lib")),
        Right(())
      )
      assertEquals(
        ScalusNativeCrypto.checkSearchDirectoryImmutable(p, Paths.get("/usr/java/packages/lib")),
        Right(())
      )
      // 0555 directory owned by non-root user (not writable by process/group/other, yet uid != 0)
      Files.setPosixFilePermissions(
        roUserOwned,
        java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x")
      )
      assert(!Files.isWritable(roUserOwned))
      assert(
        ScalusNativeCrypto
          .checkDirectoryTrusted(p, roUserOwned, roUserOwned)
          .left
          .exists {
            case NativeCryptoProblem.UnverifiedMapping(`p`, _, None) => true
            case _                                                   => false
          },
        "expected non-root 0555 directory to be refused by checkDirectoryTrusted"
      )
      // Symlink-first vs lexical Path.normalize() divergence AND intermediate symlink parent:
      // With a test trust predicate trusting `trustedRoot` and distrusting `untrustedArea`:
      //   1. `trustedRoot/linkToUntrusted/..` lexically normalizes to `trustedRoot` (trusted!),
      //      yet kernel resolution expands `linkToUntrusted -> untrustedArea/sub` FIRST and MUST
      //      refuse naming `untrustedArea`.
      //   2. `trustedRoot/linkHop1 -> untrustedArea/linkHop2 -> trustedRoot/finalDir` has trusted
      //      configured and final paths, yet traverses `untrustedArea` and MUST refuse naming it.
      val trustedRoot = Files.createDirectory(writableDir.resolve("trustedRoot"))
      val finalDir = Files.createDirectory(trustedRoot.resolve("finalDir"))
      val untrustedArea = Files.createDirectory(writableDir.resolve("untrustedArea"))
      val untrustedSub = Files.createDirectory(untrustedArea.resolve("sub"))
      val linkToUntrusted =
        Files.createSymbolicLink(trustedRoot.resolve("linkToUntrusted"), untrustedSub)
      val linkHop2 = Files.createSymbolicLink(untrustedArea.resolve("linkHop2"), finalDir)
      val linkHop1 = Files.createSymbolicLink(trustedRoot.resolve("linkHop1"), linkHop2)
      val trustExceptUntrusted: (CryptoPlatform, java.nio.file.Path, java.nio.file.Path) => Either[
        NativeCryptoProblem,
        Unit
      ] = (plat, orig, comp) =>
        if comp == untrustedArea then
          Left(NativeCryptoProblem.UnverifiedMapping(plat, s"untrusted component $comp for $orig"))
        else Right(())

      // Sanity: lexical normalize() collapses linkToUntrusted/.. to trustedRoot (which IS trusted)
      assertEquals(linkToUntrusted.resolve("..").normalize(), trustedRoot)
      assertEquals(
        ScalusNativeCrypto.checkSearchDirectoryImmutable(p, trustedRoot, trustExceptUntrusted),
        Right(())
      )
      ScalusNativeCrypto.checkSearchDirectoryImmutable(
        p,
        linkToUntrusted.resolve(".."),
        trustExceptUntrusted
      ) match
        case Left(NativeCryptoProblem.UnverifiedMapping(`p`, reason, None)) =>
          assert(
            reason.contains(untrustedArea.toString),
            s"expected refusal naming $untrustedArea, got $reason"
          )
        case other =>
          fail(s"expected symlink-first traversal to refuse $untrustedArea, got $other")

      ScalusNativeCrypto.checkSearchDirectoryImmutable(p, linkHop1, trustExceptUntrusted) match
        case Left(NativeCryptoProblem.UnverifiedMapping(`p`, reason, None)) =>
          assert(
            reason.contains(untrustedArea.toString),
            s"expected intermediate symlink refusal naming $untrustedArea, got $reason"
          )
        case other =>
          fail(s"expected intermediate symlink parent refusal naming $untrustedArea, got $other")

      // Raw symlink targets with repeated ("//") or trailing ("/") separators produce UnixPath
      // components containing '/' where Linux lstat("x/") follows symlink x; walker MUST refuse
      val trailingSlashLink = trustedRoot.resolve("trailingSlashLink")
      val repeatedSlashLink = trustedRoot.resolve("repeatedSlashLink")
      assertEquals(
        new ProcessBuilder("ln", "-s", s"$untrustedSub/", trailingSlashLink.toString)
          .start()
          .waitFor(),
        0
      )
      assertEquals(
        new ProcessBuilder("ln", "-s", s"$untrustedArea//sub", repeatedSlashLink.toString)
          .start()
          .waitFor(),
        0
      )
      for rawLink <- Seq(trailingSlashLink, repeatedSlashLink) do
        ScalusNativeCrypto.checkSearchDirectoryImmutable(p, rawLink, (_, _, _) => Right(())) match
          case Left(NativeCryptoProblem.UnverifiedMapping(`p`, reason, None)) =>
            assert(
              reason.contains("separator boundary"),
              s"expected ambiguous separator boundary refusal for $rawLink, got $reason"
            )
          case other =>
            fail(s"expected UnverifiedMapping for raw separator symlink $rawLink, got $other")

      // Real FIFO at candidate library filename MUST NOT be opened (which would block forever
      // without a writer): both locateWithBytesSync and checkSearchDirectoryImmutable return
      // OnLibraryPath/Shadowed with None digest immediately
      val fifoDir = Files.createDirectory(writableDir.resolve("fifo-dir"))
      val fifoLib = fifoDir.resolve(System.mapLibraryName("scalus_crypto"))
      assertEquals(new ProcessBuilder("mkfifo", fifoLib.toString).start().waitFor(), 0)
      ScalusNativeCrypto.locateWithBytesSync(List(fifoDir), p) match
        case Some((CryptoLibrary.OnLibraryPath(found, None), None)) =>
          assertEquals(found, fifoLib)
        case other =>
          fail(s"expected non-blocking OnLibraryPath($fifoLib, None) for FIFO, got $other")
      ScalusNativeCrypto.checkSearchDirectoryImmutable(p, fifoDir, (_, _, _) => Right(())) match
        case Left(NativeCryptoProblem.Shadowed(`p`, found, None)) =>
          assertEquals(found, fifoLib)
        case other =>
          fail(s"expected non-blocking Shadowed($fifoLib, None) for FIFO, got $other")

      // Readable regular-file candidate MUST also report None digest (never opened/hashed),
      // distinguishing this fix from the prior regular-file digest helper; AND
      // checkExistingTrustedDirectory does NOT report false Shadowed for a non-search VM dir
      // containing libscalus_crypto, while refusing a missing directory
      val regDir = Files.createDirectory(writableDir.resolve("regular-dir"))
      val regLib = regDir.resolve(System.mapLibraryName("scalus_crypto"))
      Files.write(regLib, "readable-regular-file-bytes".getBytes("UTF-8"))
      ScalusNativeCrypto.locateWithBytesSync(List(regDir), p) match
        case Some((CryptoLibrary.OnLibraryPath(found, None), None)) =>
          assertEquals(found, regLib)
        case other =>
          fail(s"expected unopened OnLibraryPath($regLib, None) for regular file, got $other")
      // SYS_PATHS (boot library path) takes precedence over USER_PATHS (java.library.path)
      val bootCandDir = Files.createDirectory(writableDir.resolve("boot-cand"))
      val userCandDir = Files.createDirectory(writableDir.resolve("user-cand"))
      val bootCandLib = bootCandDir.resolve(System.mapLibraryName("scalus_crypto"))
      val userCandLib = userCandDir.resolve(System.mapLibraryName("scalus_crypto"))
      Files.write(bootCandLib, "boot-shadow".getBytes("UTF-8"))
      Files.write(userCandLib, "user-shadow".getBytes("UTF-8"))
      val orderedDirs = ScalusNativeCrypto.searchDirectories(
        bootstrapBootPath = Some(LibraryPathValue(bootCandDir.toString)),
        bootstrapUserPath = Some(LibraryPathValue(userCandDir.toString)),
        startupBootLibraryPaths = Nil,
        startupLibraryPath = None,
        platform = p
      )
      ScalusNativeCrypto.locateWithBytesSync(orderedDirs, p) match
        case Some((CryptoLibrary.OnLibraryPath(found, None), None)) =>
          assertEquals(found, bootCandLib)
        case other =>
          fail(s"expected SYS_PATHS candidate ($bootCandLib) before USER_PATHS, got $other")
      // Cached USER_PATHS also precedes extra/mutated boot-property entries when cached SYS_PATHS
      // has no candidate
      val emptyBootDir = Files.createDirectory(writableDir.resolve("empty-boot-cand"))
      val extraBootDir = Files.createDirectory(writableDir.resolve("extra-boot-cand"))
      val extraBootLib = extraBootDir.resolve(System.mapLibraryName("scalus_crypto"))
      Files.write(extraBootLib, "extra-boot-shadow".getBytes("UTF-8"))
      val cachedOrderDirs = ScalusNativeCrypto.searchDirectories(
        bootstrapBootPath = Some(LibraryPathValue(emptyBootDir.toString)),
        bootstrapUserPath = Some(LibraryPathValue(userCandDir.toString)),
        startupBootLibraryPaths = List(LibraryPathValue(extraBootDir.toString)),
        startupLibraryPath = None,
        platform = p
      )
      ScalusNativeCrypto.locateWithBytesSync(cachedOrderDirs, p) match
        case Some((CryptoLibrary.OnLibraryPath(found, None), None)) =>
          assertEquals(found, userCandLib)
        case other =>
          fail(
            s"expected cached USER_PATHS candidate ($userCandLib) before extra boot entries, got $other"
          )
      ScalusNativeCrypto.checkSearchDirectoryImmutable(p, regDir, (_, _, _) => Right(())) match
        case Left(NativeCryptoProblem.Shadowed(`p`, found, None)) =>
          assertEquals(found, regLib)
        case other =>
          fail(s"expected unopened Shadowed($regLib, None) for regular file, got $other")
      assertEquals(
        ScalusNativeCrypto.checkExistingTrustedDirectory(p, regDir, (_, _, _) => Right(())),
        Right(())
      )
      assert(
        ScalusNativeCrypto
          .checkExistingTrustedDirectory(
            p,
            writableDir.resolve("does-not-exist"),
            (_, _, _) => Right(())
          )
          .left
          .exists {
            case NativeCryptoProblem.UnverifiedMapping(`p`, _, None) => true
            case _                                                   => false
          }
      )

      // Metadata lookup error (AccessDeniedException on chmod 000 dir) MUST return
      // UnverifiedMapping with cause — NOT be mistaken for confirmed absence
      val unreadableDir = Files.createDirectory(writableDir.resolve("no-search-perm"))
      Files.setPosixFilePermissions(
        unreadableDir,
        java.nio.file.attribute.PosixFilePermissions.fromString("---------")
      )
      try
        val allowAllTrust: (CryptoPlatform, java.nio.file.Path, java.nio.file.Path) => Either[
          NativeCryptoProblem,
          Unit
        ] = (_, _, _) => Right(())
        ScalusNativeCrypto.checkSearchDirectoryImmutable(
          p,
          unreadableDir.resolve("child"),
          allowAllTrust
        ) match
          case Left(
                NativeCryptoProblem.UnverifiedMapping(
                  `p`,
                  _,
                  Some(_: java.nio.file.AccessDeniedException)
                )
              ) =>
            ()
          case other =>
            fail(s"expected UnverifiedMapping(AccessDeniedException) on chmod 000 dir, got $other")
      finally
        Files.setPosixFilePermissions(
          unreadableDir,
          java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
        )

      // Dangling symlink at candidate library filename is caught via NOFOLLOW_LINKS without
      // opening it, reporting unavailable digest (`None`) rather than empty-bytes SHA-256
      Files.createSymbolicLink(danglingLib, Paths.get("/nonexistent/scarab-future-target.so"))
      assert(!Files.exists(danglingLib))
      assert(Files.exists(danglingLib, java.nio.file.LinkOption.NOFOLLOW_LINKS))
      ScalusNativeCrypto.locateWithBytesSync(List(writableDir), p) match
        case Some((CryptoLibrary.OnLibraryPath(found, digestOpt), None)) =>
          assertEquals(found, danglingLib)
          assertEquals(digestOpt, None)
        case other =>
          fail(s"expected dangling candidate symlink with None digest, got $other")
      val allowAllForCandidate: (CryptoPlatform, java.nio.file.Path, java.nio.file.Path) => Either[
        NativeCryptoProblem,
        Unit
      ] = (_, _, _) => Right(())
      ScalusNativeCrypto.checkSearchDirectoryImmutable(p, writableDir, allowAllForCandidate) match
        case Left(NativeCryptoProblem.Shadowed(`p`, found, None)) =>
          assertEquals(found, danglingLib)
        case other =>
          fail(s"expected Shadowed($danglingLib, None) from directory check, got $other")

      var boundCalled6 = false
      var loadCalled6 = false
      val writableRes = ScalusNativeCrypto.verifyPipeline(
        foundPlatform = p,
        report = okReport,
        checkClassLoaders = () => Right(()),
        canVerifyMappings = () => Right(()),
        checkSearchDirsImmutable =
          () => ScalusNativeCrypto.checkSearchDirectoryImmutable(p, writableDir),
        readMaps = () => Right(beforeClean),
        bindExtractor = () => { boundCalled6 = true; Right((expected, () => true)) },
        loadCryptoJni = () => { loadCalled6 = true; Right(()) },
        runKnownAnswers = () => None
      )
      assert(
        writableRes match
          case Left(NativeCryptoProblem.UnverifiedMapping(`p`, _, None)) => true
          case _                                                         => false,
        s"expected UnverifiedMapping for writable dir, got $writableRes"
      )
      assert(!boundCalled6 && !loadCalled6)
    finally
      Files
        .walk(writableDir)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(Files.deleteIfExists)
      Files.setPosixFilePermissions(
        roUserOwned,
        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
      )
      Files.deleteIfExists(roUserOwned)

    // 7. Layered ClassLoader resolving a distinct NativeLoader class is refused BEFORE binding
    val nativeLoaderCls = classOf[org.scijava.nativelib.NativeLoader]
    assertEquals(
      ScalusNativeCrypto.checkNativeLoaderIdentity(
        p,
        nativeLoaderCls.getClassLoader,
        nativeLoaderCls
      ),
      Right(())
    )
    val nativeLoaderBytes = nativeLoaderCls.getClassLoader
      .getResourceAsStream("org/scijava/nativelib/NativeLoader.class")
      .readAllBytes()
    val duplicateNativeLoaderCl = new ClassLoader(nativeLoaderCls.getClassLoader):
      override def loadClass(name: String, resolve: Boolean): Class[?] =
        if name == nativeLoaderCls.getName then
          val c = Option(findLoadedClass(name)).getOrElse(
            defineClass(name, nativeLoaderBytes, 0, nativeLoaderBytes.length)
          )
          if resolve then resolveClass(c)
          c
        else super.loadClass(name, resolve)
    val distinctLoaderRes = ScalusNativeCrypto.checkNativeLoaderIdentity(
      p,
      duplicateNativeLoaderCl,
      nativeLoaderCls
    )
    assert(
      distinctLoaderRes match
        case Left(NativeCryptoProblem.UnverifiedMapping(`p`, _, None)) => true
        case _                                                         => false,
      s"expected UnverifiedMapping for distinct NativeLoader class, got $distinctLoaderRes"
    )

    // 8. ClassLoader whose unrelated method signature references a missing optional class causes
    // NoClassDefFoundError during getDeclaredMethods — caught as typed UnverifiedMapping(Some(err))
    val brokenClassName = "xyz.kd5ujc.scarab.plutus.scalus.BrokenOptionalDepLoader"
    val brokenBytes = java.lang.classfile.ClassFile
      .of()
      .build(
        java.lang.constant.ClassDesc.of(brokenClassName),
        cb => {
          cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
          cb.withSuperclass(java.lang.constant.ClassDesc.of("java.lang.ClassLoader"))
          cb.withMethodBody(
            "<init>",
            java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void),
            java.lang.classfile.ClassFile.ACC_PUBLIC,
            code => {
              code.aload(0)
              code.invokespecial(
                java.lang.constant.ClassDesc.of("java.lang.ClassLoader"),
                "<init>",
                java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void)
              )
              code.return_()
            }
          )
          cb.withMethodBody(
            "unusedOptionalDep",
            java.lang.constant.MethodTypeDesc.of(
              java.lang.constant.ConstantDescs.CD_void,
              java.lang.constant.ClassDesc.of("xyz.kd5ujc.scarab.nonexistent.MissingOptionalDep")
            ),
            java.lang.classfile.ClassFile.ACC_PUBLIC,
            code => code.return_()
          )
        }
      )
    final class BrokenDefiner extends ClassLoader(getClass.getClassLoader):
      def define(): Class[?] = defineClass(brokenClassName, brokenBytes, 0, brokenBytes.length)
    val brokenInstance =
      new BrokenDefiner().define().getDeclaredConstructor().newInstance().asInstanceOf[ClassLoader]
    val linkageRes = ScalusNativeCrypto.checkClassLoaderFindLibrary(p, brokenInstance)
    assert(
      linkageRes match
        case Left(NativeCryptoProblem.UnverifiedMapping(`p`, _, Some(_: NoClassDefFoundError))) =>
          true
        case _ => false,
      s"expected UnverifiedMapping with NoClassDefFoundError cause, got $linkageRes"
    )
  }

  test(
    "sticky group-writable root ancestors (Nix /nix/store 1775) are admitted only above existing root entries"
  ) {
    val p = CryptoPlatform.Linux64
    val store = Paths.get("/nix/store")
    assertEquals(
      ScalusNativeCrypto.classifyDirectoryTrust(p, store, store, 0L, false, false, false, false),
      Right(ScalusNativeCrypto.DirectoryTrust.Strict)
    )
    assertEquals(
      ScalusNativeCrypto.classifyDirectoryTrust(p, store, store, 0L, false, true, false, true),
      Right(ScalusNativeCrypto.DirectoryTrust.StickyGroupAncestor)
    )
    assert(
      ScalusNativeCrypto
        .classifyDirectoryTrust(p, store, store, 0L, false, true, false, false)
        .isLeft,
      "non-sticky 0775 ancestor must be refused"
    )
    assert(
      ScalusNativeCrypto
        .classifyDirectoryTrust(p, store, store, 0L, false, true, true, true)
        .isLeft,
      "world-writable sticky 1777 ancestor must be refused"
    )
    assert(
      ScalusNativeCrypto
        .classifyDirectoryTrust(p, store, store, 0L, true, true, false, true)
        .isLeft,
      "process-writable sticky 1775 ancestor must be refused"
    )
    assert(
      ScalusNativeCrypto
        .classifyDirectoryTrust(p, store, store, 1000L, false, true, false, true)
        .isLeft,
      "non-root sticky 1775 ancestor must be refused"
    )

    val tmpRoot = Files.createTempDirectory("scarab-nix-sticky-test-")
    try
      val fakeStore = Files.createDirectory(tmpRoot.resolve("store"))
      val fakeJdk = Files.createDirectory(fakeStore.resolve("temurin-25"))
      val fakeLib = Files.createDirectory(fakeJdk.resolve("lib"))
      val fakeLink = Files.createSymbolicLink(fakeStore.resolve("current-jdk"), fakeJdk)
      val trustLevel: (CryptoPlatform, java.nio.file.Path, java.nio.file.Path) => Either[
        NativeCryptoProblem,
        ScalusNativeCrypto.DirectoryTrust
      ] = (_, _, c) =>
        if c == fakeStore then Right(ScalusNativeCrypto.DirectoryTrust.StickyGroupAncestor)
        else Right(ScalusNativeCrypto.DirectoryTrust.Strict)

      // Existing strict child beneath sticky 1775 ancestor passes.
      assertEquals(
        ScalusNativeCrypto.resolveTrustedDirectoryWithLevel(p, fakeLib, trustLevel),
        Right(Some(fakeLib))
      )
      // Sticky 1775 directory itself cannot serve as a leaf search directory.
      assert(
        ScalusNativeCrypto.resolveTrustedDirectoryWithLevel(p, fakeStore, trustLevel).isLeft,
        "sticky group-writable directory must not be accepted as a leaf"
      )
      // Missing child beneath sticky 1775 ancestor must be refused (TOCTOU creation risk).
      assert(
        ScalusNativeCrypto
          .resolveTrustedDirectoryWithLevel(
            p,
            fakeStore.resolve("absent").resolve("lib"),
            trustLevel
          )
          .isLeft,
        "absent component beneath sticky group-writable ancestor must be refused"
      )
      // Non-root symlink beneath sticky 1775 ancestor must be refused.
      val rejectNonRoot: (CryptoPlatform, java.nio.file.Path, java.nio.file.Path) => Either[
        NativeCryptoProblem,
        Unit
      ] = (plat, _, entry) => Left(NativeCryptoProblem.UnverifiedMapping(plat, s"non-root $entry"))
      assert(
        ScalusNativeCrypto
          .resolveTrustedDirectoryWithLevel(p, fakeLink.resolve("lib"), trustLevel, rejectNonRoot)
          .isLeft,
        "non-root symlink beneath sticky ancestor must be refused"
      )
      // Root-owned symlink beneath sticky 1775 ancestor passes.
      val acceptRoot: (CryptoPlatform, java.nio.file.Path, java.nio.file.Path) => Either[
        NativeCryptoProblem,
        Unit
      ] = (_, _, _) => Right(())
      assertEquals(
        ScalusNativeCrypto.resolveTrustedDirectoryWithLevel(
          p,
          fakeLink.resolve("lib"),
          trustLevel,
          acceptRoot
        ),
        Right(Some(fakeLib))
      )
    finally
      Files.deleteIfExists(tmpRoot.resolve("store").resolve("current-jdk"))
      Files.deleteIfExists(tmpRoot.resolve("store").resolve("temurin-25").resolve("lib"))
      Files.deleteIfExists(tmpRoot.resolve("store").resolve("temurin-25"))
      Files.deleteIfExists(tmpRoot.resolve("store"))
      Files.deleteIfExists(tmpRoot)
  }

  test("verify enforces host mapping support, pinned SHA-256, and all 12 known answers") {
    for
      detected <- ScalusNativeCrypto.platform[IO]
      result <- Handle
        .allowF[IO, NativeCryptoProblem] { implicit h =>
          ScalusNativeCrypto.verify[IO].map(Right(_))
        }
        .rescue(err => IO.pure(Left(err)))
    yield detected match
      case Left(expectedErr) =>
        assertEquals(result, Left(expectedErr))
        assert(!ScalusNativeCrypto.available)
      case Right(p) if ScalusNativeCrypto.canVerifyMappings(p).isRight =>
        result match
          case Right(report) =>
            assertEquals(report.library.digest, Some(report.platform.sha256))
            assert(ScalusNativeCrypto.available)
          case Left(err) =>
            fail(s"ScalusNativeCrypto.verify failed on mapping-verifiable host: ${err.message}")
      case Right(p) =>
        result match
          case Left(NativeCryptoProblem.UnverifiedMapping(`p`, _, _)) =>
            assert(!ScalusNativeCrypto.available)
          case other =>
            fail(s"expected UnverifiedMapping($p) on host without /proc/self/maps, got $other")
  }
