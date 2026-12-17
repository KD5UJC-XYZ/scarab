// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.{Files, LinkOption, NoSuchFileException, Path, Paths}
import java.nio.file.attribute.{BasicFileAttributes, PosixFilePermission, PosixFilePermissions}
import java.security.MessageDigest
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.regex.Pattern
import cats.effect.kernel.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import org.scijava.nativelib.{JniExtractor, NativeLibraryUtil, NativeLoader}
import org.scijava.nativelib.NativeLibraryUtil.Architecture
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import scalus.crypto.jni.{Blst as JniBlst, CryptoJni, Secp256k1 as JniSecp256k1, Sodium}
import scalus.uplc.DefaultFun

/** The platforms `org.scalus:scalus-crypto-jni:0.1.0` ships `libscalus_crypto` for, the class-path
  * resource of each in that jar, and the SHA-256 of its bytes (ADR 0020, amended 2026-12-14).
  *
  * Linux libraries have a measured glibc 2.33 symbol floor (`fstat@GLIBC_2.33`) and an upstream
  * glibc 2.34+ requirement; musl is unsupported; `java.io.tmpdir` must exist and allow execution.
  */
enum CryptoPlatform(
    val architecture: Architecture,
    val resource: String,
    val sha256: LibraryDigest
):
  case Linux64
      extends CryptoPlatform(
        Architecture.LINUX_64,
        "natives/linux_64/libscalus_crypto.so",
        LibraryDigest.pinned("ca17484cefcd8e6ecf5c706d1fa1144a874283516eb78e52a535daa02894934a")
      )
  case LinuxArm64
      extends CryptoPlatform(
        Architecture.LINUX_ARM64,
        "natives/linux_arm64/libscalus_crypto.so",
        LibraryDigest.pinned("8473caf6b844af4a40e502ffb8d6e210c3ff43867558ef3aeff17359198f293d")
      )
  case Osx64
      extends CryptoPlatform(
        Architecture.OSX_64,
        "natives/osx_64/libscalus_crypto.dylib",
        LibraryDigest.pinned("d6ed19b01a08a369ed28f46edb4b5ffa7c2c59e1f7c9f5b3539bd4650b8e8acf")
      )
  case OsxArm64
      extends CryptoPlatform(
        Architecture.OSX_ARM64,
        "natives/osx_arm64/libscalus_crypto.dylib",
        LibraryDigest.pinned("6897d67fbd5fc8df05093fbe80c244401693afd3baaedc2e9c7977fed31b7ff1")
      )
  case Windows64
      extends CryptoPlatform(
        Architecture.WINDOWS_64,
        "natives/windows_64/scalus_crypto.dll",
        LibraryDigest.pinned("42325071a91a1bb8072d161832f879338c47ec243b095c4164ec51173eb6bda7")
      )

  /** The platform directory of the jar (`linux_64`), for logs and diagnostics. */
  def directory: String = this match
    case Linux64    => "linux_64"
    case LinuxArm64 => "linux_arm64"
    case Osx64      => "osx_64"
    case OsxArm64   => "osx_arm64"
    case Windows64  => "windows_64"

  def isWindows: Boolean = this == Windows64

  def isMacOs: Boolean = this == Osx64 || this == OsxArm64

  def isLinux: Boolean = this == Linux64 || this == LinuxArm64

object CryptoPlatform:
  def of(architecture: Architecture): Option[CryptoPlatform] =
    values.find(_.architecture == architecture)

/** Lowercase 64-hex SHA-256 digest of a native library's bytes. */
opaque type LibraryDigest = String

object LibraryDigest:
  def of(bytes: Array[Byte]): LibraryDigest = ScalusNativeCrypto.sha256Hex(bytes)

  inline def pinned(inline hex: String): LibraryDigest = ${ LibraryDigestLiteral.checked('hex) }

  extension (digest: LibraryDigest) def hex: String = digest

/** Opaque wrapper over a native library search path value so startup vs live comparisons do not
  * branch on raw `String` values (STR-3).
  */
private[scalus] opaque type LibraryPathValue = String
private[scalus] object LibraryPathValue:
  def apply(raw: String): LibraryPathValue = raw
  extension (v: LibraryPathValue) def raw: String = v

/** Opaque wrapper over a JNI library name key (STR-3). */
private opaque type LibraryNameKey = String
private object LibraryNameKey:
  def apply(name: String): LibraryNameKey = name

/** The library `CryptoJni` would load, resolved in `native-lib-loader` 2.5.0's lookup order. */
enum CryptoLibrary:
  /** A file on a JVM native library search path: `NativeLoader.loadLibrary` tries
    * `System.loadLibrary` first, shadowing the class-path resource. `sha256` is `None` for
    * non-regular entries (symlinks, FIFOs, devices, unreadable files), which are refused without
    * opening them.
    */
  case OnLibraryPath(file: Path, sha256: Option[LibraryDigest])

  /** A class-path resource extracted to a private temporary file and loaded from there. */
  case Resource(name: String, sha256: LibraryDigest)

  def digest: Option[LibraryDigest] = this match
    case OnLibraryPath(_, sha) => sha
    case Resource(_, sha)      => Some(sha)

/** Result of [[ScalusNativeCrypto.verify]] on success. */
final case class NativeCryptoReport(platform: CryptoPlatform, library: CryptoLibrary)

/** Known-answer checks that `libscalus_crypto` must satisfy before admitting Scalus evaluations. */
enum CryptoKnownAnswer:
  case Ed25519Valid, Ed25519Forged
  case EcdsaValid, EcdsaForged
  case SchnorrValid, SchnorrForged
  case G1Compression, G2Compression
  case Pairing, PairingMismatch
  case G1HashToGroup, G2HashToGroup

/** Closed error vocabulary for [[ScalusNativeCrypto.verify]] (ADR 0020). */
enum NativeCryptoProblem extends xyz.kd5ujc.scarab.codec.DomainError:
  case UnsupportedPlatform(architecture: Architecture)
  case Missing(platform: CryptoPlatform)
  case Shadowed(platform: CryptoPlatform, file: Path, sha256: Option[LibraryDigest])
  case PathMutated(
      platform: CryptoPlatform,
      property: String,
      startup: String,
      current: String
  )
  case Unpinned(platform: CryptoPlatform, library: CryptoLibrary)
  case UnverifiedMapping(
      platform: CryptoPlatform,
      reason: String,
      cause: Option[Throwable] = None
  )
  case NotLoaded(platform: CryptoPlatform, cause: Option[Throwable])
  case WrongAnswer(answer: CryptoKnownAnswer)
  case AnswerDefect(answer: CryptoKnownAnswer, cause: Throwable)

  def message: String = this match
    case UnsupportedPlatform(architecture) =>
      s"scalus-crypto-jni has no native library for $architecture"
    case Missing(platform) =>
      s"libscalus_crypto for ${platform.directory} is neither on java.library.path nor on the class path"
    case Shadowed(platform, file, sha) =>
      val digestText = sha.fold("digest unavailable")(d => s"sha-256 ${d.hex}")
      s"libscalus_crypto on native library search path ($file, $digestText) shadows the pinned " +
        s"${platform.directory} class-path resource"
    case PathMutated(platform, property, _, _) =>
      s"$property was modified after JVM startup; cannot establish which " +
        s"libscalus_crypto (${platform.directory}) System.loadLibrary would select"
    case Unpinned(platform, CryptoLibrary.OnLibraryPath(file, sha)) =>
      val digestText = sha.fold("digest unavailable")(d => s"sha-256 ${d.hex}")
      s"libscalus_crypto on java.library.path ($file, $digestText) does not match the " +
        s"pinned ${platform.directory} build"
    case Unpinned(platform, CryptoLibrary.Resource(name, sha)) =>
      s"libscalus_crypto resource $name (sha-256 ${sha.hex}) does not match the pinned " +
        s"${platform.directory} build"
    case UnverifiedMapping(platform, reason, cause) =>
      val detail =
        cause.fold("")(e => s": ${e.getClass.getName}: ${Option(e.getMessage).getOrElse("")}")
      s"cannot establish that CryptoJni (${platform.directory}) loaded only the verified library: $reason$detail"
    case NotLoaded(platform, cause) =>
      s"libscalus_crypto for ${platform.directory} did not load" + cause.fold(
        "; java.io.tmpdir must exist and allow execution"
      )(e => s": ${e.getClass.getName}: ${Option(e.getMessage).getOrElse("")}")
    case WrongAnswer(answer) =>
      s"libscalus_crypto failed its known answer $answer"
    case AnswerDefect(answer, cause) =>
      s"libscalus_crypto failed its known answer $answer: ${cause.getClass.getName}"

  override def toString: String = message

/** Lazy start-up verification and availability guard for `org.scalus:scalus-crypto-jni:0.1.0` (ADR
  * 0020, amended 2026-12-14).
  *
  * Only invoked when `--plutus-vm scalus` is selected (or lazily on the first native-crypto
  * evaluation in [[ScalusEvaluator]]); Scarab's default `uplc` evaluator and consensus/witness
  * paths keep their own `StrictEd25519` + Bouncy Castle + `jblst` stack untouched and never
  * initialize `CryptoJni`.
  *
  * Before `CryptoJni` is ever initialized, [[verifySync]] inspects all JVM startup and OS native
  * library search paths (preserving OpenJDK 25's empty-segment-as-cwd rule on Unix), refuses any
  * shadowing or post-startup `java.library.path` mutation, hashes the bundled class-path resource
  * bytes against the pinned SHA-256 digest, writes those exact verified bytes to a private
  * temporary file, binds `org.scijava.nativelib.NativeLoader` 's `JniExtractor` to return that
  * exact file, and only then loads `CryptoJni` and verifies all 12 known answers.
  */
object ScalusNativeCrypto:
  private val libraryName = "scalus_crypto"
  private val libraryNameKey = LibraryNameKey(libraryName)
  private val findLibraryKey = LibraryNameKey("findLibrary")

  private val unixSystemLibDirs: List[Path] = List(
    Paths.get("/usr/java/packages/lib"),
    Paths.get("/usr/lib64"),
    Paths.get("/lib64"),
    Paths.get("/lib"),
    Paths.get("/usr/lib"),
    Paths.get("/usr/local/lib")
  )

  private val verifyLock = new AnyRef
  private val verifiedGate =
    new AtomicReference[Option[Either[NativeCryptoProblem, NativeCryptoReport]]](None)

  /** The 22 Scalus Plutus builtins that delegate to `scalus-crypto-jni` (`Sodium`, `Secp256k1`,
    * `Blst`).
    */
  val nativeBuiltins: Set[DefaultFun] = Set(
    DefaultFun.VerifyEd25519Signature,
    DefaultFun.VerifyEcdsaSecp256k1Signature,
    DefaultFun.VerifySchnorrSecp256k1Signature,
    DefaultFun.Bls12_381_G1_add,
    DefaultFun.Bls12_381_G1_neg,
    DefaultFun.Bls12_381_G1_scalarMul,
    DefaultFun.Bls12_381_G1_equal,
    DefaultFun.Bls12_381_G1_hashToGroup,
    DefaultFun.Bls12_381_G1_compress,
    DefaultFun.Bls12_381_G1_uncompress,
    DefaultFun.Bls12_381_G2_add,
    DefaultFun.Bls12_381_G2_neg,
    DefaultFun.Bls12_381_G2_scalarMul,
    DefaultFun.Bls12_381_G2_equal,
    DefaultFun.Bls12_381_G2_hashToGroup,
    DefaultFun.Bls12_381_G2_compress,
    DefaultFun.Bls12_381_G2_uncompress,
    DefaultFun.Bls12_381_millerLoop,
    DefaultFun.Bls12_381_mulMlResult,
    DefaultFun.Bls12_381_finalVerify,
    DefaultFun.Bls12_381_G1_multiScalarMul,
    DefaultFun.Bls12_381_G2_multiScalarMul
  )

  /** Whether [[verify]] / [[ensureVerified]] has already completed successfully. Never triggers
    * unverified `CryptoJni` initialization.
    */
  def available: Boolean = verifiedGate.get().exists(_.isRight)

  /** Lazy, cached, thread-safe prerequisite check for native-crypto evaluation. Never loads
    * `CryptoJni` unless digest, shadowing, and startup-path checks succeed.
    */
  def ensureVerified(): Either[NativeCryptoProblem, Unit] =
    verifySync().void

  private def loaded: Either[Option[Throwable], Unit] =
    Either
      .catchOnly[Throwable](CryptoJni.isEnabled)
      .leftFlatMap {
        case e: LinkageError => Left(Some(e))
        case NonFatal(e)     => Left(Some(e))
        case fatal           => Left(Some(fatal))
      }
      .flatMap(Either.cond(_, (), None))

  def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  /** Parse a path-separator-delimited search path in OpenJDK 25's `ClassLoaderHelper.parsePath`
    * order: on Unix, empty segments (leading, trailing, or consecutive separators) resolve to the
    * current working directory `"."`.
    */
  private[scalus] def parseLibraryPaths(
      raw: String,
      pathSeparator: String,
      isWindows: Boolean
  ): List[Path] =
    val parts = raw.split(Pattern.quote(pathSeparator), -1).toList
    if isWindows then parts.filter(_.nonEmpty).map(Paths.get(_))
    else parts.map(seg => if seg.isEmpty then Paths.get(".") else Paths.get(seg))

  /** Extract all `-D<propName>=...` and bare `-D<propName>` values passed in JVM startup input
    * arguments in order (STR-2). HotSpot treats bare `-D<propName>` as empty string `""`.
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  private[scalus] def extractStartupProperties(
      inputArgs: List[String],
      propName: String
  ): List[LibraryPathValue] =
    val exact = s"-D$propName"
    val prefix = s"$exact="
    inputArgs.collect {
      case arg if arg == exact =>
        LibraryPathValue("")
      case arg if arg.startsWith(prefix) =>
        LibraryPathValue(arg.substring(prefix.length))
    }

  /** Extract the last `-Djava.library.path=...` (or bare `-Djava.library.path`) passed in JVM
    * startup input arguments.
    */
  private[scalus] def extractStartupLibraryPath(inputArgs: List[String]): Option[LibraryPathValue] =
    extractStartupProperties(inputArgs, "java.library.path").lastOption

  private[scalus] def checkStartupPathUnchanged(
      platform: CryptoPlatform,
      property: String,
      startupProp: Option[LibraryPathValue],
      currentProp: Option[LibraryPathValue]
  ): Either[NativeCryptoProblem, Unit] =
    (startupProp, currentProp) match
      case (Some(s), Some(c)) if s != c =>
        Left(NativeCryptoProblem.PathMutated(platform, property, s.raw, c.raw))
      case (Some(s), None) =>
        Left(NativeCryptoProblem.PathMutated(platform, property, s.raw, "<unset>"))
      case _ => Right(())

  /** Read the immutable OpenJDK bootstrap strings backing `NativeLibraries.LibraryPaths.SYS_PATHS`
    * and `USER_PATHS` directly from `java.base` 's `jdk.internal.util.StaticProperty`
    * (`sunBootLibraryPath` and `javaLibraryPath`) via module-scoped `Class.forName(Module, String)`
    * so a child-first class loader cannot spoof a same-named class. Requires both accessors to
    * return `String` values; returns `UnverifiedMapping` (with cause) when
    * `--add-opens=java.base/jdk.internal.util=ALL-UNNAMED` was not supplied.
    */
  private[scalus] def readBootstrapLibraryPaths(
      platform: CryptoPlatform
  ): Either[NativeCryptoProblem, (LibraryPathValue, LibraryPathValue)] =
    Either
      .catchOnly[Throwable] {
        val javaBase = classOf[Object].getModule
        Option(Class.forName(javaBase, "jdk.internal.util.StaticProperty")) match
          case None =>
            Left(
              NativeCryptoProblem.UnverifiedMapping(
                platform,
                "jdk.internal.util.StaticProperty not found in java.base"
              )
            )
          case Some(cls) =>
            val bootMethod = cls.getDeclaredMethod("sunBootLibraryPath")
            val userMethod = cls.getDeclaredMethod("javaLibraryPath")
            bootMethod.setAccessible(true)
            userMethod.setAccessible(true)
            // Method.invoke ignores its receiver argument for static methods (avoiding `null`, ERR-5).
            val bootRaw = bootMethod.invoke(cls)
            val userRaw = userMethod.invoke(cls)
            (bootRaw, userRaw) match
              case (boot: String, user: String) if boot.nonEmpty =>
                Right((LibraryPathValue(boot), LibraryPathValue(user)))
              case _ =>
                Left(
                  NativeCryptoProblem.UnverifiedMapping(
                    platform,
                    "OpenJDK StaticProperty did not return non-empty sunBootLibraryPath and String javaLibraryPath"
                  )
                )
      }
      .leftMap(err =>
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          "cannot read OpenJDK bootstrap library paths (jdk.internal.util.StaticProperty in java.base); " +
            "start the JVM with --add-opens=java.base/jdk.internal.util=ALL-UNNAMED",
          Some(err)
        )
      )
      .flatten

  private def detectPlatformSync(): Either[NativeCryptoProblem, CryptoPlatform] =
    val architecture = NativeLibraryUtil.getArchitecture
    CryptoPlatform.of(architecture).toRight(NativeCryptoProblem.UnsupportedPlatform(architecture))

  /** The host platform as `native-lib-loader` sees it. Does not initialise `CryptoJni`. */
  def platform[F[_]: Sync]: F[Either[NativeCryptoProblem, CryptoPlatform]] =
    Sync[F].delay(detectPlatformSync())

  /** Library filenames that OpenJDK 25's `System.loadLibrary("scalus_crypto")` probes on `platform`
    * (on macOS, `ClassLoaderHelper.mapAlternativeName` also probes `.jnilib`).
    */
  private[scalus] def searchFileNames(platform: CryptoPlatform): List[String] =
    val primary = java.lang.System.mapLibraryName(libraryName)
    if platform.isMacOs then List(primary, s"lib$libraryName.jnilib").distinct
    else List(primary)

  /** Search directories in OpenJDK 25's `NativeLibraries.loadLibrary` lookup order: cached
    * `SYS_PATHS` (`bootstrapBootPath`) FIRST, then cached `USER_PATHS` (`bootstrapUserPath`),
    * followed by startup/live properties, environment variables, and standard OS library
    * directories.
    */
  private[scalus] def searchDirectories(
      bootstrapBootPath: Option[LibraryPathValue],
      bootstrapUserPath: Option[LibraryPathValue],
      startupBootLibraryPaths: List[LibraryPathValue],
      startupLibraryPath: Option[LibraryPathValue],
      platform: CryptoPlatform
  ): List[Path] =
    val sep = File.pathSeparator
    val rawPaths = (
      List(
        bootstrapBootPath.map(_.raw),
        bootstrapUserPath.map(_.raw)
      ).flatten ++
        startupBootLibraryPaths.map(_.raw) ++
        List(
          Option(java.lang.System.getProperty("sun.boot.library.path")),
          startupLibraryPath.map(_.raw),
          Option(java.lang.System.getProperty("java.library.path")),
          Option(java.lang.System.getenv("LD_LIBRARY_PATH")),
          Option(java.lang.System.getenv("DYLD_LIBRARY_PATH")),
          Option(java.lang.System.getenv("DYLD_FALLBACK_LIBRARY_PATH"))
        ).flatten
    )
    val parsed = rawPaths.flatMap(parseLibraryPaths(_, sep, platform.isWindows))
    val macHomeLib =
      if platform.isMacOs then
        Option(java.lang.System.getProperty("user.home")).map(h => Paths.get(h, "lib")).toList
      else Nil
    val systemDirs = if platform.isWindows then Nil else unixSystemLibDirs
    (parsed ++ macHomeLib ++ systemDirs).distinct

  /** Locate the native library on search paths (never opening untrusted candidate entries, so a
    * FIFO/device/symlink or TOCTOU swap can never block or be read) or on the class path.
    */
  private[scalus] def locateWithBytesSync(
      dirs: List[Path],
      platform: CryptoPlatform
  ): Option[(CryptoLibrary, Option[Array[Byte]])] =
    val fileNames = searchFileNames(platform)
    val onPath = (for
      dir <- dirs.iterator
      name <- fileNames.iterator
      candidate = dir.resolve(name)
      if Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)
    yield (CryptoLibrary.OnLibraryPath(candidate, None), None)).nextOption()
    val loader = classOf[NativeLibraryUtil].getClassLoader
    def resource: Option[(CryptoLibrary, Option[Array[Byte]])] =
      List("natives/", "", "META-INF/lib").iterator
        .map(prefix =>
          NativeLibraryUtil.getPlatformLibraryPath(prefix) +
            NativeLibraryUtil.getPlatformLibraryName(libraryName)
        )
        .flatMap(name =>
          Option(loader.getResourceAsStream(name)).map { in =>
            val bytes = Using.resource(in)(_.readAllBytes())
            (CryptoLibrary.Resource(name, LibraryDigest.of(bytes)), Some(bytes))
          }
        )
        .nextOption()
    onPath.orElse(resource)

  /** Locate the native library in `native-lib-loader` 2.5.0's lookup order without loading it.
    * Returns `None` if the platform is unsupported or OpenJDK's bootstrap library paths cannot be
    * established (never guessing from mutable `java.home`).
    */
  def locate[F[_]: Sync]: F[Option[CryptoLibrary]] = Sync[F].blocking {
    for
      foundPlatform <- detectPlatformSync().toOption
      bootstrap <- readBootstrapLibraryPaths(foundPlatform).toOption
      (bootPath, userPath) = bootstrap
      inputArgs = ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toList
      startup = extractStartupLibraryPath(inputArgs)
      startupBoot = extractStartupProperties(inputArgs, "sun.boot.library.path")
      dirs = searchDirectories(Some(bootPath), Some(userPath), startupBoot, startup, foundPlatform)
      found <- locateWithBytesSync(dirs, foundPlatform)
    yield found._1
  }

  /** Only the pinned class-path resource is admitted; shadowing on any native library search path
    * is refused even if a file is present there.
    */
  def admissible(
      platform: CryptoPlatform,
      library: Option[CryptoLibrary]
  ): Either[NativeCryptoProblem, NativeCryptoReport] =
    library match
      case None =>
        Left(NativeCryptoProblem.Missing(platform))
      case Some(CryptoLibrary.OnLibraryPath(file, sha)) =>
        Left(NativeCryptoProblem.Shadowed(platform, file, sha))
      case Some(found @ CryptoLibrary.Resource(_, sha)) if sha != platform.sha256 =>
        Left(NativeCryptoProblem.Unpinned(platform, found))
      case Some(found) =>
        Right(NativeCryptoReport(platform, found))

  /** Write the already-verified resource bytes to a private temporary file and bind `NativeLoader`
    * 's `JniExtractor` to return that exact file while recording whether `NativeLoader` actually
    * called the extractor (rather than resolving a library via `System.loadLibrary`). Does NOT call
    * `System.load` beforehand, so the presence of `verifiedPath` in `/proc/self/maps` after
    * `CryptoJni` initializes is proof that `CryptoJni` itself loaded the verified file.
    */
  private def bindVerifiedExtractor(
      platform: CryptoPlatform,
      verifiedBytes: Array[Byte]
  ): Either[NativeCryptoProblem, (Path, () => Boolean)] =
    Either
      .catchOnly[Throwable] {
        val dir =
          if platform.isWindows then Files.createTempDirectory("scarab-scalus-jni-")
          else
            Files.createTempDirectory(
              "scarab-scalus-jni-",
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
            )
        dir.toFile.deleteOnExit()
        val file = dir.resolve(java.lang.System.mapLibraryName(libraryName))
        val _ = Files.write(file, verifiedBytes)
        val target = file.toFile
        target.deleteOnExit()
        val canonical = file.toRealPath()
        val extractorCalled = new AtomicBoolean(false)
        val previous = NativeLoader.getJniExtractor
        val verifiedMap = Map(libraryNameKey -> target)
        NativeLoader.setJniExtractor(new JniExtractor:
          def extractJni(libPath: String, libName: String): File =
            verifiedMap.get(LibraryNameKey(libName)) match
              case Some(verified) =>
                extractorCalled.set(true)
                verified
              case None =>
                previous.extractJni(libPath, libName)
          def extractRegistered(): Unit = previous.extractRegistered())
        (canonical, () => extractorCalled.get())
      }
      .leftMap(err => NativeCryptoProblem.NotLoaded(platform, Some(err)))

  /** Outcome of inspecting `/proc/self/maps` against the verified library path. */
  private[scalus] enum MappingCheck:
    case Verified
    case MissingExpected(expected: Path)
    case UnexpectedLibrary(found: Path)

  /** Extract distinct real/normalized paths from `/proc/self/maps` whose basename contains
    * `scalus_crypto` (catching `libscalus_crypto.so`, `libscalus_crypto.so.1`, etc., while ignoring
    * parent directories such as `/opt/scalus_crypto/lib/libjvm.so`) (STR-2).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  private[scalus] def extractMappedCryptoLibraries(text: String): List[Path] =
    text.linesIterator
      .flatMap { line =>
        val idx = line.indexOf('/')
        if idx >= 0 then
          val rawPath = line.substring(idx).trim
          val cleaned =
            if rawPath.endsWith(" (deleted)") then rawPath.dropRight(" (deleted)".length)
            else rawPath
          val path = Paths.get(cleaned)
          Option(path.getFileName)
            .map(_.toString)
            .filter(_.contains(libraryName))
            .map { _ =>
              Either
                .catchOnly[Throwable](path.toRealPath())
                .getOrElse(path.normalize())
            }
        else None
      }
      .toList
      .distinct

  /** Inspect `/proc/self/maps` lines matching only the mapped file's basename for any filename
    * containing `scalus_crypto`, requiring that `expectedRealPath` itself was newly mapped during
    * `CryptoJni` initialization and no other matching library is mapped.
    */
  private[scalus] def checkMappedLibraries(
      beforeMapsText: String,
      afterMapsText: String,
      expectedRealPath: Path
  ): MappingCheck =
    val expected = expectedRealPath.normalize()
    val before = extractMappedCryptoLibraries(beforeMapsText).toSet
    val after = extractMappedCryptoLibraries(afterMapsText)
    after.find(_ != expected) match
      case Some(unexpected) => MappingCheck.UnexpectedLibrary(unexpected)
      case None =>
        if after.contains(expected) && !before.contains(expected) then MappingCheck.Verified
        else MappingCheck.MissingExpected(expected)

  private[scalus] def canVerifyMappings(
      platform: CryptoPlatform
  ): Either[NativeCryptoProblem, Path] =
    val procMaps = Paths.get("/proc/self/maps")
    if !platform.isLinux || !Files.isReadable(procMaps) then
      Left(
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          "/proc/self/maps is unavailable on this host"
        )
      )
    else Right(procMaps)

  /** Walk `loader` 's class hierarchy up to (excluding) `java.lang.ClassLoader` and report the
    * first subclass declaring `findLibrary(String)`. When no subclass overrides it, OpenJDK's
    * `System.loadLibrary` can only search startup `java.library.path` and `sun.boot.library.path`
    * (already scanned by Scarab before initializing `CryptoJni`), preventing an unverified
    * `JNI_OnLoad` from running before the verified `JniExtractor` is invoked.
    */
  private[scalus] def findLibraryOverride(loader: ClassLoader): Option[Class[?]] =
    @tailrec
    def loop(cls: Class[?]): Option[Class[?]] =
      if cls == null || cls == classOf[ClassLoader] then None
      else
        val overrides = cls.getDeclaredMethods.exists { m =>
          LibraryNameKey(m.getName) == findLibraryKey &&
          m.getParameterCount == 1 &&
          m.getParameterTypes()(0) == classOf[String]
        }
        if overrides then Some(cls)
        else loop(cls.getSuperclass)
    if loader == null then None
    else loop(loader.getClass)

  private[scalus] def checkClassLoaderFindLibrary(
      platform: CryptoPlatform,
      loader: ClassLoader
  ): Either[NativeCryptoProblem, Unit] =
    Either
      .catchOnly[Throwable](findLibraryOverride(loader))
      .leftMap(err =>
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"failed to inspect class loader ${Option(loader).fold("<bootstrap>")(_.getClass.getName)} for findLibrary(String)",
          Some(err)
        )
      )
      .flatMap {
        case Some(cls) =>
          Left(
            NativeCryptoProblem.UnverifiedMapping(
              platform,
              s"class loader ${cls.getName} overrides ClassLoader.findLibrary(String); cannot guarantee verified JNI binding"
            )
          )
        case None => Right(())
      }

  /** Verify that resolving `configuredNativeLoader` through `cryptoJniLoader` (without triggering
    * class initialization) yields the exact same `Class` object (`eq`) whose static `JniExtractor`
    * Scarab configures, preventing layered class-path divergence.
    */
  private[scalus] def checkNativeLoaderIdentity(
      platform: CryptoPlatform,
      cryptoJniLoader: ClassLoader,
      configuredNativeLoader: Class[?]
  ): Either[NativeCryptoProblem, Unit] =
    Either
      .catchOnly[Throwable](
        Class.forName(configuredNativeLoader.getName, false, cryptoJniLoader)
      )
      .leftMap(err =>
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"failed to resolve ${configuredNativeLoader.getName} through CryptoJni's defining class loader",
          Some(err)
        )
      )
      .flatMap { resolved =>
        if resolved eq configuredNativeLoader then Right(())
        else
          Left(
            NativeCryptoProblem.UnverifiedMapping(
              platform,
              s"CryptoJni's defining class loader resolves a distinct ${configuredNativeLoader.getName} " +
                s"(${Option(resolved.getClassLoader).fold("<bootstrap>")(_.toString)}) from the one Scarab configured " +
                s"(${Option(configuredNativeLoader.getClassLoader).fold("<bootstrap>")(_.toString)})"
            )
          )
      }

  /** Directory trust classification for native library search-path traversal (`NOFOLLOW_LINKS`). */
  private[scalus] enum DirectoryTrust:
    /** Owned by `root`, not writable by the current process, and neither group- nor world-writable.
      * Safe both as a leaf search directory and as the parent of an absent component.
      */
    case Strict

    /** Owned by `root`, not writable by the current process, not world-writable, group-writable
      * with POSIX `S_ISVTX` (sticky bit, e.g. multi-user Nix `/nix/store` mode `1775`). POSIX
      * prevents any non-root user from unlinking or renaming an existing root-owned child entry,
      * but does not prevent creating new entries, so it is admissible only as a strict ancestor of
      * an existing root-owned entry — never as a leaf search directory or parent of a missing path.
      */
    case StickyGroupAncestor

  private val stickyBitMask: Int = 0x200

  /** Verify a single existing non-symlink directory component's POSIX ownership and write mode,
    * returning [[DirectoryTrust.Strict]] or [[DirectoryTrust.StickyGroupAncestor]].
    */
  private[scalus] def checkDirectoryTrustLevel(
      platform: CryptoPlatform,
      originalDir: Path,
      component: Path
  ): Either[NativeCryptoProblem, DirectoryTrust] =
    Either
      .catchOnly[Throwable] {
        val uid = Files.getAttribute(component, "unix:uid", LinkOption.NOFOLLOW_LINKS) match
          case n: java.lang.Number => n.longValue()
          case _                   => -1L
        val mode = Files.getAttribute(component, "unix:mode", LinkOption.NOFOLLOW_LINKS) match
          case n: java.lang.Number => n.intValue()
          case _                   => 0
        val perms = Files.getPosixFilePermissions(component, LinkOption.NOFOLLOW_LINKS)
        val writableByProcess = Files.isWritable(component)
        val groupWritable = perms.contains(PosixFilePermission.GROUP_WRITE)
        val otherWritable = perms.contains(PosixFilePermission.OTHERS_WRITE)
        val isSticky = (mode & stickyBitMask) != 0
        classifyDirectoryTrust(
          platform,
          originalDir,
          component,
          uid,
          writableByProcess,
          groupWritable,
          otherWritable,
          isSticky
        )
      }
      .leftMap(err =>
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"failed to verify ownership and permissions of $component for search directory $originalDir",
          Some(err)
        )
      )
      .flatten

  /** Pure POSIX directory trust classification (tested directly across Nix `1775` and hostile
    * permission modes).
    */
  private[scalus] def classifyDirectoryTrust(
      platform: CryptoPlatform,
      originalDir: Path,
      component: Path,
      uid: Long,
      writableByProcess: Boolean,
      groupWritable: Boolean,
      otherWritable: Boolean,
      isSticky: Boolean
  ): Either[NativeCryptoProblem, DirectoryTrust] =
    if uid != 0L || writableByProcess || otherWritable then
      Left(
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"native library search directory $originalDir has untrusted or writable component " +
            s"$component (uid=$uid, writable=$writableByProcess, groupWrite=$groupWritable, " +
            s"otherWrite=$otherWritable, sticky=$isSticky); " +
            "cannot prevent TOCTOU shadowing before CryptoJni initializes"
        )
      )
    else if !groupWritable then Right(DirectoryTrust.Strict)
    else if isSticky then Right(DirectoryTrust.StickyGroupAncestor)
    else
      Left(
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"native library search directory $originalDir has untrusted or writable component " +
            s"$component (uid=$uid, writable=$writableByProcess, groupWrite=$groupWritable, " +
            s"otherWrite=$otherWritable, sticky=$isSticky); " +
            "cannot prevent TOCTOU shadowing before CryptoJni initializes"
        )
      )

  /** Verify that an existing non-directory entry (symlink or regular file) is owned by `root` when
    * traversed beneath a [[DirectoryTrust.StickyGroupAncestor]] directory, so POSIX `S_ISVTX`
    * prevents any non-root user from unlinking or renaming it.
    */
  private def checkRootOwnedEntry(
      platform: CryptoPlatform,
      originalDir: Path,
      entry: Path
  ): Either[NativeCryptoProblem, Unit] =
    Either
      .catchOnly[Throwable] {
        val uid = Files.getAttribute(entry, "unix:uid", LinkOption.NOFOLLOW_LINKS) match
          case n: java.lang.Number => n.longValue()
          case _                   => -1L
        if uid == 0L then Right(())
        else
          Left(
            NativeCryptoProblem.UnverifiedMapping(
              platform,
              s"path component $entry under sticky group-writable directory for $originalDir is " +
                s"not owned by root (uid=$uid); cannot prevent TOCTOU replacement"
            )
          )
      }
      .leftMap(err =>
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"failed to verify owner of $entry for search directory $originalDir",
          Some(err)
        )
      )
      .flatten

  /** Verify a single existing non-symlink directory component has strict trusted ownership (`uid ==
    * 0`) and cannot be written by the current process, group, or others.
    */
  private[scalus] def checkDirectoryTrusted(
      platform: CryptoPlatform,
      originalDir: Path,
      component: Path
  ): Either[NativeCryptoProblem, Unit] =
    checkDirectoryTrustLevel(platform, originalDir, component).flatMap {
      case DirectoryTrust.Strict => Right(())
      case DirectoryTrust.StickyGroupAncestor =>
        Left(
          NativeCryptoProblem.UnverifiedMapping(
            platform,
            s"native library search directory $originalDir has group-writable sticky component " +
              s"$component; strict immutability required"
          )
        )
    }

  /** Refuse any path component containing an embedded/trailing separator `'/'` (such as
    * `UnixPath.getName(i)` returning `"b/"` or `"a/"` for raw `readSymbolicLink` targets containing
    * repeated or trailing slashes, where Linux `lstat("b/")` would follow symlink `b`) (STR-2).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  private def hasEmbeddedSeparator(component: Path): Boolean =
    component.toString.indexOf('/') >= 0

  /** Read no-follow attributes distinguishing confirmed absence (`NoSuchFileException` ->
    * `Right(None)`) from lookup/permission/metadata failures (`Left(UnverifiedMapping)` with
    * cause).
    */
  private[scalus] def readNoFollowAttrs(
      platform: CryptoPlatform,
      originalDir: Path,
      path: Path
  ): Either[NativeCryptoProblem, Option[BasicFileAttributes]] =
    Either
      .catchOnly[Throwable](
        Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      )
      .fold(
        {
          case _: NoSuchFileException => Right(None)
          case err =>
            Left(
              NativeCryptoProblem.UnverifiedMapping(
                platform,
                s"failed to inspect $path while verifying search directory $originalDir",
                Some(err)
              )
            )
        },
        attrs => Right(Some(attrs))
      )

  /** Walk `dir` component-by-component in exact Linux kernel resolution order (never calling
    * `Path.normalize()` up front, never round-tripping `Path` components through `String`, and
    * rejecting raw symlink components with embedded `'/'`), verifying trusted ownership and
    * immutability on every traversed directory and intermediate symlink parent and distinguishing
    * confirmed `NoSuchFileException` from metadata errors via
    * `readAttributes(..., NOFOLLOW_LINKS)`. Does NOT probe for candidate library files.
    *
    * Allows root-owned sticky `GROUP_WRITE` directories (such as multi-user Nix `/nix/store`, mode
    * `1775`) strictly as intermediate ancestors of existing root-owned entries, never as the final
    * search directory or the parent of an absent path component.
    */
  private[scalus] def resolveTrustedDirectory(
      platform: CryptoPlatform,
      dir: Path,
      trustCheck: (CryptoPlatform, Path, Path) => Either[NativeCryptoProblem, Unit]
  ): Either[NativeCryptoProblem, Option[Path]] =
    resolveTrustedDirectoryWithLevel(
      platform,
      dir,
      (p, d, c) => trustCheck(p, d, c).as(DirectoryTrust.Strict)
    )

  private[scalus] def resolveTrustedDirectory(
      platform: CryptoPlatform,
      dir: Path
  ): Either[NativeCryptoProblem, Option[Path]] =
    resolveTrustedDirectoryWithLevel(platform, dir, checkDirectoryTrustLevel)

  private[scalus] def resolveTrustedDirectoryWithLevel(
      platform: CryptoPlatform,
      dir: Path,
      trustLevel: (CryptoPlatform, Path, Path) => Either[NativeCryptoProblem, DirectoryTrust],
      rootOwnerCheck: (CryptoPlatform, Path, Path) => Either[NativeCryptoProblem, Unit] =
        checkRootOwnedEntry
  ): Either[NativeCryptoProblem, Option[Path]] =
    def rawComponents(p: Path): List[Path] =
      (0 until p.getNameCount).map(p.getName).toList

    val abs = dir.toAbsolutePath
    Option(abs.getRoot) match
      case None =>
        Left(
          NativeCryptoProblem.UnverifiedMapping(
            platform,
            s"native library search directory $dir has no root path"
          )
        )
      case Some(root) =>
        val fs = root.getFileSystem
        val emptyPath = fs.getPath("")
        val dotPath = fs.getPath(".")
        val dotDotPath = fs.getPath("..")

        @tailrec
        def walk(
            cur: Path,
            curTrust: DirectoryTrust,
            remaining: List[Path],
            symlinkDepth: Int
        ): Either[NativeCryptoProblem, Option[Path]] =
          remaining match
            case Nil =>
              curTrust match
                case DirectoryTrust.Strict => Right(Some(cur))
                case DirectoryTrust.StickyGroupAncestor =>
                  Left(
                    NativeCryptoProblem.UnverifiedMapping(
                      platform,
                      s"native library search directory $dir resolves to group-writable sticky " +
                        s"directory $cur; cannot serve as a leaf search directory"
                    )
                  )
            case seg :: rest =>
              if hasEmbeddedSeparator(seg) then
                Left(
                  NativeCryptoProblem.UnverifiedMapping(
                    platform,
                    s"path component $seg has an ambiguous separator boundary while verifying search directory $dir"
                  )
                )
              else if seg == emptyPath || seg == dotPath then
                walk(cur, curTrust, rest, symlinkDepth)
              else if seg == dotDotPath then
                val parent = Option(cur.getParent).getOrElse(root)
                trustLevel(platform, dir, parent) match
                  case Left(err)        => Left(err)
                  case Right(nextTrust) => walk(parent, nextTrust, rest, symlinkDepth)
              else
                val next = cur.resolve(seg)
                readNoFollowAttrs(platform, dir, next) match
                  case Left(err) => Left(err)
                  case Right(None) =>
                    curTrust match
                      case DirectoryTrust.Strict =>
                        // Parent `cur` is strictly immutable and `next` is confirmed absent
                        // (`NoSuchFileException`); POSIX lookup terminates here with ENOENT.
                        Right(None)
                      case DirectoryTrust.StickyGroupAncestor =>
                        Left(
                          NativeCryptoProblem.UnverifiedMapping(
                            platform,
                            s"absent path component $next lies beneath group-writable sticky " +
                              s"directory $cur for search directory $dir; cannot prevent TOCTOU creation"
                          )
                        )
                  case Right(Some(attrs)) if attrs.isSymbolicLink =>
                    val ownerOk = curTrust match
                      case DirectoryTrust.Strict              => Right(())
                      case DirectoryTrust.StickyGroupAncestor => rootOwnerCheck(platform, dir, next)
                    ownerOk match
                      case Left(err) => Left(err)
                      case Right(()) =>
                        if symlinkDepth >= 40 then
                          Left(
                            NativeCryptoProblem.UnverifiedMapping(
                              platform,
                              s"native library search directory $dir exceeded symbolic link resolution limit"
                            )
                          )
                        else
                          Either.catchOnly[Throwable](Files.readSymbolicLink(next)) match
                            case Left(err) =>
                              Left(
                                NativeCryptoProblem.UnverifiedMapping(
                                  platform,
                                  s"failed to read symbolic link $next for search directory $dir",
                                  Some(err)
                                )
                              )
                            case Right(rawTarget) =>
                              val targetComps = rawComponents(rawTarget)
                              if rawTarget.isAbsolute then
                                val targetRoot = Option(rawTarget.getRoot).getOrElse(root)
                                trustLevel(platform, dir, targetRoot) match
                                  case Left(err) => Left(err)
                                  case Right(rootTrust) =>
                                    walk(
                                      targetRoot,
                                      rootTrust,
                                      targetComps ++ rest,
                                      symlinkDepth + 1
                                    )
                              else walk(cur, curTrust, targetComps ++ rest, symlinkDepth + 1)
                  case Right(Some(attrs)) if attrs.isDirectory =>
                    trustLevel(platform, dir, next) match
                      case Left(err)        => Left(err)
                      case Right(nextTrust) => walk(next, nextTrust, rest, symlinkDepth)
                  case Right(Some(_)) =>
                    // Regular file or non-directory inside `cur`: ENOTDIR (require root owner if
                    // `cur` is sticky group-writable so no non-root user can unlink/replace it).
                    curTrust match
                      case DirectoryTrust.Strict => Right(None)
                      case DirectoryTrust.StickyGroupAncestor =>
                        rootOwnerCheck(platform, dir, next).as(None)

        trustLevel(platform, dir, root).flatMap(rootTrust =>
          walk(root, rootTrust, rawComponents(abs), 0)
        )

  /** Verify that an existing directory (such as `<java_home>/lib/server` holding `libjvm.so`)
    * actually exists and every traversed component is trusted/immutable, WITHOUT probing it for
    * `libscalus_crypto` candidates.
    */
  private[scalus] def checkExistingTrustedDirectory(
      platform: CryptoPlatform,
      dir: Path
  ): Either[NativeCryptoProblem, Unit] =
    checkExistingTrustedDirectoryWith(resolveTrustedDirectory(platform, dir), dir, platform)

  private[scalus] def checkExistingTrustedDirectory(
      platform: CryptoPlatform,
      dir: Path,
      trustCheck: (CryptoPlatform, Path, Path) => Either[NativeCryptoProblem, Unit]
  ): Either[NativeCryptoProblem, Unit] =
    checkExistingTrustedDirectoryWith(
      resolveTrustedDirectory(platform, dir, trustCheck),
      dir,
      platform
    )

  private def checkExistingTrustedDirectoryWith(
      resolved: Either[NativeCryptoProblem, Option[Path]],
      dir: Path,
      platform: CryptoPlatform
  ): Either[NativeCryptoProblem, Unit] =
    resolved.flatMap {
      case Some(_) => Right(())
      case None =>
        Left(
          NativeCryptoProblem.UnverifiedMapping(
            platform,
            s"required trusted directory $dir does not exist or is not a directory"
          )
        )
    }

  /** Verify a native library search directory (allowing confirmed absence inside a strictly
    * immutable parent) and, when the resolved directory exists, verify no candidate library entry
    * exists there under `NOFOLLOW_LINKS`.
    */
  private[scalus] def checkSearchDirectoryImmutable(
      platform: CryptoPlatform,
      dir: Path
  ): Either[NativeCryptoProblem, Unit] =
    checkSearchDirectoryImmutableWith(resolveTrustedDirectory(platform, dir), dir, platform)

  private[scalus] def checkSearchDirectoryImmutable(
      platform: CryptoPlatform,
      dir: Path,
      trustCheck: (CryptoPlatform, Path, Path) => Either[NativeCryptoProblem, Unit]
  ): Either[NativeCryptoProblem, Unit] =
    checkSearchDirectoryImmutableWith(
      resolveTrustedDirectory(platform, dir, trustCheck),
      dir,
      platform
    )

  private def checkSearchDirectoryImmutableWith(
      resolved: Either[NativeCryptoProblem, Option[Path]],
      dir: Path,
      platform: CryptoPlatform
  ): Either[NativeCryptoProblem, Unit] =
    resolved.flatMap {
      case None => Right(())
      case Some(resolvedDir) =>
        searchFileNames(platform).traverse_ { name =>
          val candidate = resolvedDir.resolve(name)
          readNoFollowAttrs(platform, dir, candidate).flatMap {
            case None => Right(())
            case Some(_) =>
              Left(NativeCryptoProblem.Shadowed(platform, candidate, None))
          }
        }
    }

  private[scalus] def readProcMapsSync(
      platform: CryptoPlatform,
      procMaps: Path
  ): Either[NativeCryptoProblem, String] =
    Either
      .catchOnly[Throwable](Files.readString(procMaps))
      .leftMap(err =>
        NativeCryptoProblem.UnverifiedMapping(
          platform,
          s"failed to read $procMaps",
          Some(err)
        )
      )

  /** Testable verification pipeline enforcing strict side-effect ordering:
    *   1. Verify class loaders BEFORE installing any extractor or initializing `CryptoJni` (neither
    *      `NativeLoader` nor `CryptoJni` overrides `ClassLoader.findLibrary(String)`, and
    *      `CryptoJni` 's defining loader resolves the exact `NativeLoader` class Scarab
    *      configures).
    *   2. Verify mapping inspection (`/proc/self/maps`) is available BEFORE installing any
    *      extractor or initializing `CryptoJni`.
    *   3. Verify every native library search directory (and its ancestor chain) is immutable BEFORE
    *      initializing `CryptoJni`, closing the TOCTOU window for `System.loadLibrary`.
    *   4. Snapshot `/proc/self/maps` BEFORE loading and refuse if any `scalus_crypto*` library is
    *      already mapped.
    *   5. Bind the verified `JniExtractor` (without pre-loading via `System.load`).
    *   6. Initialize `CryptoJni` (`NativeLoader.loadLibrary`).
    *   7. Verify BOTH that `NativeLoader` actually invoked the verified extractor AND that
    *      `/proc/self/maps` gained `verifiedPath` and contains zero other `scalus_crypto*`
    *      basenames BEFORE invoking any known-answer JNI function.
    *   8. Run all 12 known answers.
    */
  private[scalus] def verifyPipeline(
      foundPlatform: CryptoPlatform,
      report: NativeCryptoReport,
      checkClassLoaders: () => Either[NativeCryptoProblem, Unit],
      canVerifyMappings: () => Either[NativeCryptoProblem, Unit],
      checkSearchDirsImmutable: () => Either[NativeCryptoProblem, Unit],
      readMaps: () => Either[NativeCryptoProblem, String],
      bindExtractor: () => Either[NativeCryptoProblem, (Path, () => Boolean)],
      loadCryptoJni: () => Either[NativeCryptoProblem, Unit],
      runKnownAnswers: () => Option[NativeCryptoProblem]
  ): Either[NativeCryptoProblem, NativeCryptoReport] =
    for
      _ <- checkClassLoaders()
      _ <- canVerifyMappings()
      _ <- checkSearchDirsImmutable()
      beforeMaps <- readMaps()
      _ <- extractMappedCryptoLibraries(beforeMaps).headOption match
        case Some(preloaded) =>
          Left(NativeCryptoProblem.Shadowed(foundPlatform, preloaded, None))
        case None => Right(())
      bound <- bindExtractor()
      (verifiedPath, extractorWasCalled) = bound
      _ <- loadCryptoJni()
      _ <- Either.cond(
        extractorWasCalled(),
        (),
        NativeCryptoProblem.UnverifiedMapping(
          foundPlatform,
          "CryptoJni resolved scalus_crypto via System.loadLibrary instead of the verified extractor"
        )
      )
      afterMaps <- readMaps()
      _ <- checkMappedLibraries(beforeMaps, afterMaps, verifiedPath) match
        case MappingCheck.Verified => Right(())
        case MappingCheck.MissingExpected(exp) =>
          Left(
            NativeCryptoProblem.UnverifiedMapping(
              foundPlatform,
              s"verified file $exp was not newly mapped in /proc/self/maps by CryptoJni"
            )
          )
        case MappingCheck.UnexpectedLibrary(unexpected) =>
          Left(NativeCryptoProblem.Shadowed(foundPlatform, unexpected, None))
      _ <- runKnownAnswers().toLeft(())
    yield report

  private def runKnownAnswersSync(): Option[NativeCryptoProblem] =
    def attempt(answer: CryptoKnownAnswer)(check: => Boolean): Option[NativeCryptoProblem] =
      Either
        .catchOnly[Throwable](check)
        .fold(
          e => Some(NativeCryptoProblem.AnswerDefect(answer, e)),
          Option.unless(_)(NativeCryptoProblem.WrongAnswer(answer))
        )
    import KnownAnswers.*
    import CryptoKnownAnswer.*
    attempt(Ed25519Valid)(Sodium.ed25519VerifyDetached(edSig, Array.empty, edKey))
      .orElse(
        attempt(Ed25519Forged)(!Sodium.ed25519VerifyDetached(edSig, Array(0.toByte), edKey))
      )
      .orElse(attempt(EcdsaValid)(JniSecp256k1.ecdsaVerify(ecdsaMsg, ecdsaSig, ecdsaKey)))
      .orElse(
        attempt(EcdsaForged)(!JniSecp256k1.ecdsaVerify(flipped(ecdsaMsg), ecdsaSig, ecdsaKey))
      )
      .orElse(
        attempt(SchnorrValid)(JniSecp256k1.schnorrVerify(schnorrSig, schnorrMsg, schnorrKey))
      )
      .orElse(
        attempt(SchnorrForged)(
          !JniSecp256k1.schnorrVerify(schnorrSig, flipped(schnorrMsg), schnorrKey)
        )
      )
      .orElse(
        attempt(G1Compression)(JniBlst.p1Compress(JniBlst.p1Uncompress(g1)) sameElements g1)
      )
      .orElse(
        attempt(G2Compression)(JniBlst.p2Compress(JniBlst.p2Uncompress(g2)) sameElements g2)
      )
      .orElse {
        lazy val p1 = JniBlst.p1Uncompress(g1)
        lazy val p2 = JniBlst.p2Uncompress(g2)
        lazy val left = JniBlst.millerLoop(JniBlst.p1AddOrDouble(p1, p1), p2)
        attempt(Pairing)(
          JniBlst.finalVerify(left, JniBlst.millerLoop(p1, JniBlst.p2AddOrDouble(p2, p2)))
        ).orElse(attempt(PairingMismatch)(!JniBlst.finalVerify(left, JniBlst.millerLoop(p1, p2))))
      }
      .orElse(
        attempt(G1HashToGroup)(
          JniBlst.p1Compress(JniBlst.p1HashTo(hashMessage, hashDst)) sameElements g1Hashed
        )
      )
      .orElse(
        attempt(G2HashToGroup)(
          JniBlst.p2Compress(JniBlst.p2HashTo(hashMessage, hashDst)) sameElements g2Hashed
        )
      )

  /** Synchronous, synchronized, cached verification gate shared by [[verify]] and
    * [[ensureVerified]]. No public entry point can initialize `CryptoJni` outside this gate.
    */
  private[scalus] def verifySync(): Either[NativeCryptoProblem, NativeCryptoReport] =
    verifiedGate.get() match
      case Some(result) => result
      case None =>
        verifyLock.synchronized {
          verifiedGate.get() match
            case Some(result) => result
            case None =>
              val inputArgs = ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toList
              val startup = extractStartupLibraryPath(inputArgs)
              val startupBoot = extractStartupProperties(inputArgs, "sun.boot.library.path")
              val current = Option(java.lang.System.getProperty("java.library.path")).map(
                LibraryPathValue(_)
              )
              val currentBoot = Option(java.lang.System.getProperty("sun.boot.library.path")).map(
                LibraryPathValue(_)
              )
              val result = for
                foundPlatform <- detectPlatformSync()
                procMaps <- canVerifyMappings(foundPlatform)
                bootstrap <- readBootstrapLibraryPaths(foundPlatform)
                (bootstrapBoot, bootstrapUser) = bootstrap
                _ <- checkStartupPathUnchanged(
                  foundPlatform,
                  "java.library.path",
                  Some(bootstrapUser),
                  current
                )
                _ <- checkStartupPathUnchanged(
                  foundPlatform,
                  "sun.boot.library.path",
                  Some(bootstrapBoot),
                  currentBoot
                )
                dirs = searchDirectories(
                  Some(bootstrapBoot),
                  Some(bootstrapUser),
                  startupBoot,
                  startup,
                  foundPlatform
                )
                located = locateWithBytesSync(dirs, foundPlatform)
                report <- admissible(foundPlatform, located.map(_._1))
                bytes <- located
                  .flatMap(_._2)
                  .toRight(NativeCryptoProblem.Missing(foundPlatform))
                verified <- verifyPipeline(
                  foundPlatform = foundPlatform,
                  report = report,
                  checkClassLoaders = () =>
                    val cryptoJniLoader = classOf[CryptoJni].getClassLoader
                    checkClassLoaderFindLibrary(foundPlatform, classOf[NativeLoader].getClassLoader)
                      .flatMap(_ => checkClassLoaderFindLibrary(foundPlatform, cryptoJniLoader))
                      .flatMap(_ =>
                        checkNativeLoaderIdentity(
                          foundPlatform,
                          cryptoJniLoader,
                          classOf[NativeLoader]
                        )
                      )
                  ,
                  canVerifyMappings = () => Right(()),
                  checkSearchDirsImmutable =
                    () => dirs.traverse_(checkSearchDirectoryImmutable(foundPlatform, _)),
                  readMaps = () => readProcMapsSync(foundPlatform, procMaps),
                  bindExtractor = () => bindVerifiedExtractor(foundPlatform, bytes),
                  loadCryptoJni =
                    () => loaded.left.map(NativeCryptoProblem.NotLoaded(foundPlatform, _)),
                  runKnownAnswers = () => runKnownAnswersSync()
                )
              yield verified
              verifiedGate.set(Some(result))
              result
        }

  /** Full lazy start-up check: verify startup paths, locate and hash the resource before
    * initialising `CryptoJni`, bind `NativeLoader` to the exact verified file, and verify all 12
    * known answers.
    */
  def verify[F[_]: Sync](using Raise[F, NativeCryptoProblem]): F[NativeCryptoReport] =
    Sync[F].blocking(verifySync()).flatMap(_.fold(Raise[F, NativeCryptoProblem].raise, _.pure[F]))

  private def flipped(bytes: Array[Byte]): Array[Byte] =
    bytes.updated(0, (bytes(0) ^ 1).toByte)

  private[scalus] object KnownAnswers:
    def hex(s: String): Array[Byte] =
      s.grouped(2).map(java.lang.Integer.parseInt(_, 16).toByte).toArray

    // RFC 8032 section 7.1, test 1: empty message
    val edKey: Array[Byte] = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    val edSig: Array[Byte] = hex(
      "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
    )
    // Low-s RFC 6979 secp256k1 ECDSA vector
    val ecdsaKey: Array[Byte] =
      hex("032c8c31fc9f990c6b55e3865a184a4ce50e09481f2eaeb3e60ec1cea13a6ae645")
    val ecdsaMsg: Array[Byte] =
      hex("d3444c2dad5f0229ca3e517eddddc8f61f53e804d8a0edb42c2d7bdb5dd05c00")
    val ecdsaSig: Array[Byte] = hex(
      "8ad800aa3946be07783be773436ead22f22b73610b217c51ff5e8da49fff2c10608619f6544f56929c3777e59a4b8f139b3d74a7393387271c8f49f2959cefe7"
    )
    // BIP-340 test vector 0
    val schnorrKey: Array[Byte] =
      hex("f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9")
    val schnorrMsg: Array[Byte] = Array.fill[Byte](32)(0)
    val schnorrSig: Array[Byte] = hex(
      "e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca821525f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0"
    )
    // Compressed BLS12-381 generators (draft-irtf-cfrg-pairing-friendly-curves)
    val g1: Array[Byte] = hex(
      "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb"
    )
    val g2: Array[Byte] = hex(
      "93e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049334cf11213945d57e5ac7d055d042b7e024aa2b2f08f0a91260805272dc51051c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8"
    )
    // Pinned Haskell reference outputs for message 0x3f and non-ASCII DST 0x90
    // (fixtures/reference/plutus-boundaries/hash-vectors.jsonl)
    val hashMessage: Array[Byte] = Array(0x3f.toByte)
    val hashDst: Array[Byte] = Array(0x90.toByte)
    val g1Hashed: Array[Byte] = hex(
      "b35ffb9cff40045da92d89f5f0227351b62c8d37037e8469ad925ce5f9ae291fe205a106683e0fc6af59e72ad1caecb9"
    )
    val g2Hashed: Array[Byte] = hex(
      "ae595116abcb38c626713d756045cd7fb9e7a695b1d5fad4e023bbe12bd6ea3ab9d9e1fc0b06ecc7a6fc56cb1a5cfa1f1162e00ce1b462344cd6ac25dd6fa6bb515666bba7726eaf24cd4752691df3b56752f93d270e91635bd2e042cafa0ee5"
    )
