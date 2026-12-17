// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import scala.annotation.tailrec
import scalus.uplc.{Constant, DeBruijnedProgram, DefaultUni, Term}
import scalus.uplc.builtin.{BuiltinValue, Data}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.Weight

/** Iterative, stack-safe heap-weight estimator for Scalus [[DeBruijnedProgram]] cache entries
  * (STK-1). Mirrors `ProgramWeight` in `plutus`, stopping as soon as the accumulated weight exceeds
  * `limit`.
  */
private[scalus] object ScalusProgramWeight:
  private val Leaf = Weight.bytes(32)
  private val Single = Weight.bytes(48)
  private val Double = Weight.bytes(56)
  private val Node = Weight.bytes(64)
  // Term.Var (24B) + NamedDeBruijn (24B) + generated String header (24B) + byte[] header (16B)
  private val VarFixed = Weight.bytes(88)
  private val Tag = Weight.bytes(16)
  private val Slot = Weight.bytes(8)
  private val ListNode = Weight.bytes(32)
  private val Boxed = Weight.bytes(96)
  private val ValueNode = Weight.bytes(128)
  private val ValueEntry = Weight.bytes(384)
  private val Point = Weight.bytes(1024)
  private val Entry = Weight.bytes(512)

  def admittedEntry(
      script: Bytes,
      admitted: ScalusEvaluator.AdmittedProgram,
      limit: Weight
  ): Weight =
    val key = Entry + Weight.bytes(script.size.toLong)
    val meta = wireWeight(admitted.wireAdmission)
    val prefix = key + meta
    admitted match
      case ScalusEvaluator.AdmittedProgram.RejectedAtSetup(_) => prefix
      case ScalusEvaluator.AdmittedProgram.Ready(program, _, _) =>
        if prefix.exceeds(limit) then prefix
        else prefix + of(program, limit - prefix)

  def wireWeight(wire: WireAdmission): Weight =
    Node +
      integer(wire.version.major) +
      integer(wire.version.minor) +
      integer(wire.version.patch) +
      wire.openTermIndex.fold(Weight.zero)(integer)

  def entry(script: Bytes, program: DeBruijnedProgram, limit: Weight): Weight =
    val key = Entry + Weight.bytes(script.size.toLong)
    key + of(program, limit - key)

  def of(program: DeBruijnedProgram): Weight = of(program, Weight.unbounded)

  def of(program: DeBruijnedProgram, limit: Weight): Weight =
    terms(program.term :: Nil, Node, limit)

  @tailrec private def terms(pending: List[Term], total: Weight, limit: Weight): Weight =
    if total.exceeds(limit) then total
    else
      pending match
        case Nil => total
        case head :: rest =>
          head match
            case Term.Var(ndb, _) =>
              val nameBytes = ((ndb.name.length.toLong + 7L) & ~7L)
              terms(rest, total + VarFixed + Weight.bytes(nameBytes), limit)
            case Term.Error(_)      => terms(rest, total + Leaf, limit)
            case Term.Builtin(_, _) => terms(rest, total + Single, limit)
            case Term.LamAbs(_, body, _) =>
              terms(body :: rest, total + Double, limit)
            case Term.Force(inner, _) =>
              terms(inner :: rest, total + Single, limit)
            case Term.Delay(inner, _) =>
              terms(inner :: rest, total + Single, limit)
            case Term.Apply(f, arg, _) =>
              terms(f :: arg :: rest, total + Double, limit)
            case Term.Constr(_, args, _) =>
              val nextTotal = total + Double + ListNode * args.size
              terms(args.foldRight(rest)(_ :: _), nextTotal, limit)
            case Term.Case(scrutinee, cases, _) =>
              val nextTotal = total + Double + ListNode * cases.size
              terms(scrutinee :: cases.foldRight(rest)(_ :: _), nextTotal, limit)
            case Term.Const(constant, _) =>
              val cWeight = constants(constant :: Nil, total + Single, limit)
              terms(rest, cWeight, limit)

  @tailrec private def constants(
      pending: List[Constant],
      total: Weight,
      limit: Weight
  ): Weight =
    if total.exceeds(limit) then total
    else
      pending match
        case Nil => total
        case head :: rest =>
          head match
            case Constant.Integer(value) =>
              constants(rest, total + Node + integer(value), limit)
            case Constant.ByteString(bs) =>
              constants(rest, total + Node + Boxed + Weight.bytes(bs.bytes.length.toLong), limit)
            case Constant.String(s) =>
              constants(rest, total + Node + Boxed + Weight.bytes(s.length.toLong * 2L), limit)
            case Constant.Unit =>
              constants(rest, total + Node, limit)
            case Constant.Bool(_) =>
              constants(rest, total + Node, limit)
            case Constant.Data(data) =>
              val dWeight = datas(data :: Nil, total + Node, limit)
              constants(rest, dWeight, limit)
            case Constant.List(elemType, values) =>
              val nextTotal = total + Node + uni(elemType) + ListNode * values.size
              constants(values.foldRight(rest)(_ :: _), nextTotal, limit)
            case Constant.Array(elemType, values) =>
              val nextTotal = total + Node + uni(elemType) + Slot * values.size
              constants(values.foldRight(rest)(_ :: _), nextTotal, limit)
            case Constant.Pair(a, b) =>
              constants(a :: b :: rest, total + Node, limit)
            case Constant.BLS12_381_G1_Element(_) =>
              constants(rest, total + Point, limit)
            case Constant.BLS12_381_G2_Element(_) =>
              constants(rest, total + Point, limit)
            case Constant.BLS12_381_MlResult(_) =>
              constants(rest, total + Point, limit)
            case Constant.BuiltinValue(v) =>
              val entriesWeight =
                BuiltinValue.toEntryList(v).foldLeft(total + Node + ValueNode) {
                  case (acc, (cs, tokens)) =>
                    val csWeight = acc + ValueEntry + Weight.bytes(cs.bytes.length.toLong)
                    tokens.foldLeft(csWeight) { case (acc2, (tn, qty)) =>
                      acc2 + ValueEntry + Weight.bytes(tn.bytes.length.toLong) + integer(qty)
                    }
                }
              constants(rest, entriesWeight, limit)

  @tailrec private def datas(pending: List[Data], total: Weight, limit: Weight): Weight =
    if total.exceeds(limit) then total
    else
      pending match
        case Nil => total
        case head :: rest =>
          head match
            case Data.I(v) =>
              datas(rest, total + Node + integer(v), limit)
            case Data.B(bs) =>
              datas(rest, total + Node + Boxed + Weight.bytes(bs.bytes.length.toLong), limit)
            case Data.Constr(tag, fields) =>
              val items = fields.toScalaList
              val nextTotal = total + Node + integer(tag) + ListNode * items.size
              datas(items.foldRight(rest)(_ :: _), nextTotal, limit)
            case Data.List(values) =>
              val items = values.toScalaList
              val nextTotal = total + Node + ListNode * items.size
              datas(items.foldRight(rest)(_ :: _), nextTotal, limit)
            case Data.Map(entries) =>
              val pairs = entries.toScalaList
              val nextTotal = total + Node + ListNode * (pairs.size * 2)
              val nextPending = pairs.foldRight(rest) { case ((k, v), acc) => k :: v :: acc }
              datas(nextPending, nextTotal, limit)

  private def integer(value: BigInt): Weight =
    Boxed + Weight.bytes((value.bitLength / 8 + 1).toLong)

  private def uni(tpe: DefaultUni): Weight =
    @tailrec def loop(pending: List[DefaultUni], acc: Weight): Weight =
      pending match
        case Nil => acc
        case head :: rest =>
          head match
            case DefaultUni.Apply(f, arg) => loop(f :: arg :: rest, acc + Tag)
            case _                        => loop(rest, acc + Tag)
    loop(tpe :: Nil, Weight.zero)
