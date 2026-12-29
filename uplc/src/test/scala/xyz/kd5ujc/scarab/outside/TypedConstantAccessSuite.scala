// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.outside

/** No code outside the evaluator's package can make a constant with a type index (`Constant.Typed`,
  * #1403), nor a plan of the decoder that holds one: the `fromProduct` of any case class would take
  * a constant of any type for it. This suite is in a package outside for that reason. Each check
  * has beside it the same code with a type that may be named.
  */
final class TypedConstantAccessSuite extends munit.FunSuite:
  private def refused(errors: String, name: String): Unit =
    assert(errors.contains(name) && errors.contains("cannot be accessed"), errors)

  test("the mirror of a case class that holds an indexed constant") {
    refused(
      compileErrors("""
        import xyz.kd5ujc.scarab.uplc.Constant
        summon[scala.deriving.Mirror.ProductOf[Some[Constant.Typed.Of[Boolean]]]]
          .fromProduct(Tuple1(Constant.Unit))
      """),
      "Typed"
    )
    assertEquals(
      compileErrors("""
        import xyz.kd5ujc.scarab.uplc.Constant
        summon[scala.deriving.Mirror.ProductOf[Some[Constant]]].fromProduct(Tuple1(Constant.Unit))
      """),
      ""
    )
  }

  test("the constructors of indexed constants and types") {
    refused(compileErrors("xyz.kd5ujc.scarab.uplc.Constant.Typed.bool(true)"), "Typed")
    refused(compileErrors("xyz.kd5ujc.scarab.uplc.Constant.Typed.Uni.bool"), "Typed")
    assertEquals(compileErrors("xyz.kd5ujc.scarab.uplc.Constant.Bool(true)"), "")
  }

  test("the decoder's plans, their mirrors and constructors") {
    refused(
      compileErrors("""
        import xyz.kd5ujc.scarab.uplc.flat.ConstantDecoder
        summon[scala.deriving.Mirror.ProductOf[ConstantDecoder.Plan.Shared[Boolean]]]
      """),
      "Plan"
    )
    refused(compileErrors("xyz.kd5ujc.scarab.uplc.flat.ConstantDecoder.Plan.Shared"), "Plan")
    assertEquals(compileErrors("xyz.kd5ujc.scarab.uplc.flat.ConstantDecoder.value"), "")
  }
