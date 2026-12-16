// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.warts

import cats.Eq
import cats.syntax.all.*
import org.wartremover.test.WartTestTraverser
import xyz.kd5ujc.scarab.protocol.{Layout, ReferenceBuild}

/** An extractor with a `using` clause, as the review of #1806 found one hid its build. */
object Extract:
  def unapply(v: Layout)(using DummyImplicit): Option[ReferenceBuild] = Some(v.build)

/** An annotation that is not `@unchecked`, to stand beside it. */
final class Mark extends scala.annotation.StaticAnnotation

/** A generic extension method named as an equality. */
object Generic:
  extension [A](x: A) def eqv(y: A): Boolean = x.equals(y)

/** An extension method named as an equality, with a `using` list after its argument. */
object Contextual:
  extension (x: ReferenceBuild)
    def eqv(y: ReferenceBuild)(using DummyImplicit): Boolean = x.equals(y)

/** An extension method named as an equality, with a `using` list after its receiver. */
object Receiver:
  extension (x: ReferenceBuild)(using DummyImplicit)
    def eqv(y: ReferenceBuild): Boolean = x.equals(y)

/** A widening equality helper, with a type parameter of its own. */
object Widening:
  extension [A](x: A) def eqv[B >: A](y: B)(using e: Eq[B]): Boolean = e.eqv(x, y)

/** An extension method named as an equality that returns the comparison as a function. */
object ByValue:
  extension [A](x: A) def eqv: A => Boolean = y => x.equals(y)

/** A member equality with a `using` list that takes a build as evidence. */
final class Evidence:
  def eqv[A](x: A, y: A)(using @scala.annotation.unused d: ReferenceBuild): Boolean = x.equals(y)

/** An extension equality on integers, with `using` lists that hold a build's evidence. */
object Ints:
  extension (using
      @scala.annotation.unused d: DummyImplicit,
      @scala.annotation.unused e: Eq[ReferenceBuild]
  )(
      x: Int
  ) def eqv: Int => Boolean = y => x == y

/** Extension methods that return a set and a map of builds. */
object Views:
  extension (layout: Layout)
    def enabled: Set[ReferenceBuild] = Set(layout.build)
    def table: Map[ReferenceBuild, Int] = Map(layout.build -> 1)

/** An extension equality with `using` lists before its receiver. */
object Leading:
  extension [A](using @scala.annotation.unused d: DummyImplicit, e: Eq[A])(x: A)
    def eqv(y: A): Boolean = e.eqv(x, y)

/** An extension lookup with a `using` list between its receiver and its key. */
object Methods:
  extension (m: Map[ReferenceBuild, Int])(using DummyImplicit)
    def indexOf(b: ReferenceBuild): Int = m.getOrElse(b, -1)

/** An extension equality whose `using` list takes a container. */
object Helpers:
  extension [A](x: A)
    def eqv(y: A)(using @scala.annotation.unused allowed: List[String]): Boolean = x.equals(y)

/** An extension equality that returns a function, after a `using` list. */
object ByValueUsing:
  extension [A](x: A) def eqv(using DummyImplicit): A => Boolean = y => x.equals(y)

/** A member equality whose explicit operand follows a `using` list. */
final class Members:
  def eqv(using DummyImplicit)(x: ReferenceBuild): Boolean = x.ordinal == 0

/** A member named as an equality that compares integers and takes a build as a tag. */
final class Tag:
  def eqv(x: Int, y: Int)(@scala.annotation.unused tag: ReferenceBuild): Boolean = x == y

/** A value an extension method turns into a comparator of builds. */
final class Comparators

object Comparators:
  extension (r: Comparators)
    def eqv(@scala.annotation.unused i: Int): (ReferenceBuild, ReferenceBuild) => Boolean =
      (x, y) => x.equals(y)

/** What a staged comparison returns, applied with evidence. */
final class Verdict(value: Boolean):
  def apply()(using @scala.annotation.unused b: ReferenceBuild): Boolean = value

/** An extension equality that takes both builds and returns a value to apply. */
object Staged:
  extension [A](x: A) def eqv(y: A): Verdict = Verdict(x.equals(y))

/** A comparison of two snapshots whose answer depends on a build it is then given. */
final class Snapshot(digest: Int):
  def at(@scala.annotation.unused b: ReferenceBuild): Int = digest

object Snapshot:
  extension (x: Snapshot) def eqv(y: Snapshot): ReferenceBuild => Boolean = b => x.at(b) == y.at(b)

/** A value no build is, in two cases. */
enum Network derives CanEqual:
  case Mainnet, Testnet

/** An extractor whose companion class is not the type it takes. */
final class BuildView
object BuildView:
  def unapply(layout: Layout): Some[ReferenceBuild] = Some(layout.build)

/** Each kind of site of the wart, and what it does not report. A fixture is typed when the suite
  * compiles and never runs; its builds are the stand-in of this module's tests, which has the
  * node's full name.
  */
class BuildMatchesSuite extends munit.FunSuite:

  private def kinds(r: WartTestTraverser.Result): List[String] =
    r.errors.map(_.stripPrefix("[wartremover:BuildMatches] ").takeWhile(_ != ':'))

  test("each message names REF-9"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      (b == ReferenceBuild.Leios, b.ordinal)
    }
    assertEquals(kinds(r), List("build-equality", "build-ordinal"))
    assert(r.errors.forall(_.endsWith(Rules.Ref9)), r.errors)

  test("an equality with a build, in every form"):
    val r = WartTestTraverser(BuildMatches) { (a: ReferenceBuild, b: ReferenceBuild) =>
      given Eq[ReferenceBuild] = Eq.fromUniversalEquals
      (
        b == ReferenceBuild.Leios,
        b != ReferenceBuild.Leios,
        ReferenceBuild.Leios.equals(b),
        b.eq(ReferenceBuild.Leios),
        b ne ReferenceBuild.Leios,
        b === ReferenceBuild.Leios,
        b =!= ReferenceBuild.Leios,
        Eq[ReferenceBuild].eqv(a, b),
        a == b
      )
    }
    assertEquals(kinds(r), List.fill(9)("build-equality"))

  test("a build by any name: a value bound to a case, a type alias, a renamed import, a union"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      import ReferenceBuild.{Leios => L}
      type Build = ReferenceBuild
      val leios = ReferenceBuild.Leios
      val alias: Build = b
      val either: ReferenceBuild.Leios.type | ReferenceBuild.Release11_2.type = ReferenceBuild.Leios
      (leios.ordinal, L.ordinal, alias.ordinal, either.ordinal)
    }
    assertEquals(kinds(r), List.fill(4)("build-ordinal"))

  test("an equality with a value that holds a build as a type argument"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      (Option(b) == Some(ReferenceBuild.Leios), (b, 1) == (ReferenceBuild.Leios, 1))
    }
    assertEquals(kinds(r), List.fill(2)("build-equality"))

  test("an equality through an extension method"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      import Generic.eqv
      b.eqv(ReferenceBuild.Leios)
    }
    assertEquals(kinds(r), List("build-equality"))

  test("an equality through an extension method with a using list, the default no site"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      val after =
        import Contextual.eqv
        (ReferenceBuild.Default.eqv(b), b.eqv(ReferenceBuild.Leios))
      val before =
        import Receiver.eqv
        (ReferenceBuild.Default.eqv(b), b.eqv(ReferenceBuild.Leios))
      (after, before)
    }
    assertEquals(kinds(r), List.fill(2)("build-equality"))

  test("an equality through a function an extension method returns"):
    val r = WartTestTraverser(BuildMatches) { (a: ReferenceBuild, b: ReferenceBuild) =>
      import ByValue.eqv
      (eqv(a)(b), eqv(ReferenceBuild.Default)(b))
    }
    assertEquals(kinds(r), List("build-equality"))

  test("a comparator an extension method returns, applied to two builds"):
    val r = WartTestTraverser(BuildMatches) {
      (c: Comparators, a: ReferenceBuild, b: ReferenceBuild) =>
        import Comparators.eqv
        c.eqv(0)(a, b)
    }
    assertEquals(kinds(r), List("build-equality"))

  test("a method named as an equality that takes a build beside the values it compares"):
    val r = WartTestTraverser(BuildMatches) { (c: Tag, b: ReferenceBuild) =>
      c.eqv(1, 2)(b)
    }
    assertEquals(r.errors, Nil)

  test("a build given to what a comparison returns selects, and is not compared"):
    val r = WartTestTraverser(BuildMatches) { (x: Snapshot, y: Snapshot, b: ReferenceBuild) =>
      import Snapshot.eqv
      x.eqv(y).apply(b)
    }
    assertEquals(r.errors, Nil)

  test("a comparison read once, not again through the value it returns"):
    val r = WartTestTraverser(BuildMatches) { (a: ReferenceBuild, b: ReferenceBuild) =>
      Staged.eqv(a)(b).apply()(using ReferenceBuild.Default)
    }
    assertEquals(kinds(r), List("build-equality"))

  test("a using argument is evidence: no operand, and no default that exempts the operands"):
    val r = WartTestTraverser(BuildMatches) { (a: ReferenceBuild, b: ReferenceBuild, c: Evidence) =>
      given Eq[ReferenceBuild] = Eq.fromUniversalEquals
      val exempted = c.eqv(a, b)(using ReferenceBuild.Default)
      val integers = c.eqv(1, 2)(using b)
      val returned =
        import Ints.eqv
        1.eqv(2)
      (exempted, integers, returned)
    }
    assertEquals(kinds(r), List("build-equality"))

  test("a call read past its using lists, wherever they stand"):
    val r = WartTestTraverser(BuildMatches) {
      (a: ReferenceBuild, b: ReferenceBuild, m: Members, table: Map[ReferenceBuild, Int]) =>
        given Eq[ReferenceBuild] = Eq.fromUniversalEquals
        val leading =
          import Leading.eqv
          (a.eqv(b), ReferenceBuild.Default.eqv(b))
        val keyed = Methods.indexOf(table)(using summon[DummyImplicit])(b)
        val empty = Helpers.eqv(a)(b)(using Nil)
        val returned =
          import ByValueUsing.eqv
          (eqv(a)(b), eqv(a)(ReferenceBuild.Default))
        val member = m.eqv(using summon[DummyImplicit])(b)
        (leading, keyed, empty, returned, member)
    }
    assertEquals(
      kinds(r),
      List(
        "build-equality",
        "build-membership",
        "build-equality",
        "build-equality",
        "build-equality"
      )
    )

  test("a lookup in a set or map an extension method returns"):
    val r = WartTestTraverser(BuildMatches) { (layout: Layout, b: ReferenceBuild) =>
      import Views.*
      (layout.enabled(b), layout.table(b))
    }
    assertEquals(kinds(r), List.fill(2)("build-membership"))

  test("an equality through an extension method with a type parameter of its own"):
    val r = WartTestTraverser(BuildMatches) { (a: ReferenceBuild, b: ReferenceBuild) =>
      given Eq[ReferenceBuild] = Eq.fromUniversalEquals
      import Widening.eqv
      a.eqv(b)
    }
    assertEquals(kinds(r), List("build-equality"))

  test("asking whether a build is the default is not a site, in any form or order"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, o: Option[ReferenceBuild]) =>
      given Eq[ReferenceBuild] = Eq.fromUniversalEquals
      val arm = b match
        case ReferenceBuild.Default => true
        case _                      => false
      val tested = b match
        case _: ReferenceBuild.Default.type => true
        case _                              => false
      val table = Map(ReferenceBuild.Leios -> 1)
      (
        b == ReferenceBuild.Default,
        ReferenceBuild.Default != b,
        b === ReferenceBuild.Default,
        ReferenceBuild.Default === b,
        o.contains(ReferenceBuild.Default),
        table.get(ReferenceBuild.Default),
        arm,
        tested
      )
    }
    assertEquals(r.errors, Nil)

  test("a build looked up in a collection, an option, a map or a set"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, o: Option[ReferenceBuild]) =>
      val some = Set(ReferenceBuild.Leios, ReferenceBuild.Release11_2)
      val table = Map(ReferenceBuild.Leios -> 1)
      val builds = Map[ReferenceBuild, ReferenceBuild](ReferenceBuild.Leios -> ReferenceBuild.Leios)
      (
        some.contains(b),
        List(ReferenceBuild.Leios).indexOf(b),
        Vector(ReferenceBuild.Leios).lastIndexOf(b),
        o.contains(b),
        some(b),
        table.get(b),
        table.getOrElse(b, 0),
        table.isDefinedAt(b),
        Array[ReferenceBuild](ReferenceBuild.Leios).contains(b),
        Map((ReferenceBuild.Leios, 1) -> 1).get((b, 1)),
        builds.getOrElse(b, ReferenceBuild.Default)
      )
    }
    assertEquals(kinds(r), List.fill(11)("build-membership"))

  test("a function of a build, the enum's values and a collection of other values are not sites"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, f: ReferenceBuild => Int) =>
      val o = Option(b)
      (
        f(b),
        ReferenceBuild.values.map(f).sum,
        List(1).contains(1),
        Map(1 -> b).get(1),
        b.toString,
        o == None,
        o.isEmpty
      )
    }
    assertEquals(r.errors, Nil)

  test("a wildcard, a binder of one and a type test where a build is matched"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      val top = b match
        case ReferenceBuild.Leios => 1
        case _                    => 2
      val bound = b match
        case ReferenceBuild.Leios => 1
        case other                => other.ordinal
      val tested = b match
        case ReferenceBuild.Leios => 1
        case _: ReferenceBuild    => 2
      (top, bound, tested)
    }
    assertEquals(
      kinds(r),
      List("build-wildcard", "build-wildcard", "build-ordinal", "build-wildcard")
    )

  test("a wildcard where a build is matched inside a tuple, a case class or an option"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      val tuple = (b, 1) match
        case (ReferenceBuild.Leios, n) => n
        case (_, n)                    => n + 1
      val product = Layout(b, 1) match
        case Layout(ReferenceBuild.Leios, era) => era
        case Layout(_, era)                    => era + 1
      val option = Option(b) match
        case Some(ReferenceBuild.Leios) => 1
        case Some(_)                    => 2
        case None                       => 3
      (tuple, product, option)
    }
    assertEquals(kinds(r), List.fill(3)("build-wildcard"))

  test("a wildcard around a part where a build is named"):
    val r = WartTestTraverser(BuildMatches) {
      (
          b: ReferenceBuild,
          flag: Boolean,
          e: Either[Int, ReferenceBuild],
          net: Network,
          selected: Network,
          v: Layout | String
      ) =>
        val option = Option(b) match
          case Some(ReferenceBuild.Leios) => true
          case _                          => false
        val product = Layout(b, 1) match
          case Layout(ReferenceBuild.Leios, _) => 1
          case other                           => other.era
        val tested = Option(b) match
          case Some(ReferenceBuild.Leios) => 1
          case _: Some[?]                 => 2
          case _: None.type               => 3
        val gated = (flag, b) match
          case (true, ReferenceBuild.Leios) => 1
          case _                            => 2
        val sided = e match
          case Right(ReferenceBuild.Leios) => 1
          case _: Right[?, ?]              => 2
          case Left(_)                     => 3
        // two names may hold one value, so `selected` proves nothing
        val chosen = (net, b) match
          case (`selected`, ReferenceBuild.Leios) => 1
          case (Network.Mainnet, _)               => 2
          case (Network.Testnet, _)               => 3
        // around the extractor's part, both type tests are sites
        val viewed = v match
          case BuildView(ReferenceBuild.Leios) => 1
          case _: Layout                       => 2
          case _: String                       => 3
        (option, product, tested, gated, sided, chosen, viewed)
    }
    assertEquals(kinds(r), List.fill(9)("build-wildcard"))

  test("a build named by a singleton type test, or in a scrutinee that is not only builds"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, mixed: ReferenceBuild | Int) =>
      val singleton = b match
        case _: ReferenceBuild.Leios.type => 1
        case _                            => 2
      val union = mixed match
        case ReferenceBuild.Leios => 1
        case _: Int               => 2
        case _                    => 3
      (singleton, union)
    }
    assertEquals(kinds(r), List.fill(2)("build-wildcard"))

  test("a match that names every build, and a match that names none, are not sites"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, flag: Boolean) =>
      val named = b match
        case ReferenceBuild.Release11_1                        => 1
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => 2
      val bound = b match
        case x @ (ReferenceBuild.Leios | ReferenceBuild.Release11_2) => x.toString
        case ReferenceBuild.Release11_1                              => ""
      val other = (b, 1) match
        case (ReferenceBuild.Leios, _)                                    => 1
        case (ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2, n) => n
      val first = (b, ReferenceBuild.Leios) match
        case (ReferenceBuild.Leios, _)       => 1
        case (ReferenceBuild.Release11_1, _) => 2
        case (ReferenceBuild.Release11_2, _) => 3
      val era = Layout(b, 1) match
        case Layout(build, 1) => build.toString
        case Layout(_, _)     => ""
      val any = b match
        case _: ReferenceBuild => 1
      // each arm names its builds, as REF-9 asks
      val gated = (flag, b) match
        case (true, ReferenceBuild.Leios)                                    => 1
        case (true, ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2) => 2
        case (
              false,
              ReferenceBuild.Leios | ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2
            ) =>
          3
      (named, bound, other, first, era, any, gated)
    }
    assertEquals(r.errors, Nil)

  test("a wildcard is a site even in an arm that shares no value with the arms naming builds"):
    val r = WartTestTraverser(BuildMatches) {
      (
          b: ReferenceBuild,
          flag: Boolean,
          e: Either[Int, ReferenceBuild],
          net: Network,
          o: Option[Int]
      ) =>
        val gated = (flag, b) match
          case (true, ReferenceBuild.Leios)                                    => 1
          case (true, ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2) => 2
          case (false, _)                                                      => 3
        val sided = e match
          case Right(ReferenceBuild.Leios)                                    => 1
          case Right(ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2) => 2
          case _: Left[?, ?]                                                  => 3
        val networks = (net, b) match
          case (Network.Mainnet, ReferenceBuild.Leios)                                    => 1
          case (Network.Mainnet, ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2) => 2
          case (Network.Testnet, _)                                                       => 3
        val optional = (o, b) match
          case (Some(_), ReferenceBuild.Leios)                                    => 1
          case (Some(_), ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2) => 2
          case (None, _)                                                          => 3
        (gated, sided, networks, optional)
    }
    assertEquals(kinds(r), List.fill(4)("build-wildcard"))

  test("an unchecked match and a partial function that name a build"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      val unchecked = (b: @unchecked) match
        case ReferenceBuild.Leios => 1
      val partial = List(b).collect { case ReferenceBuild.Leios => 1 }
      val pairs = List((b, 1)).collect { case (x, 1) => x }
      val annotated = (b: ReferenceBuild @unchecked @Mark) match
        case ReferenceBuild.Leios => 1
      val extracted = List(Layout(b, 1)).collect { case Extract(ReferenceBuild.Leios) => 1 }
      (unchecked, partial, pairs, annotated, extracted)
    }
    assertEquals(kinds(r), List.fill(4)("build-unchecked"))

  test("a definition that suppresses the wart is skipped"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.BuildMatches"))
      def kept: Boolean = b == ReferenceBuild.Leios
      kept
    }
    assertEquals(r.errors, Nil)
