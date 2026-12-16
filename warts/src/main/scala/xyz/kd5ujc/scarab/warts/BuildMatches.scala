// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.warts

import org.wartremover.{WartTraverser, WartUniverse}

/** A decision between reference builds that is not an exhaustive match on the build (REF-9). A
  * build is a value whose type is `xyz.kd5ujc.scarab.protocol.ReferenceBuild`, one of its cases or
  * a union of them, by type and not by name: a value bound to a case, an alias of the enum and an
  * import under another name are builds as well. The sites, each message starting with its kind:
  *   - `build-equality`: an equality (`==`, `!=`, `equals`, `eq`, `ne`, the cats `===`, `=!=`,
  *     `eqv` and `neqv`, as a method, an extension method or through a syntax conversion) with a
  *     build, or with a value whose type holds one as a type argument (`Option[ReferenceBuild]`, a
  *     tuple of a build and an era);
  *   - `build-membership`: a build, or a value holding one, looked up in a collection, an array or
  *     an `Option` of such values (`contains`, `indexOf`, `lastIndexOf`), or in a map or set keyed
  *     by them (`get`, `getOrElse`, `apply`, `isDefinedAt`), all of which take the builds left out
  *     as one;
  *   - `build-ordinal`: a build's `ordinal`, which decides by the order of the enum's cases;
  *   - `build-wildcard`: in a match, a wildcard, a binder of one or a type test that a build can
  *     pass, wherever it covers a part of the scrutinee where another arm names a build: at that
  *     part (`case (_, era) =>` after `case (ReferenceBuild.Leios, era) =>`) or around it (`case _
  *     =>` after `case Some(ReferenceBuild.Leios) =>`). It takes the builds the arms leave out as
  *     one. A part where no arm names a build is not decided on, so a wildcard there is not a
  *     site (`case (ReferenceBuild.Leios, _) =>` over two builds), nor is any binder of a match
  *     that names no build;
  *   - `build-unchecked`: a match that names a build in an arm and that the compiler does not check
  *     names them all: one whose scrutinee is marked `@unchecked`, whatever other annotations it
  *     carries, and a partial function literal (`collect { case ReferenceBuild.Leios => ... }`).
  *
  * A build is named by a stable pattern of a build type (`ReferenceBuild.Leios`, a value bound to
  * a case) or by a type test of one case's singleton type (`_: ReferenceBuild.Leios.type`), in a
  * scrutinee of any type.
  *
  * Not sites: asking whether a value is `ReferenceBuild.Default` (REF-9's exception: the default
  * chooses no behaviour), as an equality in any form, a lookup, or an arm `case
  * ReferenceBuild.Default =>`; asking whether a value holding builds is empty (`opt == None`); a
  * function of a build that is not a collection (`ReferenceBuild => Layout`); a build's fields
  * (`build.name`, `build.pins`), which STR-3 covers where they are Strings.
  *
  * Not seen: a decision on a value that carries a build inside a type with no type argument for it
  * (`layout == other` where `ReferenceLayout` holds the build); a decision on a field derived from
  * the build (`build.stability match`); a comparison inside a generic helper (`inline def same[A](x:
  * A, y: A) = x == y`), whose own operands are no builds; a collection passed as a predicate
  * (`builds.filter(Set(ReferenceBuild.Leios))`). Review catches them.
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
  private val collections =
    Set("scala.collection.IterableOnce", "scala.Option", "scala.collection.ArrayOps")
  private val keyed = Set("scala.collection.Map", "scala.collection.Set")
  private val containers = Set("scala.collection.IterableOnce", "scala.Option")

  /** Where in a scrutinee a pattern stands: the extractor and index of each part taken apart,
    * outermost first (`Some(_)` and `Right(_)` take different parts).
    */
  private type Path = List[(String, Int)]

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

      private def isDefault(t: Tree): Boolean =
        t match
          case term: Term =>
            Trees.strip(term) match
              case r: Ref => Trees.plainName(r.symbol) == default
              case _      => false
          case _ => false

      /** An empty container (`None`, `Nil`): its elements are `Nothing`, so it holds no build. */
      private def empty(t: Term): Boolean =
        val elements = argumentsAs(t.tpe, containers)
        elements.nonEmpty && elements.forall(e => plain(e) =:= TypeRepr.of[Nothing])

      /** The value a syntax conversion wraps (`catsSyntaxEq(b)(eq)` is `b`): its first argument
        * that is not a given instance.
        */
      @scala.annotation.tailrec
      private def wrapped(t: Term): Term = t match
        case Apply(f, List(a)) if holdsBuild(a.tpe) && !usingList(f) => a
        case Apply(f, _)                                             => wrapped(f)
        case TypeApply(f, _)                                         => wrapped(f)
        case other                                                   => other

      /** Whether `f`'s next argument list is a `using` (or `implicit`) one. */
      private def usingList(f: Term): Boolean =
        f.tpe.widen match
          case m: MethodType => m.isImplicit
          case _             => false

      private def isExtension(f: Term): Boolean =
        Trees.callee(f).exists(_.symbol.flags.is(Flags.ExtensionMethod))

      /** The name, receiver and first arguments of a call: `r.m(a)`, `r.m[T](a)`, and an extension
        * method's `r.m(a)`, which is `m(r)(a)`.
        */
      private def call(t: Term): Option[(String, Term, List[Term])] = t match
        case Apply(Apply(f, List(r)), args) if isExtension(f) =>
          Trees.callee(f).map(c => (c.symbol.name, r, args))
        case Apply(TypeApply(Select(r, m), _), args) => Some((m, r, args))
        case Apply(Select(r, m), args)               => Some((m, r, args))
        case _                                       => None

      private def equality(name: String, receiver: Term, args: List[Term]): Boolean =
        val operand = if catsSyntax(name) then wrapped(Trees.strip(receiver)) else receiver
        val operands = operand :: args
        equalities(name) && operands.exists(o => holdsBuild(o.tpe)) &&
        !operands.exists(isDefault) && !operands.exists(empty)

      private def membership(name: String, receiver: Term, args: List[Term]): Boolean =
        args.exists(a => holdsBuild(a.tpe)) && !args.exists(isDefault) && (
          (searches(name) && argumentsAs(receiver.tpe, collections).exists(holdsBuild)) ||
            (lookups(name) && argumentsAs(receiver.tpe, keyed).headOption.exists(holdsBuild))
        )

      /** Whether the scrutinee is marked `@unchecked`, among any other annotations: the compiler
        * does not check that the match is exhaustive.
        */
      private def unchecked(selector: Term): Boolean =
        def marked(t: TypeRepr): Boolean = t match
          case AnnotatedType(underlying, annotation) =>
            Trees.plainName(annotation.tpe.typeSymbol) == "scala.unchecked" || marked(underlying)
          case _ => false
        selector match
          case Typed(_, tpt)        => marked(tpt.tpe) || marked(selector.tpe)
          case Inlined(_, _, inner) => unchecked(inner)
          case other                => marked(other.tpe)

      /** What a pattern does with the parts of the scrutinee: the parts where it names a build,
        * with the build's type, and the wildcards it has, each with its part, position, and the
        * type a type test requires of it (none for a wildcard, which takes anything).
        */
      private final case class Arms(
          named: List[(Path, TypeRepr)],
          wildcards: List[(Path, Position, Option[TypeRepr])]
      ):
        def ++(other: Arms): Arms = Arms(named ++ other.named, wildcards ++ other.wildcards)

      private val none = Arms(Nil, Nil)

      /** A type test of one build's singleton type (`_: ReferenceBuild.Leios.type`) names it. */
      private def singleton(t: TypeRepr): Boolean =
        t.dealias match
          case _: TermRef => isBuild(t)
          case _          => false

      private def arms(pattern: Tree, path: Path): Arms =
        pattern match
          case Bind(_, inner)               => arms(inner, path)
          case Alternatives(patterns)       => patterns.map(arms(_, path)).foldLeft(none)(_ ++ _)
          case Wildcard()                   => Arms(Nil, List((path, pattern.pos, None)))
          case Typed(Wildcard(), tpt)       => tested(pattern, tpt.tpe, path)
          case TypedOrTest(Wildcard(), tpt) => tested(pattern, tpt.tpe, path)
          case Typed(inner, _)              => arms(inner, path)
          case TypedOrTest(inner, _)        => arms(inner, path)
          case Unapply(fun, _, patterns) =>
            val extractor = Trees.callee(fun).fold("")(c => Trees.plainName(c.symbol))
            patterns.zipWithIndex
              .map((p, i) => arms(p, path :+ (extractor -> i)))
              .foldLeft(none)(_ ++ _)
          case t: Term if isBuild(t.tpe) && !isDefault(t) => Arms(List(path -> plain(t.tpe)), Nil)
          case _                                          => none

      private def tested(pattern: Tree, required: TypeRepr, path: Path): Arms =
        if singleton(required) then Arms(List(path -> plain(required)), Nil)
        else Arms(Nil, List((path, pattern.pos, Some(required))))

      /** The wildcards of a match that take builds its arms leave out: each covers a part where an
        * arm names a build, at that part or around it. A type test there is one if a build of that
        * type passes it, and around it unless it tests for one value (`_: None.type`).
        */
      private def covering(found: Arms): List[Position] =
        def stable(t: TypeRepr): Boolean = t.dealias match
          case _: TermRef => true
          case _          => false
        found.wildcards.collect {
          case (at, pos, required)
              if found.named.exists((part, build) =>
                part.startsWith(at) && required
                  .forall(r => if at == part then build <:< r else !stable(r))
              ) =>
            pos
        }

      /** Whether a match names a build somewhere in its arms. */
      private def names(m: Match): Boolean =
        m.cases.exists(c => arms(c.pattern, Nil).named.nonEmpty)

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
            val found = cases.map(c => arms(c.pattern, Nil)).foldLeft(none)(_ ++ _)
            covering(found).foreach(pos => error(pos, s"build-wildcard: ${Rules.Ref9}"))
            if found.named.nonEmpty && unchecked(selector) then
              error(selector.pos, s"build-unchecked: ${Rules.Ref9}")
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
