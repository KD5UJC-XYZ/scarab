// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.syntax.all.*
import io.circe.{Decoder, DecodingFailure, Encoder, Json}
import io.circe.syntax.*
import xyz.kd5ujc.scarab.codec.Bytes

/** A point of one group, as the builtins of that group make it. */
enum PointExpr:
  case Uncompress(bytes: Bytes)
  case Add(a: PointExpr, b: PointExpr)
  case Neg(a: PointExpr)
  case ScalarMul(k: BigInt, a: PointExpr, bounded: Boolean)
  case MultiScalarMul(ks: Vector[BigInt], ps: Vector[PointExpr])
  case HashToGroup(message: Bytes, dst: Bytes)

/** A result of the pairing's Miller loop, as `millerLoop` and `mulMlResult` make it. */
enum MillerExpr:
  case Loop(a: PointExpr, b: PointExpr)
  case Mul(a: MillerExpr, b: MillerExpr)

/** What a case asks: something a script can see. */
enum BlsQuery:
  case Compress(group: Group, p: PointExpr)
  case Equal(group: Group, a: PointExpr, b: PointExpr)
  case FinalVerify(a: MillerExpr, b: MillerExpr)

enum BlsAnswer:
  case Point(compressed: Bytes)
  case Verdict(value: Boolean)
  case Refused(refusal: BlsRefusal)
  case Faulted(fault: BlsFault)

final case class BlsCase(id: String, query: BlsQuery)

/** The JSON of a case and of its answer, one object a line, which the oracle over the reference's
  * own modules reads and writes (`scripts/oracle/plutus/bls`). Every node of an expression is an
  * object with one key; bytes are lower-case hex and scalars decimal strings.
  */
object BlsCase:
  private given Encoder[Bytes] = Encoder[String].contramap(_.hex)
  private given Decoder[Bytes] = Decoder[String].emap(Bytes.fromHex(_).leftMap(_.message))
  private val scalar: Decoder[BigInt] =
    Decoder[String].emap(s => Either.catchNonFatal(BigInt(s)).leftMap(_ => s"not a scalar: $s"))
  private given Decoder[Vector[BigInt]] = Decoder.decodeVector(using scalar)

  private def groupName(group: Group): String = group match
    case Group.G1 => "g1"
    case Group.G2 => "g2"

  private given Encoder[Group] = Encoder[String].contramap(groupName)
  private given Decoder[Group] =
    Decoder[String].emap(s => Group.values.find(groupName(_) == s).toRight(s"no group $s"))

  /** Decodes an object of one key by that key's decoder. */
  private def tagged[A](cases: (String, Decoder[A])*): Decoder[A] =
    val table = cases.toMap
    Decoder.instance { c =>
      c.keys.toList.flatten match
        case List(tag) =>
          table
            .get(tag)
            .toRight(DecodingFailure(s"unknown node $tag", c.history))
            .flatMap(_.tryDecode(c.downField(tag)))
        case keys => Left(DecodingFailure(s"${keys.size} keys, not one", c.history))
    }

  given pointExprEncoder: Encoder[PointExpr] with
    def apply(expr: PointExpr): Json = expr match
      case PointExpr.Uncompress(b)         => Json.obj("uncompress" := b)
      case PointExpr.Add(a, b)             => Json.obj("add" := (a, b))
      case PointExpr.Neg(a)                => Json.obj("neg" := a)
      case PointExpr.ScalarMul(k, a, true) => Json.obj("mulBounded" := (k.toString, a))
      case PointExpr.ScalarMul(k, a, _)    => Json.obj("mul" := (k.toString, a))
      case PointExpr.MultiScalarMul(k, p)  => Json.obj("msm" := (k.map(_.toString), p))
      case PointExpr.HashToGroup(m, d)     => Json.obj("hash" := (m, d))
  given Decoder[PointExpr] = Decoder.recursive { self =>
    given Decoder[PointExpr] = self
    given Decoder[BigInt] = scalar
    tagged(
      "uncompress" -> Decoder[Bytes].map(PointExpr.Uncompress(_)),
      "add" -> Decoder[(PointExpr, PointExpr)].map(PointExpr.Add(_, _)),
      "neg" -> self.map(PointExpr.Neg(_)),
      "mul" -> Decoder[(BigInt, PointExpr)].map(PointExpr.ScalarMul(_, _, bounded = false)),
      "mulBounded" -> Decoder[(BigInt, PointExpr)].map(PointExpr.ScalarMul(_, _, bounded = true)),
      "msm" -> Decoder[(Vector[BigInt], Vector[PointExpr])].map(PointExpr.MultiScalarMul(_, _)),
      "hash" -> Decoder[(Bytes, Bytes)].map(PointExpr.HashToGroup(_, _))
    )
  }

  given millerExprEncoder: Encoder[MillerExpr] with
    def apply(expr: MillerExpr): Json = expr match
      case MillerExpr.Loop(a, b) => Json.obj("loop" := (a, b))
      case MillerExpr.Mul(a, b)  => Json.obj("mulMl" := (a, b))
  given Decoder[MillerExpr] = Decoder.recursive { self =>
    given Decoder[MillerExpr] = self
    tagged(
      "loop" -> Decoder[(PointExpr, PointExpr)].map(MillerExpr.Loop(_, _)),
      "mulMl" -> Decoder[(MillerExpr, MillerExpr)].map(MillerExpr.Mul(_, _))
    )
  }

  given Encoder[BlsQuery] = Encoder.instance {
    case BlsQuery.Compress(g, p)    => Json.obj("compress" := (g, p))
    case BlsQuery.Equal(g, a, b)    => Json.obj("equal" := (g, a, b))
    case BlsQuery.FinalVerify(a, b) => Json.obj("finalVerify" := (a, b))
  }
  given Decoder[BlsQuery] = tagged(
    "compress" -> Decoder[(Group, PointExpr)].map(BlsQuery.Compress(_, _)),
    "equal" -> Decoder[(Group, PointExpr, PointExpr)].map(BlsQuery.Equal(_, _, _)),
    "finalVerify" -> Decoder[(MillerExpr, MillerExpr)].map(BlsQuery.FinalVerify(_, _))
  )

  /** A request: `{"id":…,"query":…}`. */
  given Encoder[BlsCase] =
    Encoder.instance(c => Json.obj("id" := c.id, "query" := c.query))
  given Decoder[BlsCase] =
    Decoder.instance(c => (c.get[String]("id"), c.get[BlsQuery]("query")).mapN(BlsCase(_, _)))

  /** The reference's answer: `{"point":…}`, `{"verdict":…}` or `{"refused":…}`. */
  given Decoder[BlsAnswer] = tagged(
    "point" -> Decoder[Bytes].map(BlsAnswer.Point(_)),
    "verdict" -> Decoder[Boolean].map(BlsAnswer.Verdict(_)),
    "refused" -> Decoder[String]
      .emap(s => BlsRefusal.values.find(_.toString == s).toRight(s"no refusal $s"))
      .map(BlsAnswer.Refused(_))
  )
