// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.warts

import cats.Eq
import cats.syntax.all.*
import org.wartremover.test.WartTestTraverser
import xyz.kd5ujc.scarab.protocol.{Layout, ReferenceBuild}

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
      (b == leios, alias == L, either == b)
    }
    assertEquals(kinds(r), List.fill(3)("build-equality"))

  test("an equality with a value that holds a build as a type argument"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      (Option(b) == Some(ReferenceBuild.Leios), (b, 1) == (ReferenceBuild.Leios, 1))
    }
    assertEquals(kinds(r), List.fill(2)("build-equality"))

  test("asking whether a build is the default is not a site"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      (b == ReferenceBuild.Default, ReferenceBuild.Default != b)
    }
    assertEquals(r.errors, Nil)

  test("a build looked up in a collection, an option, a map or a set"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, o: Option[ReferenceBuild]) =>
      val some = Set(ReferenceBuild.Leios, ReferenceBuild.Release11_2)
      val table = Map(ReferenceBuild.Leios -> 1)
      (
        some.contains(b),
        List(ReferenceBuild.Leios).indexOf(b),
        Vector(ReferenceBuild.Leios).lastIndexOf(b),
        o.contains(b),
        some(b),
        table.get(b),
        table.getOrElse(b, 0),
        table.isDefinedAt(b)
      )
    }
    assertEquals(kinds(r), List.fill(8)("build-membership"))

  test("a function of a build, the enum's values and a collection of other values are not sites"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild, f: ReferenceBuild => Int) =>
      (f(b), ReferenceBuild.values.map(f).sum, List(1).contains(1), Map(1 -> b).get(1), b.toString)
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

  test("a match that names every build, and a match that names none, are not sites"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      val named = b match
        case ReferenceBuild.Release11_1                        => 1
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => 2
      val bound = b match
        case x @ (ReferenceBuild.Leios | ReferenceBuild.Release11_2) => x.toString
        case ReferenceBuild.Release11_1                              => ""
      val other = (b, 1) match
        case (ReferenceBuild.Leios, _)                                    => 1
        case (ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2, n) => n
      val era = Layout(b, 1) match
        case Layout(build, 1) => build.toString
        case Layout(_, _)     => ""
      val any = b match
        case _: ReferenceBuild => 1
      (named, bound, other, era, any)
    }
    assertEquals(r.errors, Nil)

  test("an unchecked match and a partial function that name a build"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      val unchecked = (b: @unchecked) match
        case ReferenceBuild.Leios => 1
      val partial = List(b).collect { case ReferenceBuild.Leios => 1 }
      val pairs = List((b, 1)).collect { case (x, 1) => x }
      (unchecked, partial, pairs)
    }
    assertEquals(kinds(r), List("build-unchecked", "build-unchecked"))

  test("a definition that suppresses the wart is skipped"):
    val r = WartTestTraverser(BuildMatches) { (b: ReferenceBuild) =>
      @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.BuildMatches"))
      def kept: Boolean = b == ReferenceBuild.Leios
      kept
    }
    assertEquals(r.errors, Nil)
