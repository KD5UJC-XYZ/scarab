// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.warts

import org.wartremover.{WartTraverser, WartUniverse}

/** A decision between reference builds that is not an exhaustive match on the build (REF-9). A
  * build is a value whose type is `xyz.kd5ujc.scarab.protocol.ReferenceBuild`, one of its cases or
  * a union of them, by type and not by name: a value bound to a case, an alias of the enum and an
  * import under another name are builds as well. The sites, each message starting with its kind:
  *   - `build-equality`: an equality (`==`, `!=`, `equals`, `eq`, `ne`, the cats `===`, `=!=`,
  *     `eqv` and `neqv`) with a build, or with a value whose type holds one as a type argument
  *     (`Option[ReferenceBuild]`, a tuple of a build and an era);
  *   - `build-membership`: a build looked up in a collection or an `Option`: `contains`, `indexOf`,
  *     `lastIndexOf`, and a `get`, `getOrElse`, `apply` or `isDefinedAt` of a map or set keyed by
  *     builds, all of which take the builds left out as one;
  *   - `build-ordinal`: a build's `ordinal`, which decides by the order of the enum's cases;
  *   - `build-wildcard`: in a match that names a build in an arm, a wildcard, a binder of one or a
  *     type test where a build is matched, at the top or inside a tuple, a case class or an
  *     extractor (`case (_, era) =>` after `case (ReferenceBuild.Leios, era) =>`): it takes the
  *     builds the arms leave out as one. A match that names no build does not decide between
  *     builds, and its binders and wildcards are not sites;
  *   - `build-unchecked`: a match that names a build in an arm and that the compiler does not check
  *     names them all: one whose scrutinee is marked `@unchecked`, and a partial function literal
  *     (`collect { case ReferenceBuild.Leios => ... }`).
  *
  * Not sites: asking whether a value is `ReferenceBuild.Default` (REF-9's exception: the default
  * chooses no behaviour); a function of a build that is not a collection (`ReferenceBuild =>
  * Layout`); a build's fields (`build.name`, `build.pins`), which STR-3 covers where they are
  * Strings.
  *
  * Not seen: a decision on a value that carries a build inside a type with no type argument for it
  * (`layout == other` where `ReferenceLayout` holds the build); a decision on a field derived from
  * the build (`build.stability match`); and an extractor whose parts the wart cannot type (one that
  * is neither a tuple, a case class nor an `Option` of them). Review catches them.
  *
  * A definition that carries the wart's full name in `@SuppressWarnings` is skipped with all it
  * holds; a call to it is checked as any other, its arguments too.
  */
object BuildMatches extends WartTraverser:

  private val buildClass = "xyz.kd5ujc.scarab.protocol.ReferenceBuild"
  private val default = "xyz.kd5ujc.scarab.protocol.ReferenceBuild.Default"
  private val equalities = Set("==", "!=", "equals", "eq", "ne", "===", "=!=", "eqv", "neqv")
  private val catsSyntax = Set("===", "=!=")
  private val searches = Set("contains", "indexOf", "lastIndexOf")
  private val lookups = Set("get", "getOrElse", "apply", "isDefinedAt")
  private val collections = Set("scala.collection.IterableOnce", "scala.Option")
  private val keyed = Set("scala.collection.Map", "scala.collection.Set")

  def apply(u: WartUniverse): u.Traverser =
    new u.Traverser(this):
      import q.reflect.*

      /** `t` widened, without its annotations (`@unchecked`) and aliases. */
      private def plain(t: TypeRepr): TypeRepr =
        t.widen match
          case AnnotatedType(underlying, _) => plain(underlying)
          case w                            => w.dealias

      /** Whether every value of `t` is a build: the enum, one of its cases, or a union of them. */
      private def isBuild(t: TypeRepr): Boolean =
        plain(t) match
          case OrType(a, b) => isBuild(a) && isBuild(b)
          case w =>
            !(w =:= TypeRepr.of[Nothing]) && w.baseClasses.exists(c =>
              Trees.plainName(c) == buildClass
            )

      /** Whether `t` is a build or holds one as a type argument, at any depth. */
      private def holdsBuild(t: TypeRepr): Boolean =
        isBuild(t) || (plain(t) match
          case AppliedType(_, args) => args.exists(holdsBuild)
          case OrType(a, b)         => holdsBuild(a) || holdsBuild(b)
          case AndType(a, b)        => holdsBuild(a) || holdsBuild(b)
          case _                    => false)

      private def derivesFrom(t: TypeRepr, names: Set[String]): Boolean =
        plain(t).baseClasses.exists(c => names(Trees.plainName(c)))

      /** The type arguments `t` gives the first of `names` it derives from. */
      private def argumentsAs(t: TypeRepr, names: Set[String]): List[TypeRepr] =
        val w = plain(t)
        w.baseClasses
          .find(c => names(Trees.plainName(c)))
          .fold(Nil)(c =>
            w.baseType(c) match
              case AppliedType(_, args) => args
              case _                    => Nil
          )

      private def isDefault(t: Term): Boolean =
        Trees.strip(t) match
          case r: Ref => Trees.plainName(r.symbol) == default
          case _      => false

      /** The value a syntax conversion wraps (`catsSyntaxEq(b)(eq)` is `b`). */
      @scala.annotation.tailrec
      private def wrapped(t: Term): Term = t match
        case Apply(_, List(a)) if holdsBuild(a.tpe) => a
        case Apply(f, _)                            => wrapped(f)
        case TypeApply(f, _)                        => wrapped(f)
        case other                                  => other

      /** The name, receiver and first arguments of a call `r.m(a)` or `r.m[T](a)`. */
      private def call(t: Term): Option[(String, Term, List[Term])] = t match
        case Apply(TypeApply(Select(r, m), _), args) => Some((m, r, args))
        case Apply(Select(r, m), args)               => Some((m, r, args))
        case _                                       => None

      private def equality(name: String, receiver: Term, args: List[Term]): Boolean =
        val operands = (if catsSyntax(name) then wrapped(receiver) else receiver) :: args
        equalities(name) && operands.exists(o => holdsBuild(o.tpe)) && !operands.exists(isDefault)

      private def membership(name: String, receiver: Term, args: List[Term]): Boolean =
        args.exists(a => isBuild(a.tpe)) && (
          (searches(name) && derivesFrom(receiver.tpe, collections) &&
            argumentsAs(receiver.tpe, collections).exists(holdsBuild)) ||
            (lookups(name) && argumentsAs(receiver.tpe, keyed).headOption.exists(isBuild))
        )

      /** The types of the parts an extractor takes a value apart into, if it can tell. */
      private def parts(fun: Term, count: Int): Option[List[TypeRepr]] =
        val result = fun.tpe.widen match
          case m: MethodType => m.resType.widen.dealias
          case other         => other.widen.dealias
        def product(t: TypeRepr): Option[List[TypeRepr]] =
          val tuple = t.baseClasses.find(c => Trees.plainName(c).matches("scala\\.Tuple[0-9]+"))
          val fromTuple = tuple.flatMap(c =>
            t.baseType(c) match
              case AppliedType(_, args) if args.size == count => Some(args)
              case _                                          => None
          )
          val cls = t.classSymbol
          fromTuple.orElse(
            cls
              .filter(_.flags.is(Flags.Case))
              .map(c => c.caseFields.map(t.memberType))
              .filter(_.size == count)
          )
        argumentsAs(result, Set("scala.Option")) match
          case List(inner) if count == 1 => Some(List(inner))
          case List(inner)               => product(inner.widen.dealias)
          case _                         => product(result)

      /** Whether the scrutinee is marked `@unchecked`: the compiler does not check it is
        * exhaustive.
        */
      private def unchecked(selector: Term): Boolean =
        def marked(t: TypeRepr): Boolean = t match
          case AnnotatedType(underlying, annotation) =>
            Trees.plainName(annotation.tpe.typeSymbol) == "scala.unchecked" || marked(underlying)
          case _ => false
        selector match
          case Typed(_, Annotated(_, annotation)) =>
            Trees.plainName(annotation.tpe.typeSymbol) == "scala.unchecked"
          case Inlined(_, _, inner) => unchecked(inner)
          case other                => marked(other.tpe)

      /** In `pattern`: whether it names a build where a build is matched, and the wildcards,
        * binders of one and type tests there.
        */
      private def arms(pattern: Tree, expected: TypeRepr): (Boolean, List[Position]) =
        def all(found: List[(Boolean, List[Position])]): (Boolean, List[Position]) =
          (found.exists(_._1), found.flatMap(_._2))
        pattern match
          case Bind(_, inner)         => arms(inner, expected)
          case Alternatives(patterns) => all(patterns.map(arms(_, expected)))
          case Wildcard() | Typed(Wildcard(), _) | TypedOrTest(Wildcard(), _) =>
            (false, if isBuild(expected) then List(pattern.pos) else Nil)
          case Typed(inner, tpt)       => arms(inner, tpt.tpe)
          case TypedOrTest(inner, tpt) => arms(inner, tpt.tpe)
          case Unapply(fun, _, patterns) =>
            parts(fun, patterns.size).fold((false, Nil))(types =>
              all(patterns.zip(types).map(arms(_, _)))
            )
          case _: Term => (isBuild(expected), Nil)
          case _       => (false, Nil)

      /** Whether a match names a build where a build is matched. */
      private def names(m: Match): Boolean =
        m.cases.exists(c => arms(c.pattern, m.scrutinee.tpe)._1)

      /** The match a partial function literal holds: the body of the method its closure, typed as a
        * `PartialFunction`, refers to. The compiler checks no such match for exhaustiveness.
        */
      private def partial(stats: List[Statement], closure: Term): List[Match] =
        closure match
          case Closure(method, Some(sam)) if derivesFrom(sam, Set("scala.PartialFunction")) =>
            stats.collect {
              case d: DefDef if d.symbol == method.symbol =>
                d.rhs.map(Trees.strip).collect { case m: Match => m }
            }.flatten
          case _ => Nil

      override def traverseTree(tree: Tree)(owner: Symbol): Unit =
        tree match
          case d: Definition if hasWartAnnotation(d) => ()
          case Block(stats, closure: Closure) =>
            if partial(stats, closure).exists(names) then
              error(tree.pos, s"build-unchecked: ${Rules.Ref9}")
            super.traverseTree(tree)(owner)
          case Match(selector, cases) =>
            val (named, wildcards) =
              val found = cases.map(c => arms(c.pattern, selector.tpe))
              (found.exists(_._1), found.flatMap(_._2))
            if named then
              wildcards.foreach(pos => error(pos, s"build-wildcard: ${Rules.Ref9}"))
              if unchecked(selector) then error(selector.pos, s"build-unchecked: ${Rules.Ref9}")
            super.traverseTree(tree)(owner)
          case Select(qualifier, "ordinal") if isBuild(qualifier.tpe) =>
            error(tree.pos, s"build-ordinal: ${Rules.Ref9}")
            super.traverseTree(tree)(owner)
          case t: Term =>
            call(t) match
              case Some((name, receiver, args)) if equality(name, receiver, args) =>
                error(t.pos, s"build-equality: ${Rules.Ref9}")
              case Some((name, receiver, args)) if membership(name, receiver, args) =>
                error(t.pos, s"build-membership: ${Rules.Ref9}")
              case _ => ()
            super.traverseTree(tree)(owner)
          case _ => super.traverseTree(tree)(owner)
