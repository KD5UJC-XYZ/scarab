// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.conformance

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, DomainError, Node, Rational, Value}

/** The values of the certificate rules of r2rationality/cardano-ledger-dataset as its CDDL writes
  * them (`cddl/conway/certificates.cddl`, `environments.cddl`, `primitives.cddl`,
  * `protocol-parameters.cddl` and `governance.cddl` 's `gov-vote`): spec-shaped, with numeric
  * credentials, pool identifiers and coins. Each is read from its CBOR as the dataset's
  * `typed.decode` reads an input (`scripts/cbor.py`'s `decode` and `typed.py` 's `normalized`,
  * cardano-ledger-dataset f8ee225f): positional records; every head the shortest for its argument
  * and every item definite, a tag 2 bignum's payload included; a map's keys in strictly ascending
  * order of their encoded bytes; a set in any order without a repeated member; a fraction reduced
  * with a positive denominator; and each number within its CDDL range (`uint` and `epoch` below
  * 2^64, `execution-units` below 2^63, `protocol-version` at most 12 and 2^32 - 1, an enumeration
  * among its constructors). The states are written in the dataset's canonical form
  * (`scripts/cbor.py` and `typed.py` 's `normalized`): the shortest heads, an integer past `uint64`
  * a tag 2 bignum, map entries sorted by their encoded key and set members by their encoded bytes,
  * in unsigned lexicographic order.
  *
  * The readers follow the schema, so their depth is the schema's, never the input's.
  */
object SpecCertificates:

  /** Why bytes are not a value of the schema. `at` names the CDDL rule being read, for the
    * diagnostic only.
    */
  enum Malformed extends DomainError:
    case Syntax(cause: Cbor.Error)
    case NonMinimal(at: String)
    case Indefinite(at: String)
    case Unordered(at: String)
    case Range(at: String, value: BigInt, max: BigInt)
    case NotUnsigned(at: String)
    case NotText(at: String)
    case NotArray(at: String)
    case Arity(at: String, expected: Int, found: Int)
    case NotMap(at: String)
    case RepeatedKey(at: String)
    case RepeatedMember(at: String)
    case UnknownConstructor(at: String, tag: BigInt)
    case NotFraction(at: String)
    case NotReduced(at: String)
    case Constant(at: String)

    def message: String = this match
      case Syntax(cause)               => s"not CBOR: $cause"
      case NonMinimal(at)              => s"$at: a head longer than its argument needs"
      case Indefinite(at)              => s"$at: an indefinite-length item"
      case Unordered(at)               => s"$at: map keys not in ascending order of their bytes"
      case Range(at, v, max)           => s"$at: $v is above $max"
      case NotUnsigned(at)             => s"$at: not an unsigned integer"
      case NotText(at)                 => s"$at: not a text string"
      case NotArray(at)                => s"$at: not a definite array"
      case Arity(at, expected, found)  => s"$at: $found items, $expected expected"
      case NotMap(at)                  => s"$at: not a definite map"
      case RepeatedKey(at)             => s"$at: a key is repeated"
      case RepeatedMember(at)          => s"$at: a member is repeated"
      case UnknownConstructor(at, tag) => s"$at: no constructor $tag"
      case NotFraction(at)             => s"$at: not a tag 30 fraction with a positive denominator"
      case NotReduced(at)              => s"$at: a fraction not in lowest terms"
      case Constant(at)                => s"$at: not the schema's constant"

  type Read[A] = Either[Malformed, A]

  // ---- the values

  /** `spec-credential`. */
  enum Credential derives CanEqual:
    case KeyHashObj(id: BigInt)
    case ScriptObj(id: BigInt)

  /** `vote-delegation`. */
  enum VoteDelegation derives CanEqual:
    case VDelegCredential(credential: Credential)
    case VDelegAbstain
    case VDelegNoConfidence

  /** `pool-parameters`. */
  final case class PoolParameters(
      owners: Set[BigInt],
      cost: BigInt,
      margin: Rational,
      pledge: BigInt,
      rewardAccount: Credential
  ) derives CanEqual

  /** `spec-anchor`. */
  final case class Anchor(url: String, hash: BigInt) derives CanEqual

  /** `spec-certificate`. */
  enum Certificate derives CanEqual:
    case Reg(credential: Credential, deposit: BigInt)
    case Dereg(credential: Credential, deposit: Option[BigInt])
    case Delegate(
        credential: Credential,
        vote: Option[VoteDelegation],
        pool: Option[BigInt],
        deposit: BigInt
    )
    case Regpool(pool: BigInt, parameters: PoolParameters)
    case Retirepool(pool: BigInt, epoch: BigInt)
    case Regdrep(credential: Credential, deposit: BigInt, anchor: Anchor)
    case Deregdrep(credential: Credential, deposit: BigInt)
    case Ccreghot(cold: Credential, hot: Option[Credential])

  /** `deleg-state`. */
  final case class DelegState(
      voteDelegs: Map[Credential, VoteDelegation],
      stakeDelegs: Map[Credential, BigInt],
      rewards: Map[Credential, BigInt]
  ) derives CanEqual

  /** `pool-state`. */
  final case class PoolState(
      pools: Map[BigInt, PoolParameters],
      futurePools: Map[BigInt, PoolParameters],
      retiring: Map[BigInt, BigInt]
  ) derives CanEqual

  /** `governance-cert-state`. */
  final case class GovCertState(
      dreps: Map[Credential, BigInt],
      ccHotKeys: Map[Credential, Option[Credential]]
  ) derives CanEqual

  /** `cert-state`. */
  final case class CertState(d: DelegState, p: PoolState, g: GovCertState) derives CanEqual

  /** `protocol-version`. */
  final case class ProtocolVersion(major: BigInt, minor: BigInt) derives CanEqual

  /** `execution-units`. */
  final case class ExecutionUnits(mem: BigInt, steps: BigInt) derives CanEqual

  /** `protocol-parameters`, every field in the record's order. `ppPrices` is always `[]` and each
    * cost model `[language, []]` by the schema, so neither has a field.
    */
  final case class ProtocolParameters(
      maxBlockSize: BigInt,
      maxTxSize: BigInt,
      maxHeaderSize: BigInt,
      maxValSize: BigInt,
      maxCollateralInputs: BigInt,
      maxTxExUnits: ExecutionUnits,
      maxBlockExUnits: ExecutionUnits,
      pv: ProtocolVersion,
      a: BigInt,
      b: BigInt,
      keyDeposit: BigInt,
      poolDeposit: BigInt,
      monetaryExpansion: Rational,
      treasuryCut: Rational,
      coinsPerUTxOByte: BigInt,
      minFeeRefScriptCoinsPerByte: Rational,
      maxRefScriptSizePerTx: BigInt,
      maxRefScriptSizePerBlock: BigInt,
      refScriptCostStride: BigInt,
      refScriptCostMultiplier: Rational,
      minUTxOValue: BigInt,
      a0: Rational,
      eMax: BigInt,
      nOpt: BigInt,
      collateralPercentage: BigInt,
      costModelLanguages: Vector[BigInt],
      drepThresholds: Vector[Rational],
      poolThresholds: Vector[Rational],
      govActionLifetime: BigInt,
      govActionDeposit: BigInt,
      drepDeposit: BigInt,
      drepActivity: BigInt,
      ccMinSize: BigInt,
      ccMaxTermLength: BigInt
  ) derives CanEqual

  /** `deleg-env`. */
  final case class DelegEnv(
      pparams: ProtocolParameters,
      pools: Map[BigInt, PoolParameters],
      delegatees: Set[Credential]
  ) derives CanEqual

  /** `reward-address`. */
  final case class RewardAddress(network: BigInt, stake: Credential) derives CanEqual

  /** `role`. */
  enum Role derives CanEqual:
    case CC, DRep, SPO

  /** `gov-vote`: the action, the voter's role and credential, the vote (`0` No, `1` Yes, `2`
    * Abstain) and the anchor.
    */
  final case class GovVote(
      action: (BigInt, BigInt),
      role: Role,
      voter: Credential,
      vote: Int,
      anchor: Option[Anchor]
  ) derives CanEqual

  /** `cert-env`. */
  final case class CertEnv(
      epoch: BigInt,
      pparams: ProtocolParameters,
      votes: Vector[GovVote],
      withdrawals: Map[RewardAddress, BigInt],
      coldCreds: Set[Credential]
  ) derives CanEqual

  // ---- reading

  /** The one item of `bytes`. The dataset writes no floats and no simple values but `null`, and the
    * codec's default limits refuse both.
    */
  def item(bytes: Bytes): Read[Node] =
    Cbor.decode(bytes, Cbor.Limits.Unbounded).leftMap(Malformed.Syntax(_))

  private val MaxUInt = (BigInt(1) << 64) - 1

  /** The least argument each long head may carry: `cbor.py` 's `sequence` refuses a head of 1, 2, 4
    * or 8 bytes whose argument a shorter one holds.
    */
  private val minimumArgument = Vector(24L, 256L, 1L << 16, 1L << 32)

  /** `n` 's head is the shortest for its argument and `n` is definite. A node built by hand has no
    * original bytes and was written so.
    */
  private def head(at: String)(n: Node): Read[Unit] =
    val o = n.original
    o.headOption.map(_ & 31) match
      case Some(31) => Left(Malformed.Indefinite(at))
      case Some(ai) if ai >= 24 && ai <= 27 =>
        val width = 1 << (ai - 24)
        o.bigEndian(1, width) match
          case Some(arg) if java.lang.Long.compareUnsigned(arg, minimumArgument(ai - 24)) < 0 =>
            Left(Malformed.NonMinimal(at))
          case _ => Right(())
      case _ => Right(())

  /** `unsigned` (and `spec-coin`): a native unsigned integer, or a tag 2 bignum of a definite byte
    * string past `uint64` (`cbor.py`'s `sequence`).
    */
  def unsigned(at: String)(n: Node): Read[BigInt] =
    head(at)(n) *> (n.value match
      case Value.UInt(v) => Right(v)
      case Value.Tag(t, inner) if t == 2 =>
        head(at)(inner) *> (inner.value match
          case Value.ByteString(b) if b.size > 8 && b.headOption.exists(_ != 0) =>
            Right(BigInt(1, b.toArray)).filterOrElse(_ > MaxUInt, Malformed.NotUnsigned(at))
          case _ => Left(Malformed.NotUnsigned(at)))
      case _ => Left(Malformed.NotUnsigned(at)))

  /** A CDDL range `0 .. max` (and `uint`, `epoch` and `slot`, `0 .. 2^64 - 1`). */
  def upTo(at: String, max: BigInt)(n: Node): Read[BigInt] =
    unsigned(at)(n).flatMap(v => Either.cond(v <= max, v, Malformed.Range(at, v, max)))

  /** `uint` and `epoch`: below 2^64. */
  def uint(at: String)(n: Node): Read[BigInt] = upTo(at, MaxUInt)(n)

  /** An enumeration of `size` constructors. */
  private def enumeration(at: String, size: Int)(n: Node): Read[Int] =
    unsigned(at)(n).flatMap(v =>
      Either.cond(v < size, v.toInt, Malformed.UnknownConstructor(at, v))
    )

  private def text(at: String)(n: Node): Read[String] =
    head(at)(n) *> (n.value match
      case Value.Text(s) => Right(s)
      case _             => Left(Malformed.NotText(at)))

  private def array(at: String)(n: Node): Read[Vector[Node]] =
    head(at)(n) *> (n.value match
      case Value.Arr(xs) => Right(xs)
      case _             => Left(Malformed.NotArray(at)))

  private def record(at: String, size: Int)(n: Node): Read[Vector[Node]] =
    array(at)(n).flatMap(xs => Either.cond(xs.size == size, xs, Malformed.Arity(at, size, xs.size)))

  private def isNull(n: Node): Boolean = n.value match
    case Value.Null => true
    case _          => false

  private def optional[A](at: String)(read: Node => Read[A])(n: Node): Read[Option[A]] =
    if isNull(n) then head(at)(n).as(None) else read(n).map(Some(_))

  /** The keys of a map in strictly ascending order of their encoded bytes, as `cbor.py` 's
    * `sequence` requires of an input: an equal pair is a repeated key. A key built by hand has no
    * original bytes and is compared by its canonical encoding.
    */
  private def ordered(at: String)(keys: Vector[Node]): Read[Unit] =
    def encoded(k: Node): Bytes = if k.original.nonEmpty then k.original else sortKey(k)
    keys
      .zip(keys.drop(1))
      .traverse_ { (a, b) =>
        val c = encoded(a).compareTo(encoded(b))
        if c < 0 then Right(())
        else if c == 0 then Left(Malformed.RepeatedKey(at))
        else Left(Malformed.Unordered(at))
      }

  /** `{* k => v}`: a definite map, its keys in ascending order of their bytes, none twice. */
  private def mapOf[K, V](at: String)(key: Node => Read[K], value: Node => Read[V])(
      n: Node
  ): Read[Map[K, V]] =
    head(at)(n) *> (n.value match
      case Value.Map(kvs) =>
        ordered(at)(kvs.map(_._1)) *>
          kvs.traverse((k, v) => (key(k), value(v)).tupled).flatMap { pairs =>
            val m = pairs.toMap
            Either.cond(m.size == pairs.size, m, Malformed.RepeatedKey(at))
          }
      case _ => Left(Malformed.NotMap(at)))

  /** `spec-set<a>`: an array, its members in any order, none twice. */
  private def setOf[A](at: String)(member: Node => Read[A])(n: Node): Read[Set[A]] =
    array(at)(n).flatMap(_.traverse(member)).flatMap { xs =>
      val s = xs.toSet
      Either.cond(s.size == xs.size, s, Malformed.RepeatedMember(at))
    }

  /** `fraction`: tag 30 over `[numerator, denominator]`, the numerator at least zero, the
    * denominator above zero, in lowest terms (`typed.py`'s `normalized`).
    */
  def fraction(at: String)(n: Node): Read[Rational] =
    head(at)(n) *> (n.value match
      case Value.Tag(t, inner) if t == 30 =>
        record(at, 2)(inner).flatMap { xs =>
          (unsigned(at)(xs(0)), unsigned(at)(xs(1))).tupled.flatMap { (num, den) =>
            if den == 0 then Left(Malformed.NotFraction(at))
            else Either.cond(num.gcd(den) == 1, Rational(num, den), Malformed.NotReduced(at))
          }
        }
      case _ => Left(Malformed.NotFraction(at)))

  /** The constructor tag of a variant and its fields. */
  private def variant(at: String)(n: Node): Read[(BigInt, Vector[Node])] =
    array(at)(n).flatMap {
      case head +: fields => unsigned(at)(head).map(_ -> fields)
      case _              => Left(Malformed.Arity(at, 1, 0))
    }

  private def fields(at: String, size: Int)(xs: Vector[Node]): Read[Vector[Node]] =
    Either.cond(xs.size == size, xs, Malformed.Arity(at, size + 1, xs.size + 1))

  def credential(n: Node): Read[Credential] =
    variant("spec-credential")(n).flatMap { (tag, xs) =>
      fields("spec-credential", 1)(xs).flatMap(fs =>
        unsigned("spec-credential")(fs(0)).flatMap(id =>
          if tag == 0 then Right(Credential.KeyHashObj(id))
          else if tag == 1 then Right(Credential.ScriptObj(id))
          else Left(Malformed.UnknownConstructor("spec-credential", tag))
        )
      )
    }

  def voteDelegation(n: Node): Read[VoteDelegation] =
    variant("vote-delegation")(n).flatMap { (tag, xs) =>
      if tag == 0 then
        fields("vote-delegation", 1)(xs)
          .flatMap(fs => credential(fs(0)))
          .map(VoteDelegation.VDelegCredential(_))
      else if tag == 1 then fields("vote-delegation", 0)(xs).as(VoteDelegation.VDelegAbstain)
      else if tag == 2 then fields("vote-delegation", 0)(xs).as(VoteDelegation.VDelegNoConfidence)
      else Left(Malformed.UnknownConstructor("vote-delegation", tag))
    }

  def poolParameters(n: Node): Read[PoolParameters] =
    val at = "pool-parameters"
    record(at, 5)(n).flatMap(xs =>
      (
        setOf(at)(unsigned(at))(xs(0)),
        unsigned(at)(xs(1)),
        fraction(at)(xs(2)),
        unsigned(at)(xs(3)),
        credential(xs(4))
      ).mapN(PoolParameters.apply)
    )

  private def anchor(n: Node): Read[Anchor] =
    record("spec-anchor", 2)(n).flatMap(xs =>
      (text("spec-anchor")(xs(0)), unsigned("spec-anchor")(xs(1))).mapN(Anchor.apply)
    )

  def certificate(n: Node): Read[Certificate] =
    val at = "spec-certificate"
    val u = unsigned(at)
    variant(at)(n).flatMap { (tag, xs) =>
      tag.toInt match
        case 0 if tag == 0 =>
          fields(at, 2)(xs).flatMap(fs => (credential(fs(0)), u(fs(1))).mapN(Certificate.Reg.apply))
        case 1 if tag == 1 =>
          fields(at, 2)(xs).flatMap(fs =>
            (credential(fs(0)), optional(at)(u)(fs(1))).mapN(Certificate.Dereg.apply)
          )
        case 2 if tag == 2 =>
          fields(at, 4)(xs).flatMap(fs =>
            (
              credential(fs(0)),
              optional(at)(voteDelegation)(fs(1)),
              optional(at)(u)(fs(2)),
              u(fs(3))
            ).mapN(Certificate.Delegate.apply)
          )
        case 3 if tag == 3 =>
          fields(at, 2)(xs).flatMap(fs =>
            (u(fs(0)), poolParameters(fs(1))).mapN(Certificate.Regpool.apply)
          )
        case 4 if tag == 4 =>
          fields(at, 2)(xs).flatMap(fs =>
            (u(fs(0)), uint(at)(fs(1))).mapN(Certificate.Retirepool.apply)
          )
        case 5 if tag == 5 =>
          fields(at, 3)(xs).flatMap(fs =>
            (credential(fs(0)), u(fs(1)), anchor(fs(2))).mapN(Certificate.Regdrep.apply)
          )
        case 6 if tag == 6 =>
          fields(at, 2)(xs).flatMap(fs =>
            (credential(fs(0)), u(fs(1))).mapN(Certificate.Deregdrep.apply)
          )
        case 7 if tag == 7 =>
          fields(at, 2)(xs).flatMap(fs =>
            (credential(fs(0)), optional(at)(credential)(fs(1))).mapN(Certificate.Ccreghot.apply)
          )
        case _ => Left(Malformed.UnknownConstructor(at, tag))
    }

  def certificates(n: Node): Read[Vector[Certificate]] =
    array("spec-certificates")(n).flatMap(_.traverse(certificate))

  private def pools(at: String)(n: Node): Read[Map[BigInt, PoolParameters]] =
    mapOf(at)(unsigned(at), poolParameters)(n)

  def delegState(n: Node): Read[DelegState] =
    val at = "deleg-state"
    record(at, 3)(n).flatMap(xs =>
      (
        mapOf(at)(credential, voteDelegation)(xs(0)),
        mapOf(at)(credential, unsigned(at))(xs(1)),
        mapOf(at)(credential, unsigned(at))(xs(2))
      ).mapN(DelegState.apply)
    )

  def poolState(n: Node): Read[PoolState] =
    val at = "pool-state"
    record(at, 3)(n).flatMap(xs =>
      (pools(at)(xs(0)), pools(at)(xs(1)), mapOf(at)(unsigned(at), uint(at))(xs(2)))
        .mapN(PoolState.apply)
    )

  def govCertState(n: Node): Read[GovCertState] =
    val at = "governance-cert-state"
    record(at, 2)(n).flatMap(xs =>
      (
        mapOf(at)(credential, uint(at))(xs(0)),
        mapOf(at)(credential, optional(at)(credential))(xs(1))
      ).mapN(GovCertState.apply)
    )

  def certState(n: Node): Read[CertState] =
    record("cert-state", 3)(n).flatMap(xs =>
      (delegState(xs(0)), poolState(xs(1)), govCertState(xs(2))).mapN(CertState.apply)
    )

  private val MaxExUnit = (BigInt(1) << 63) - 1

  /** `execution-units`: each component at most 2^63 - 1. */
  private def units(n: Node): Read[ExecutionUnits] =
    val at = "execution-units"
    record(at, 2)(n).flatMap(xs =>
      (upTo(at, MaxExUnit)(xs(0)), upTo(at, MaxExUnit)(xs(1))).mapN(ExecutionUnits.apply)
    )

  private def constant(at: String)(ok: Boolean): Read[Unit] =
    Either.cond(ok, (), Malformed.Constant(at))

  /** `protocol-parameters`: `ppPrices` must be `[]` and each cost model `[language, []]`. */
  def protocolParameters(n: Node): Read[ProtocolParameters] =
    val at = "protocol-parameters"
    val u = unsigned(at)
    val f = fraction(at)
    def emptyArray(x: Node): Read[Unit] = array(at)(x).flatMap(v => constant(at)(v.isEmpty))
    def costModels(x: Node): Read[Vector[BigInt]] =
      record("cost-models", 1)(x)
        .flatMap(fs => array("cost-models")(fs(0)))
        .flatMap(
          _.traverse(m =>
            record("cost-models", 2)(m)
              .flatMap(p => emptyArray(p(1)) *> enumeration("language", 3)(p(0)).map(BigInt(_)))
          )
        )
    def thresholds(size: Int)(x: Node): Read[Vector[Rational]] =
      record(at, size)(x).flatMap(_.traverse(f))
    def version(x: Node): Read[ProtocolVersion] =
      val pv = "protocol-version"
      record(pv, 2)(x).flatMap(p =>
        (upTo(pv, 12)(p(0)), upTo(pv, (BigInt(1) << 32) - 1)(p(1))).mapN(ProtocolVersion.apply)
      )
    record(at, 35)(n).flatMap { xs =>
      for
        sizes <- (u(xs(0)), u(xs(1)), u(xs(2)), u(xs(3)), u(xs(4))).tupled
        exUnits <- (units(xs(5)), units(xs(6))).tupled
        pv <- version(xs(7))
        fees <- (u(xs(8)), u(xs(9)), u(xs(10)), u(xs(11))).tupled
        rates <- (f(xs(12)), f(xs(13)), u(xs(14))).tupled
        _ <- emptyArray(xs(15))
        refs <- (f(xs(16)), u(xs(17)), u(xs(18)), u(xs(19)), f(xs(20)), u(xs(21))).tupled
        pools <- (f(xs(22)), uint(at)(xs(23)), u(xs(24)), u(xs(25))).tupled
        models <- costModels(xs(26))
        drep <- thresholds(10)(xs(27))
        pool <- thresholds(5)(xs(28))
        gov <- (u(xs(29)), u(xs(30)), u(xs(31)), u(xs(32)), u(xs(33)), u(xs(34))).tupled
      yield ProtocolParameters(
        sizes._1,
        sizes._2,
        sizes._3,
        sizes._4,
        sizes._5,
        exUnits._1,
        exUnits._2,
        pv,
        fees._1,
        fees._2,
        fees._3,
        fees._4,
        rates._1,
        rates._2,
        rates._3,
        refs._1,
        refs._2,
        refs._3,
        refs._4,
        refs._5,
        refs._6,
        pools._1,
        pools._2,
        pools._3,
        pools._4,
        models,
        drep,
        pool,
        gov._1,
        gov._2,
        gov._3,
        gov._4,
        gov._5,
        gov._6
      )
    }

  def delegEnv(n: Node): Read[DelegEnv] =
    val at = "deleg-env"
    record(at, 3)(n).flatMap(xs =>
      (protocolParameters(xs(0)), pools(at)(xs(1)), setOf(at)(credential)(xs(2)))
        .mapN(DelegEnv.apply)
    )

  private def rewardAddress(n: Node): Read[RewardAddress] =
    record("reward-address", 2)(n).flatMap(xs =>
      (unsigned("reward-address")(xs(0)), credential(xs(1))).mapN(RewardAddress.apply)
    )

  private def govVote(n: Node): Read[GovVote] =
    val at = "gov-vote"
    val u = unsigned(at)
    record(at, 4)(n).flatMap { xs =>
      for
        gid <- record("gov-action-id", 2)(xs(0)).flatMap(g => (u(g(0)), u(g(1))).tupled)
        voter <- record(at, 2)(xs(1))
        role <- enumeration("role", Role.values.length)(voter(0)).map(Role.fromOrdinal)
        cred <- credential(voter(1))
        vote <- enumeration("vote", 3)(xs(2))
        a <- optional(at)(anchor)(xs(3))
      yield GovVote(gid, role, cred, vote, a)
    }

  def certEnv(n: Node): Read[CertEnv] =
    val at = "cert-env"
    record(at, 5)(n).flatMap(xs =>
      (
        uint(at)(xs(0)),
        protocolParameters(xs(1)),
        array(at)(xs(2)).flatMap(_.traverse(govVote)),
        mapOf(at)(rewardAddress, unsigned(at))(xs(3)),
        setOf(at)(credential)(xs(4))
      ).mapN(CertEnv.apply)
    )

  // ---- writing, in the dataset's canonical form

  private def node(v: Value): Node = Node(v, Bytes.empty)

  /** An unsigned integer: a native head up to `uint64`, a tag 2 bignum of its minimal big-endian
    * magnitude past it (`cbor.py`'s `encode`).
    */
  private def nat(n: BigInt): Node =
    if n <= MaxUInt then node(Value.UInt(n))
    else node(Value.Tag(2, node(Value.ByteString(Bytes.wrap(n.toByteArray.dropWhile(_ == 0))))))

  private def arr(xs: Node*): Node = node(Value.Arr(xs.toVector))

  /** The canonical bytes of `n`: shortest heads, definite lengths, as `Cbor.encode` writes every
    * item it is given.
    */
  def bytes(n: Node): Either[Cbor.Error, Bytes] = Cbor.encode(n.value, Cbor.Limits.Unbounded)

  /** The sort key of a map key or a set member: its bytes. One the encoder refuses sorts first, and
    * the encoding of the document that holds it is refused too, so it is never written.
    */
  private def sortKey(n: Node): Bytes = bytes(n).getOrElse(Bytes.empty)

  /** A map's entries sorted by their encoded key, unsigned lexicographic. */
  private def dict[K, V](m: Map[K, V])(key: K => Node, value: V => Node): Node =
    node(
      Value.Map(
        m.toVector
          .map((k, v) => (key(k), value(v)))
          .sortBy((k, _) => sortKey(k))(using Bytes.given_Ordering_Bytes)
      )
    )

  /** A set's members sorted by their encoded bytes. */
  private def set[A](s: Set[A])(member: A => Node): Node =
    node(Value.Arr(s.toVector.map(member).sortBy(sortKey)(using Bytes.given_Ordering_Bytes)))

  private def frac(r: Rational): Node =
    node(Value.Tag(30, arr(nat(r.numerator), nat(r.denominator))))

  private def nullable[A](a: Option[A])(write: A => Node): Node =
    a.fold(node(Value.Null))(write)

  def credentialNode(c: Credential): Node = c match
    case Credential.KeyHashObj(id) => arr(nat(0), nat(id))
    case Credential.ScriptObj(id)  => arr(nat(1), nat(id))

  private def voteDelegationNode(v: VoteDelegation): Node = v match
    case VoteDelegation.VDelegCredential(c) => arr(nat(0), credentialNode(c))
    case VoteDelegation.VDelegAbstain       => arr(nat(1))
    case VoteDelegation.VDelegNoConfidence  => arr(nat(2))

  private def poolNode(p: PoolParameters): Node =
    arr(
      set(p.owners)(nat),
      nat(p.cost),
      frac(p.margin),
      nat(p.pledge),
      credentialNode(p.rewardAccount)
    )

  def delegStateNode(d: DelegState): Node =
    arr(
      dict(d.voteDelegs)(credentialNode, voteDelegationNode),
      dict(d.stakeDelegs)(credentialNode, nat),
      dict(d.rewards)(credentialNode, nat)
    )

  def poolStateNode(p: PoolState): Node =
    arr(
      dict(p.pools)(nat, poolNode),
      dict(p.futurePools)(nat, poolNode),
      dict(p.retiring)(nat, nat)
    )

  def govCertStateNode(g: GovCertState): Node =
    arr(
      dict(g.dreps)(credentialNode, nat),
      dict(g.ccHotKeys)(credentialNode, nullable(_)(credentialNode))
    )

  def certStateNode(c: CertState): Node =
    arr(delegStateNode(c.d), poolStateNode(c.p), govCertStateNode(c.g))
