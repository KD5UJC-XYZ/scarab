// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.flat

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.uplc.{Availability, Constant, DefaultUni, PlutusData, Schemes, Text, Value}
import xyz.kd5ujc.scarab.uplc.Constant.Typed.{ArrayOf, ListOf, Of, Uni}

/** The constants of a Flat program: a type ([[TypeHeader]]) and a value of it, read as
  * `decodeDefaultUniValue` reads it (`PlutusCore/Default/Universe.hs:166-186`, plutus 1.70.0.0
  * `507cab8c`).
  *
  * As the reference does, the type is first compiled into the reader of its values ([[Plan]]), and
  * a part of the type made only of units has one value of no bits, built once and shared by every
  * value that holds it. A value is as deep as its type, which the ledger does not bound before
  * protocol 11, so the compilation is a fold on the heap ([[Schemes.hylo]]) and the value is read
  * by a machine that keeps the lists and pairs still open on a list (ADR 0011). A list or an array
  * is a continuation bit before each element (`decodeListWith`,
  * `PlutusCore/Flat/Decoder/Strict.hs:60-88`); when its first element took no bits, the reference
  * repeats that element for each further bit (`goZero`), and so does this.
  */
object ConstantDecoder:

  /** The constant at `at` (`Flat.hs:148-156`, plutus 1.70.0.0): its type, refused unless it has
    * kind `*`, then by `admit` (the ledger's bound on its size), then its value.
    */
  def read(
      input: Input,
      at: Long,
      admit: DefaultUni => Either[Availability.Refusal, Unit]
  ): Either[FlatError, Got[Constant]] =
    TypeHeader.read(input, at).flatMap { case Got(uni, after) =>
      admit(uni) match
        case Left(refusal) => Left(FlatError.Refused(refusal))
        case Right(_)      => value(input, after, uni)
    }

  /** The reader of the values of a type: the `compile` of `decodeDefaultUniValue`
    * (`Universe.hs:166-186`, plutus 1.70.0.0). Each is indexed by the type whose values it reads
    * ([[Constant.Typed]]) and knows the type they report ([[Plan.uni]]), built from the shared
    * values' own types as the fold builds the plan from the leaves up. The index says that every
    * element of a list is of the list's element type, so their types are not compared.
    */
  private enum Plan[A](val uni: Uni[A]):
    /** A type made only of units (`Pure`): its one value, of no bits. */
    case Shared[A](value: Of[A]) extends Plan[A](value.known)

    /** A type with a Flat decoder of its own (`compile other`). */
    case Leaf[A](leafType: Uni[A], read: (Input, Long) => Either[FlatError, Got[Of[A]]])
        extends Plan[A](leafType)

    /** A list or an array of the plan's values, made by `make` ([[Constant.Typed.list]],
      * [[Constant.Typed.array]]).
      */
    case Items[A, C](
        element: Plan[A],
        made: Uni[C],
        make: Vector[Of[A]] => Either[Constant.ElementTypeMismatch, Of[C]]
    ) extends Plan[C](made)

    case Pair[A, B](first: Plan[A], second: Plan[B])
        extends Plan[(A, B)](Uni.pair(first.uni, second.uni))

  // One layer of a type, for its fold.
  private enum Layer[+R]:
    case Unit
    case Leaf(plan: Plan.Leaf[?])
    case Items(element: R, array: Boolean)
    case Pair(first: R, second: R)

  private given cats.Traverse[Layer] with
    def traverse[G[_], A, B](fa: Layer[A])(f: A => G[B])(using
        G: cats.Applicative[G]
    ): G[Layer[B]] =
      fa match
        case Layer.Unit          => G.pure(Layer.Unit)
        case Layer.Leaf(p)       => G.pure(Layer.Leaf(p))
        case Layer.Items(e, arr) => G.map(f(e))(Layer.Items(_, arr))
        case Layer.Pair(a, b)    => G.map2(f(a), f(b))(Layer.Pair(_, _))
    def foldLeft[A, B](fa: Layer[A], b: B)(f: (B, A) => B): B = fa match
      case Layer.Unit | Layer.Leaf(_) => b
      case Layer.Items(e, _)          => f(b, e)
      case Layer.Pair(x, y)           => f(f(b, x), y)
    def foldRight[A, B](fa: Layer[A], lb: cats.Eval[B])(
        f: (A, cats.Eval[B]) => cats.Eval[B]
    ): cats.Eval[B] =
      fa match
        case Layer.Unit | Layer.Leaf(_) => lb
        case Layer.Items(e, _)          => f(e, lb)
        case Layer.Pair(x, y)           => f(x, cats.Eval.defer(f(y, lb)))

  private def layer(uni: DefaultUni): Layer[DefaultUni] = uni match
    case DefaultUni.List(e)              => Layer.Items(e, false)
    case DefaultUni.Array(e)             => Layer.Items(e, true)
    case DefaultUni.Pair(a, b)           => Layer.Pair(a, b)
    case DefaultUni.Unit                 => Layer.Unit
    case DefaultUni.Integer              => Leaves.integer
    case DefaultUni.ByteString           => Leaves.byteString
    case DefaultUni.String               => Leaves.string
    case DefaultUni.Bool                 => Leaves.bool
    case DefaultUni.Data                 => Leaves.data
    case DefaultUni.Bls12_381_G1_Element => Leaves.g1
    case DefaultUni.Bls12_381_G2_Element => Leaves.g2
    case DefaultUni.Bls12_381_MlResult   => Leaves.mlResult
    case DefaultUni.Value                => Leaves.value

  /** `compile` (`Universe.hs:169-186`, plutus 1.70.0.0): pairs of shared values are shared. */
  private def plan(uni: DefaultUni): Plan[?] =
    Schemes.hylo[Layer, DefaultUni, Plan[?]](uni)(
      layer,
      {
        case Layer.Unit                  => Plan.Shared(Constant.Typed.unit)
        case Layer.Leaf(plan)            => plan
        case Layer.Items(element, false) => listOf(element)
        case Layer.Items(element, true)  => arrayOf(element)
        case Layer.Pair(first, second)   => paired(first, second)
      }
    )

  // the form of the lists is chosen at the first one read: a type may be thousands of lists deep
  // around an empty one
  private def listOf[A](element: Plan[A]): Plan[ListOf[A]] =
    lazy val list = Constant.Typed.list(element.uni)
    Plan.Items(element, Uni.list(element.uni), list(_))

  private def arrayOf[A](element: Plan[A]): Plan[ArrayOf[A]] =
    Plan.Items(element, Uni.array(element.uni), xs => Right(Constant.Typed.array(element.uni, xs)))

  private def paired[A, B](first: Plan[A], second: Plan[B]): Plan[(A, B)] =
    (first, second) match
      case (Plan.Shared(a), Plan.Shared(b)) => Plan.Shared(Constant.Typed.pair(a, b))
      case _                                => Plan.Pair(first, second)

  /** What reads on once a value of type `A` is read, up to a value of type `Z`: the lists, arrays
    * and pairs whose value is still being read, innermost first.
    */
  private enum Open[A, Z]:
    case Done[Z]() extends Open[Z, Z]

    /** The elements read so far of a list or an array, the latest last, the first at `start`. */
    case Items[A, C, Z](
        items: Plan.Items[A, C],
        read: Vector[Of[A]],
        start: Long,
        below: Open[C, Z]
    ) extends Open[A, Z]
    case First[A, B, Z](second: Plan[B], below: Open[(A, B), Z]) extends Open[A, Z]
    case Second[A, B, Z](first: Of[A], below: Open[(A, B), Z]) extends Open[B, Z]

  private enum Step[Z]:
    case Read[A, Z](plan: Plan[A], at: Long, open: Open[A, Z]) extends Step[Z]
    case Give[A, Z](constant: Of[A], at: Long, open: Open[A, Z]) extends Step[Z]
    case End(result: Either[FlatError, Got[Of[Z]]])

  /** The value of type `uni` at `at`. A type that is not a list, an array or a pair is read by its
    * own decoder at once ([[Leaves]]): its plan would be that decoder ([[Plan.Leaf]]), or for
    * `unit` the one value of no bits ([[Plan.Shared]]), so the value and the position after it are
    * the plan's. Most constants of a script are of such a type, and compiling a plan for each took
    * about half of the decoding of the scripts that mainnet's blocks of epoch 493 evaluate (#1529).
    * The reference compiles every type (`Universe.hs:166-186`, plutus 1.70.0.0); only the time
    * differs, never a value or a refusal: an Optimisation (REF-6), approved for #1499 item 4.
    */
  def value(input: Input, at: Long, uni: DefaultUni): Either[FlatError, Got[Constant]] =
    layer(uni) match
      case Layer.Unit                           => Right(Got(Constant.Unit, at))
      case Layer.Leaf(plan)                     => plan.read(input, at)
      case Layer.Items(_, _) | Layer.Pair(_, _) => planned(input, at, uni)

  /** The value of type `uni` at `at`, read by the plan of its type. */
  private[flat] def planned(
      input: Input,
      at: Long,
      uni: DefaultUni
  ): Either[FlatError, Got[Constant]] = run(input, at, plan(uni))

  private def run[Z](input: Input, at: Long, plan: Plan[Z]): Either[FlatError, Got[Of[Z]]] =
    @tailrec def go(step: Step[Z]): Either[FlatError, Got[Of[Z]]] = step match
      case Step.Read(plan, from, open) => go(reading(input, plan, from, open))
      case Step.Give(c, from, open)    => go(giving(input, c, from, open))
      case Step.End(result)            => result
    go(Step.Read(plan, at, Open.Done()))

  private def reading[A, Z](input: Input, plan: Plan[A], from: Long, open: Open[A, Z]): Step[Z] =
    plan match
      case Plan.Shared(c) => Step.Give(c, from, open)
      case Plan.Leaf(_, read) =>
        read(input, from) match
          case Left(err)           => Step.End(Left(err))
          case Right(Got(c, next)) => Step.Give(c, next, open)
      case items @ Plan.Items(element, _, _) =>
        input.bit(from) match
          case Left(err) => Step.End(Left(err))
          case Right(Got(true, next)) =>
            Step.Read(element, next, Open.Items(items, Vector.empty, next, open))
          case Right(Got(false, next)) => made(items, Vector.empty, next, open)
      case Plan.Pair(a, b) => Step.Read(a, from, Open.First(b, open))

  private def giving[A, Z](input: Input, c: Of[A], from: Long, open: Open[A, Z]): Step[Z] =
    open match
      case Open.Done()               => Step.End(Right(Got(c, from)))
      case Open.First(b, below)      => Step.Read(b, from, Open.Second(c, below))
      case Open.Second(first, below) => Step.Give(Constant.Typed.pair(first, c), from, below)
      // `goZero` (`Strict.hs:76-86`, plutus 1.70.0.0): an element of no bits is the same for every bit
      case Open.Items(items, read, start, below) if read.isEmpty && from == start =>
        repeated(input, from, c) match
          case Left(err)             => Step.End(Left(err))
          case Right(Got(all, next)) => made(items, all, next, below)
      case Open.Items(items, read, start, below) =>
        input.bit(from) match
          case Left(err) => Step.End(Left(err))
          case Right(Got(true, next)) =>
            Step.Read(items.element, next, Open.Items(items, read :+ c, start, below))
          case Right(Got(false, next)) => made(items, read :+ c, next, below)

  private def made[A, C, Z](
      items: Plan.Items[A, C],
      elements: Vector[Of[A]],
      at: Long,
      open: Open[C, Z]
  ): Step[Z] =
    items.make(elements) match
      case Left(mismatch) => Step.End(Left(FlatError.IllTypedElements(mismatch)))
      case Right(all)     => Step.Give(all, at, open)

  // `c` once and again for each set bit up to a clear one.
  private def repeated[A](
      input: Input,
      at: Long,
      c: Of[A]
  ): Either[FlatError, Got[Vector[Of[A]]]] =
    @tailrec def go(from: Long, count: Int): Either[FlatError, Got[Vector[Of[A]]]] =
      input.bit(from) match
        case Left(err)               => Left(err)
        case Right(Got(true, next))  => go(next, count + 1)
        case Right(Got(false, next)) => Right(Got(Vector.fill(count)(c), next))
    go(at, 1)

  /** The types that are not a list, an array, a pair or `unit` (`compile other`, `Universe.hs:186`,
    * plutus 1.70.0.0), each with its own Flat decoder.
    */
  private object Leaves:
    import Constant.Typed

    private def leaf[A](uni: Uni[A])(
        read: (Input, Long) => Either[FlatError, Got[Of[A]]]
    ): Layer[Nothing] = Layer.Leaf(Plan.Leaf(uni, read))

    private def none[A](uni: Uni[A]): Layer[Nothing] =
      leaf(uni)((_, _) => Left(FlatError.NoFlatValue(uni.uni)))

    val integer = leaf(Uni.integer)((input, at) =>
      input.integer(at).map(g => Got(Typed.integer(g.value), g.at))
    )
    val byteString = leaf(Uni.byteString)((input, at) =>
      input.byteString(at).map(g => Got(Typed.byteString(g.value), g.at))
    )
    val string = leaf(Uni.string)((input, at) =>
      input.byteString(at).flatMap { case Got(raw, next) =>
        Text
          .fromUtf8(raw)
          .left
          .map(_ => FlatError.InvalidUtf8(at))
          .map(text => Got(Typed.string(text), next))
      }
    )
    val bool = leaf(Uni.bool)((input, at) => input.bit(at).map(g => Got(Typed.bool(g.value), g.at)))
    val data = leaf(Uni.data)((input, at) =>
      input.byteString(at).flatMap { case Got(raw, next) =>
        PlutusData
          .decodePrefix(raw)
          .left
          .map(FlatError.MalformedData(_))
          .map(d => Got(Typed.data(d), next))
      }
    )
    val value =
      leaf(Uni.value)((input, at) => valueOf(input, at).map(g => Got(Typed.value(g.value), g.at)))
    val g1 = none(Uni.g1)
    val g2 = none(Uni.g2)
    val mlResult = none(Uni.mlResult)

  private type Entries = Vector[(Value.Key, Vector[(Value.Key, Value.Quantity)])]

  /** A `value` constant (`Value.hs:223-232`, plutus 1.70.0.0): a list of currencies, each a key and
    * a list of tokens, each a key and an amount. A key is refused as soon as it is read when it is
    * longer than 32 bytes (`K`, `Value.hs:103-108`), an amount when it is outside 128 bits
    * (`Quantity`, `Value.hs:137-144`); the order, emptiness and zero checks of `buildValueWith` run
    * on the whole list.
    */
  private def valueOf(input: Input, at: Long): Either[FlatError, Got[Value]] =
    def key(from: Long): Either[FlatError, Got[Value.Key]] =
      input.byteString(from).flatMap { case Got(raw, next) =>
        Value
          .Key(raw)
          .map(Got(_, next))
          .toRight(FlatError.InvalidValue(Value.Invalid.KeyTooLong(raw)))
      }
    def quantity(from: Long): Either[FlatError, Got[Value.Quantity]] =
      input.integer(from).flatMap { case Got(amount, next) =>
        Value
          .Quantity(amount)
          .map(Got(_, next))
          .toRight(FlatError.InvalidValue(Value.Invalid.QuantityOutOfBounds(amount)))
      }
    @tailrec def tokens(
        from: Long,
        read: Vector[(Value.Key, Value.Quantity)]
    ): Either[FlatError, Got[Vector[(Value.Key, Value.Quantity)]]] =
      input.bit(from) match
        case Left(err)               => Left(err)
        case Right(Got(false, next)) => Right(Got(read, next))
        case Right(Got(true, next)) =>
          key(next).flatMap(k => quantity(k.at).map(q => Got(k.value -> q.value, q.at))) match
            case Left(err)                => Left(err)
            case Right(Got(token, after)) => tokens(after, read :+ token)
    @tailrec def currencies(from: Long, read: Entries): Either[FlatError, Got[Entries]] =
      input.bit(from) match
        case Left(err)               => Left(err)
        case Right(Got(false, next)) => Right(Got(read, next))
        case Right(Got(true, next)) =>
          key(next).flatMap(k =>
            tokens(k.at, Vector.empty).map(ts => Got(k.value -> ts.value, ts.at))
          ) match
            case Left(err)                   => Left(err)
            case Right(Got(currency, after)) => currencies(after, read :+ currency)
    currencies(at, Vector.empty).flatMap { case Got(entries, next) =>
      Value.build(entries).left.map(FlatError.InvalidValue(_)).map(Got(_, next))
    }
