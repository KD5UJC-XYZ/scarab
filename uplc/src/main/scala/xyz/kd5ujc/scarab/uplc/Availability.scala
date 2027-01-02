// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import xyz.kd5ujc.scarab.crypto.pq.PqPlutusBuiltins
import xyz.kd5ujc.scarab.uplc.DefaultFun.*

/** What a script of a ledger language may use at a protocol version: the ledger languages, the
  * builtins, the Plutus Core versions and the decoder's size bounds, transcribed from
  * `PlutusLedgerApi/Common/Versions.hs` of plutus 1.70.0.0 (`507cab8c`), with the refusals of the
  * ledger's decoder (`Common/SerialisedScript.hs:195-266`, `Common/Eval.hs:107-130`) and of the
  * Flat decoder (`UntypedPlutusCore/Core/Instance/Flat.hs:167-185`) as typed cases.
  *
  * Plutus 1.71.0.0 (`261766ad`) changes only the program versions ([[versionIntroductions]]): the
  * builtins, the bounds and the decoders are 1.70.0.0's. A script's builtins and versions are those
  * of the language it is evaluated as ([[PlutusLanguage.evaluatedAs]]): Scarab decodes a V4 script
  * with plutus's V3 functions, as cardano-ledger 9df9f98c did, where fa5547e6 decodes it with V4's
  * (`PV4.deserialiseScript`, `Plutus/Language.hs:597-598` at fa5547e6), a difference #1573 records
  * as equal at protocol 12. Plutus's own V4 rows are transcribed too ([[introductions]]); from
  * protocol 12, the first at which a V4 script decodes, they equal V3's.
  */
object Availability:

  /** The batches of builtins in the order they were released (`Versions.hs:156-313`, plutus
    * 1.70.0.0).
    */
  enum Batch(val builtins: Vector[DefaultFun]):
    /** `Versions.hs:156-209` of plutus 1.70.0.0. */
    case Batch1
        extends Batch(
          Vector(
            AddInteger,
            SubtractInteger,
            MultiplyInteger,
            DivideInteger,
            QuotientInteger,
            RemainderInteger,
            ModInteger,
            EqualsInteger,
            LessThanInteger,
            LessThanEqualsInteger,
            AppendByteString,
            ConsByteString,
            SliceByteString,
            LengthOfByteString,
            IndexByteString,
            EqualsByteString,
            LessThanByteString,
            LessThanEqualsByteString,
            Sha2_256,
            Sha3_256,
            Blake2b_256,
            VerifyEd25519Signature,
            AppendString,
            EqualsString,
            EncodeUtf8,
            DecodeUtf8,
            IfThenElse,
            ChooseUnit,
            Trace,
            FstPair,
            SndPair,
            ChooseList,
            MkCons,
            HeadList,
            TailList,
            NullList,
            ChooseData,
            ConstrData,
            MapData,
            ListData,
            IData,
            BData,
            UnConstrData,
            UnMapData,
            UnListData,
            UnIData,
            UnBData,
            EqualsData,
            MkPairData,
            MkNilData,
            MkNilPairData
          )
        )

    /** `Versions.hs:212-214` of plutus 1.70.0.0. */
    case Batch2 extends Batch(Vector(SerialiseData))

    /** `Versions.hs:217-219` of plutus 1.70.0.0. */
    case Batch3
        extends Batch(Vector(VerifyEcdsaSecp256k1Signature, VerifySchnorrSecp256k1Signature))

    /** `Versions.hs:226-247` of plutus 1.70.0.0. */
    case Batch4a
        extends Batch(
          Vector(
            Bls12_381_G1_add,
            Bls12_381_G1_neg,
            Bls12_381_G1_scalarMul,
            Bls12_381_G1_equal,
            Bls12_381_G1_hashToGroup,
            Bls12_381_G1_compress,
            Bls12_381_G1_uncompress,
            Bls12_381_G2_add,
            Bls12_381_G2_neg,
            Bls12_381_G2_scalarMul,
            Bls12_381_G2_equal,
            Bls12_381_G2_hashToGroup,
            Bls12_381_G2_compress,
            Bls12_381_G2_uncompress,
            Bls12_381_millerLoop,
            Bls12_381_mulMlResult,
            Bls12_381_finalVerify,
            Keccak_256,
            Blake2b_224
          )
        )

    /** `Versions.hs:263-265` of plutus 1.70.0.0. */
    case Batch4b extends Batch(Vector(IntegerToByteString, ByteStringToInteger))

    /** `Versions.hs:272-286` of plutus 1.70.0.0. */
    case Batch5
        extends Batch(
          Vector(
            AndByteString,
            OrByteString,
            XorByteString,
            ComplementByteString,
            ReadBit,
            WriteBits,
            ReplicateByte,
            ShiftByteString,
            RotateByteString,
            CountSetBits,
            FindFirstSetBit,
            Ripemd_160
          )
        )

    /** `Versions.hs:291-307` of plutus 1.70.0.0. */
    case Batch6
        extends Batch(
          Vector(
            ExpModInteger,
            DropList,
            LengthOfArray,
            ListToArray,
            IndexArray,
            Bls12_381_G1_multiScalarMul,
            Bls12_381_G2_multiScalarMul,
            InsertCoin,
            LookupCoin,
            UnionValue,
            ValueContains,
            ValueData,
            UnValueData,
            ScaleValue
          )
        )

    /** Implemented but approved for no protocol version up to plutus 1.72.0.0
      * (`Versions.hs:311-313`, plutus 1.70.0.0); from protocol 12 in 1.73.0.0 ([[introductions]]).
      */
    case Batch7
        extends Batch(Vector(MultiIndexArray, Policies, AssetCount, KeepPolicies, DropPolicies))

  /** When a feature arrives: at a protocol version, or at `futurePV`
    * (`ProtocolVersions.hs:124-125`, `MajorProtocolVersion maxBound`, plutus 1.70.0.0). The
    * reference's `collectUpTo` includes a `futurePV` feature when asked at `maxBound` itself
    * (`Common/Versions.hs:127-135`); this model's protocol versions stop well below that (see
    * [[ProtocolMajor]]), so here no protocol version reaches it.
    */
  enum Arrival:
    case At(protocol: ProtocolMajor)
    case Future

    def reachedBy(protocol: ProtocolMajor): Boolean = this match
      case At(p)  => p.value <= protocol.value
      case Future => false

  import Batch.*
  import Arrival.*

  /** `builtinsIntroducedIn` (`Versions.hs:320-351`, plutus 1.70.0.0), for plutus's own ledger
    * language, as the release has it: batch 7 at `futurePV` up to 1.72.0.0, and from protocol 12 in
    * every language in 1.73.0.0 (`Versions.hs:322-349` at `88917934`, plutus #8006), PlutusV4's in
    * the entry of protocol 12 with the other batches.
    */
  def introductions(
      language: PlutusLanguage
  )(using release: PlutusRelease): Vector[(Arrival, Vector[Batch])] =
    val batch7: Arrival = release match
      case PlutusRelease.Plutus1_71 | PlutusRelease.Plutus1_72 => Future
      case PlutusRelease.Plutus1_73                            => At(ProtocolMajor.Dijkstra)
    language match
      case PlutusLanguage.V1 =>
        Vector(
          At(ProtocolMajor.Alonzo) -> Vector(Batch1),
          At(ProtocolMajor.VanRossem) -> Vector(Batch2, Batch3, Batch4a, Batch4b, Batch5, Batch6),
          batch7 -> Vector(Batch7)
        )
      case PlutusLanguage.V2 =>
        Vector(
          At(ProtocolMajor.Vasil) -> Vector(Batch1, Batch2),
          At(ProtocolMajor.Valentine) -> Vector(Batch3),
          At(ProtocolMajor.Plomin) -> Vector(Batch4b),
          At(ProtocolMajor.VanRossem) -> Vector(Batch4a, Batch5, Batch6),
          batch7 -> Vector(Batch7)
        )
      case PlutusLanguage.V3 =>
        Vector(
          At(ProtocolMajor.Chang) -> Vector(Batch1, Batch2, Batch3, Batch4a, Batch4b),
          At(ProtocolMajor.Plomin) -> Vector(Batch5),
          At(ProtocolMajor.VanRossem) -> Vector(Batch6),
          batch7 -> Vector(Batch7)
        )
      case PlutusLanguage.V4 =>
        Vector(
          At(ProtocolMajor.Dijkstra) -> Vector(
            Batch1,
            Batch2,
            Batch3,
            Batch4a,
            Batch4b,
            Batch5,
            Batch6
          ),
          batch7 -> Vector(Batch7)
        )

  /** `plcVersionsIntroducedIn` (`Versions.hs:362-385`, plutus 1.71.0.0 `261766ad`), for plutus's
    * own ledger language. 1.71.0.0 adds version 1.2.0 to every language from protocol 12
    * (`Versions.hs:369,375,380,384`); the rows below 12 are 1.70.0.0's (`Versions.hs:362-382` at
    * `507cab8c`).
    */
  def versionIntroductions(language: PlutusLanguage): Vector[(Arrival, Vector[ProgramVersion])] =
    language match
      case PlutusLanguage.V1 | PlutusLanguage.V2 =>
        val first =
          if language == PlutusLanguage.V1 then ProtocolMajor.Alonzo else ProtocolMajor.Vasil
        Vector(
          At(first) -> Vector(ProgramVersion.V1_0_0),
          At(ProtocolMajor.VanRossem) -> Vector(ProgramVersion.V1_1_0),
          At(ProtocolMajor.Dijkstra) -> Vector(ProgramVersion.V1_2_0)
        )
      case PlutusLanguage.V3 =>
        Vector(
          At(ProtocolMajor.Chang) -> Vector(ProgramVersion.V1_0_0, ProgramVersion.V1_1_0),
          At(ProtocolMajor.Dijkstra) -> Vector(ProgramVersion.V1_2_0)
        )
      case PlutusLanguage.V4 =>
        Vector(
          At(ProtocolMajor.Dijkstra) -> Vector(
            ProgramVersion.V1_0_0,
            ProgramVersion.V1_1_0,
            ProgramVersion.V1_2_0
          )
        )

  /** `ledgerLanguageIntroducedIn` (`Versions.hs:109-114`, plutus 1.70.0.0); for V4 also the
    * ledger's own guard.
    */
  def languageIntroducedIn(language: PlutusLanguage): ProtocolMajor = language match
    case PlutusLanguage.V1 => ProtocolMajor.Alonzo
    case PlutusLanguage.V2 => ProtocolMajor.Vasil
    case PlutusLanguage.V3 => ProtocolMajor.Chang
    case PlutusLanguage.V4 => ProtocolMajor.Dijkstra

  /** `builtinsAvailableIn` (`Versions.hs:355-356`, plutus 1.70.0.0) of the language a script of
    * `language` is evaluated as, and the CIP-0206 builtins where the network opens them
    * ([[prototype]]).
    */
  def builtins(language: PlutusLanguage, protocol: ProtocolMajor)(using
      PlutusRelease
  )(using PqPlutusBuiltins): Set[DefaultFun] =
    introductions(language.evaluatedAs)
      .collect { case (arrival, batches) if arrival.reachedBy(protocol) => batches }
      .flatten
      .flatMap(_.builtins)
      .toSet ++ prototype(language)

  /** The CIP-0206 builtins a script of `language` may use: on a network that opens them, in
    * PlutusV3 and PlutusV4 at every protocol version, and in no other language (plutigo 5a9a468
    * `IsCIP0206PrototypeBuiltin`, `builtin/availability.go:335-342`, asked by the decoder's
    * `contextChecks.builtin`, `syn/program_validation.go:157-169`); none elsewhere. A Deviation of
    * the pq-prototype branch: no plutus release has them ([[DefaultFun.Prototype]]).
    */
  def prototype(language: PlutusLanguage)(using builtins: PqPlutusBuiltins): Set[DefaultFun] =
    builtins match
      case PqPlutusBuiltins.Closed => Set.empty
      case PqPlutusBuiltins.Cip0206 =>
        language match
          case PlutusLanguage.V3 | PlutusLanguage.V4 => DefaultFun.Prototype
          case PlutusLanguage.V1 | PlutusLanguage.V2 => Set.empty

  def allows(language: PlutusLanguage, protocol: ProtocolMajor, fun: DefaultFun)(using
      PlutusRelease
  )(using PqPlutusBuiltins): Boolean =
    builtins(language, protocol).contains(fun)

  /** `plcVersionsAvailableIn` (`Versions.hs:386-387`, plutus 1.70.0.0) of the language a script is
    * evaluated as.
    */
  def programVersions(language: PlutusLanguage, protocol: ProtocolMajor): Set[ProgramVersion] =
    versionIntroductions(language.evaluatedAs)
      .collect { case (arrival, vs) if arrival.reachedBy(protocol) => vs }
      .flatten
      .toSet

  /** The bounds of the ledger's decoder on the number of tags of a constant's type
    * ([[DefaultUni.size]]) and of fields of a `constr`: `maxBoundsByPV` (`Versions.hs:389-399`,
    * plutus 1.70.0.0, the same in 1.71.0.0), or none where a release does not bound them at the
    * protocol (the reference's `maxBound`, which no script reaches).
    */
  final case class MaxBounds(typeTags: Option[Int], constrFields: Option[Int])

  /** The bounds a release applies at `protocol`. Up to 1.71.0.0 they hold from protocol 11 only
    * (`maxBoundsByPV`, `Versions.hs:389-399` at `507cab8c`, `:392-402` at `261766ad`); 1.72.0.0
    * makes them constants that hold at every protocol (`maxHeaderSize`, `maxConstrFields`,
    * `Versions.hs:391-395`, `SerialisedScript.hs:204-231`, plutus `152220ae`, #7973).
    */
  def maxBounds(protocol: ProtocolMajor)(using release: PlutusRelease): MaxBounds =
    release match
      case PlutusRelease.Plutus1_71 =>
        if protocol.value >= ProtocolMajor.VanRossem.value then Bounded else MaxBounds(None, None)
      case PlutusRelease.Plutus1_72 | PlutusRelease.Plutus1_73 => Bounded

  /** 32 tags of a type and 1,024 fields of a `constr`. */
  private val Bounded: MaxBounds = MaxBounds(Some(32), Some(1024))

  /** Why a script is refused before it runs. */
  enum Refusal:
    /** `LedgerLanguageNotAvailableError` (`SerialisedScript.hs:256-259`, plutus 1.70.0.0). */
    case LanguageNotAvailable(
        language: PlutusLanguage,
        introducedIn: ProtocolMajor,
        protocol: ProtocolMajor
    )

    /** `checkBuiltin` (`SerialisedScript.hs:216-225`, plutus 1.70.0.0). */
    case BuiltinNotAvailable(fun: DefaultFun, language: PlutusLanguage, protocol: ProtocolMajor)

    /** `checkConstant` (`SerialisedScript.hs:207-214`, plutus 1.70.0.0; `:204-211` at 1.72.0.0,
      * whose text names the bound and not the protocol): a constant's type has more tags than
      * allowed.
      */
    case ConstantTypeTooLarge(typeTags: Int, bound: Int, protocol: ProtocolMajor)

    /** `checkConstr` (`SerialisedScript.hs:227-234`, plutus 1.70.0.0; `:224-231` at 1.72.0.0, whose
      * text names the bound and not the protocol).
      */
    case ConstrTooManyFields(fields: Int, bound: Int, protocol: ProtocolMajor)

    /** `constr` in a program older than 1.1.0 (`Flat.hs:167-171`, plutus 1.70.0.0). */
    case ConstrBeforeVersion(version: ProgramVersion)

    /** `case` in a program older than 1.1.0 (`Flat.hs:181-184`, plutus 1.70.0.0). */
    case CaseBeforeVersion(version: ProgramVersion)

    /** `PlutusCoreLanguageNotAvailableError` (`Eval.hs:124-127`, plutus 1.70.0.0), a phase-2
      * failure.
      */
    case ProgramVersionNotAvailable(
        version: ProgramVersion,
        language: PlutusLanguage,
        protocol: ProtocolMajor
    )

  def checkLanguage(language: PlutusLanguage, protocol: ProtocolMajor): Either[Refusal, Unit] =
    val introduced = languageIntroducedIn(language)
    Either.cond(
      introduced.value <= protocol.value,
      (),
      Refusal.LanguageNotAvailable(language, introduced, protocol)
    )

  def checkBuiltin(
      language: PlutusLanguage,
      protocol: ProtocolMajor,
      fun: DefaultFun
  )(using PlutusRelease)(using PqPlutusBuiltins): Either[Refusal, Unit] =
    Either.cond(
      allows(language, protocol, fun),
      (),
      Refusal.BuiltinNotAvailable(fun, language, protocol)
    )

  def checkConstantType(protocol: ProtocolMajor, uni: DefaultUni)(using
      PlutusRelease
  ): Either[Refusal, Unit] =
    maxBounds(protocol).typeTags.filter(bound => uni.size > bound) match
      case Some(bound) => Left(Refusal.ConstantTypeTooLarge(uni.size, bound, protocol))
      case None        => Right(())

  def checkConstrFields(protocol: ProtocolMajor, fields: Int)(using
      PlutusRelease
  ): Either[Refusal, Unit] =
    maxBounds(protocol).constrFields.filter(bound => fields > bound) match
      case Some(bound) => Left(Refusal.ConstrTooManyFields(fields, bound, protocol))
      case None        => Right(())

  def checkConstr(version: ProgramVersion): Either[Refusal, Unit] =
    Either.cond(version.allowsConstrAndCase, (), Refusal.ConstrBeforeVersion(version))

  def checkCase(version: ProgramVersion): Either[Refusal, Unit] =
    Either.cond(version.allowsConstrAndCase, (), Refusal.CaseBeforeVersion(version))

  def checkProgramVersion(
      language: PlutusLanguage,
      protocol: ProtocolMajor,
      version: ProgramVersion
  ): Either[Refusal, Unit] =
    Either.cond(
      programVersions(language, protocol).contains(version),
      (),
      Refusal.ProgramVersionNotAvailable(version, language, protocol)
    )
