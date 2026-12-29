// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.ScalaCheckSuite
import scala.collection.immutable.SortedMap
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.{Bytes, CollidingBytes}

/** [[Value.sum]] is the value a fold of `+` gives, which it replaces where the rules sum what a
  * transaction spends and produces, and its maps are sorted whatever the hash codes of the names.
  */
class ValueSumSuite extends ScalaCheckSuite:
  // few policies and names, quantities of either sign and zero, so that sums cancel and prune
  private val key: Gen[Bytes] = Gen.choose(0, 3).map(i => Bytes(Vector.fill(i)(i.toByte)))
  private val assets: Gen[Map[Bytes, Map[Bytes, BigInt]]] =
    Gen.mapOf(Gen.zip(key, Gen.mapOf(Gen.zip(key, Gen.choose(-3, 3).map(BigInt(_))))))
  private val value: Gen[Value] = Gen.zip(Gen.choose(-5, 5).map(BigInt(_)), assets).map(Value(_, _))

  property("the sum of values is their fold under +") {
    Prop.forAll(Gen.listOf(value)) { values =>
      assertEquals(Value.sum(values), values.foldLeft(Value.zero)(_ + _))
    }
  }

  property(
    "what a mint creates and destroys are its positive and its negated negative quantities"
  ) {
    Prop.forAll(assets) { mint =>
      def kept(keep: BigInt => Boolean) = mint.view
        .mapValues(_.filter((_, q) => keep(q)).view.mapValues(_.abs).toMap)
        .filter(_._2.nonEmpty)
        .toMap
      assertEquals(Value.minted(mint), Value(0, kept(_ > 0)))
      assertEquals(Value.burned(mint), Value(0, kept(_ < 0)))
    }
  }

  test(
    "a value added to or taken from one without its policy keeps names of one hash code sorted"
  ) {
    // the collateral return is taken from the collateral's balance before any size is checked
    // (`validateCollateralContainsNonADA`, `Babbage/Rules/Utxo.hs:253-292`, cardano-ledger f649f975)
    val names = CollidingBytes.of(2000, 7)
    val policy = Bytes(Vector.fill(28)(1.toByte))
    val held = Value(3, SortedMap(policy -> SortedMap.from(names.map(_ -> BigInt(2)))))
    val other =
      Value(5, SortedMap(Bytes(Vector.fill(28)(2.toByte)) -> SortedMap(names.head -> BigInt(1))))
    Vector(Value.zero, Value.coin(5), other).foreach { from =>
      Vector((from + held, BigInt(2)), (from - held, BigInt(-2))).foreach { (got, quantity) =>
        assertEquals(got.assets - policy, from.assets)
        assertEquals(got.assets(policy), names.map(_ -> quantity).toMap)
        assert((got.assets +: got.assets.values.toVector).forall(_.isInstanceOf[SortedMap[?, ?]]))
      }
    }
  }

  test("a value is shown the same whatever class of map holds its assets") {
    // the text of a conservation refusal, which showed an ada-only value's assets as `Map()`
    assertEquals(Value.coin(5).toString, "Value(5,Map())")
    assertEquals(Value.sum(Vector(Value.coin(2), Value.coin(3))).toString, "Value(5,Map())")
    def name(i: Int) = Bytes(Vector(i.toByte))
    val names = (1 to 6).map(i => name(i) -> BigInt(i))
    val shown = names.map((n, q) => s"$n -> $q").mkString("Map(", ", ", ")")
    Vector(names.toMap, names.reverse.toMap, SortedMap.from(names)).foreach(held =>
      assertEquals(Value(1, Map(name(9) -> held)).toString, s"Value(1,Map(${name(9)} -> $shown))")
    )
  }

  test("the sum of names of one hash code holds each of them, in sorted maps") {
    val policy = Bytes(Vector.fill(28)(9.toByte))
    val names = CollidingBytes.of(20000, 7)
    val values = names.grouped(500).map(g => Value(1, Map(policy -> g.map(_ -> BigInt(2)).toMap)))
    val total = Value.sum(values)
    assertEquals(total.coin, BigInt(40))
    assertEquals(total.assets.get(policy).map(_.size), Some(names.size))
    assert(
      total.assets.get(policy).exists(_.isInstanceOf[scala.collection.immutable.SortedMap[?, ?]])
    )
  }
