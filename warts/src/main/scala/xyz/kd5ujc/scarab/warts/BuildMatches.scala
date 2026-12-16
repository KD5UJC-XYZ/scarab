// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.warts

import org.wartremover.{WartTraverser, WartUniverse}

/** A decision between reference builds that is not an exhaustive match on the build (REF-9). A
  * build is a value whose type is `xyz.kd5ujc.scarab.protocol.ReferenceBuild`, one of its cases or
  * a union of them, by type and not by name: a value bound to a case, an alias of the enum and an
  * import under another name are builds as well. The sites, each message starting with its kind:
  *   - `build-equality`: an equality (`==`, `!=`, `equals`, `eq`, `ne`, the cats `===`, `=!=`,
  *     `eqv` and `neqv`, as a method, an extension method, a function an extension method returns
  *     or through a syntax conversion) with a build, or with a value whose type holds one as a
  *     type argument (`Option[ReferenceBuild]`, a tuple of a build and an era). A call is read
  *     once, where every list its method takes is given, whatever `using` lists stand before or
  *     after its receiver. The values it compares are the receiver and the one argument of its
  *     one explicit list (`a == b`), or the two arguments of that list (`Eq[A].eqv(a, b)`, a
  *     comparator's `apply(a, b)`);
  *   - `build-membership`: a build, or a value holding one, looked up in a collection, an array or
  *     an `Option` of such values (`contains`, `indexOf`, `lastIndexOf`), or in a map or set keyed
  *     by them (`get`, `getOrElse`, `apply`, `isDefinedAt`), an extension method's set or map
  *     too (`layout.enabled(b)`), all of which take the builds left out as one;
  *   - `build-ordinal`: a build's `ordinal`, which decides by the order of the enum's cases;
  *   - `build-wildcard`: in a match, a wildcard, a binder of one or a type test that a build can
  *     pass, wherever it covers a part of the scrutinee where another arm names a build: at that
  *     part (`case (_, era) =>` after `case (ReferenceBuild.Leios, era) =>`) or around it (`case _
  *     =>` after `case Some(ReferenceBuild.Leios) =>`). It takes the builds the arms leave out as
  *     one. A part where no arm names a build is not decided on, so a wildcard there is not a
  *     site (`case (ReferenceBuild.Leios, _) =>` over two builds), nor is any binder of a match
  *     that names no build, nor a test for one value that is no build (`_: None.type`). A
  *     wildcard is a site even in an arm that shares no value with the arms naming builds (`case
  *     (false, _) =>` beside `case (true, ReferenceBuild.Leios) =>`): the wart does not try to
  *     prove arms apart, as equal values can hide behind different patterns. Name the builds in
  *     that arm too (`case (false, ReferenceBuild.Leios | ...) =>`), as REF-9 asks, or split the
  *     match;
  *   - `build-unchecked`: a match that names a build in an arm and that the compiler does not check
  *     names them all: one whose scrutinee is marked `@unchecked`, whatever other annotations it
  *     carries, and a partial function literal (`collect { case ReferenceBuild.Leios => ... }`).
  *
  * A build is named by a stable pattern of a build type (`ReferenceBuild.Leios`, a value bound to
  * a case) or by a type test of one case's singleton type (`_: ReferenceBuild.Leios.type`), in a
  * scrutinee of any type.
  *
  * Not sites: asking whether a value is `ReferenceBuild.Default` (REF-9's exception: the default
  * chooses no behaviour), as an equality in any form, a lookup of it (`table.getOrElse(b,
  * ReferenceBuild.Default)` still looks up `b`), or an arm `case ReferenceBuild.Default =>` or
  * `case _: ReferenceBuild.Default.type =>`; asking whether a value holding builds is empty (`opt == None`); a
  * function of a build that is not a collection (`ReferenceBuild => Layout`); a build's fields
  * (`build.name`, `build.pins`), which STR-3 covers where they are Strings.
  *
  * Not seen: a decision on a value that carries a build inside a type with no type argument for it
  * (`layout == other` where `ReferenceLayout` holds the build); a decision on a field derived from
  * the build (`build.stability match`); a comparison inside a generic helper (`inline def same[A](x:
  * A, y: A) = x == y`), whose own operands are no builds; a collection passed as a predicate
  * (`builds.filter(Set(ReferenceBuild.Leios))`); a build given in a `using` list (`m.eqv(using b)`,
  * `table.indexOf(using b)`), which the wart reads as evidence, never as an operand or a key; a
  * method named as an equality whose arguments stand in more than one explicit list
  * (`c.eqv(0)(a, b)`, `c.eqv(a, b)(tag)`), whose compared values the wart cannot tell from its
  * other arguments; the value an extension method returns, applied, beyond the two shapes read
  * (`eqv(a)(b)` after a receiver alone, a comparator's `r.eqv(0)(a, b)`): after an empty list
  * (`a.eqv()(b)`), or a lookup through an `apply` that is no map's or set's
  * (`registry.contains(0)(b)` where `contains(0)` gives a collection with an `apply` of its own);
  * and two extractors that take the same build from a value (`case Extract(ReferenceBuild.Leios)
  * =>` beside `case Layout(_, _) =>`, where both read the layout's build), whose parts the wart
  * cannot tell are one. Review catches them.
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

      /** How many lists of arguments, types and terms, an application gives its method. */
      @scala.annotation.tailrec
      private def filled(t: Term, count: Int): Int = t match
        case Apply(g, _)        => filled(g, count + 1)
        case TypeApply(g, _)    => filled(g, count + 1)
        case Inlined(_, Nil, e) => filled(e, count)
        case _                  => count

      /** Whether `f` 's next argument list is a `using` (or `implicit`) one: the parameter list of
        * its method that so many applications (of types and of terms) have filled before.
        */
      private def usingList(f: Term): Boolean =
        Trees
          .callee(f)
          .flatMap(c => c.symbol.paramSymss.lift(filled(f, 0)))
          .flatMap(_.headOption)
          .exists(p => p.flags.is(Flags.Given) || p.flags.is(Flags.Implicit))

      /** The method an application calls and every list of terms it gives it, innermost first, each
        * marked whether it is a `using` list, leaving out type arguments.
        */
      private def applied(t: Term): Option[(Ref, List[(Boolean, List[Term])])] =
        @scala.annotation.tailrec
        def go(
            t: Term,
            lists: List[(Boolean, List[Term])]
        ): Option[(Ref, List[(Boolean, List[Term])])] = t match
          case Apply(f, args)     => go(f, (usingList(f), args) :: lists)
          case TypeApply(f, _)    => go(f, lists)
          case Inlined(_, Nil, e) => go(e, lists)
          case r: Ref             => Some((r, lists))
          case _                  => None
        go(t, Nil)

      /** Whether an application gives its method every list it takes, types and terms: the call is
        * read there, once, and not at the applications inside it.
        */
      private def complete(t: Term): Boolean =
        Trees.callee(t).exists(c => filled(t, 0) >= c.symbol.paramSymss.size)

      private def extension(m: Ref): Boolean = m.symbol.flags.is(Flags.ExtensionMethod)

      /** A reading of a call: its name, receiver and the lists of arguments it is given explicitly,
        * in order. Its `using` arguments are evidence, never operands or keys.
        */
      private final case class Call(name: String, receiver: Term, explicit: List[List[Term]])

      private def explicitLists(lists: List[(Boolean, List[Term])]): List[List[Term]] =
        lists.collect { case (false, args) => args }

      /** A complete extension method call, its receiver the one argument of its first explicit
        * list, whatever `using` lists stand before or after it.
        */
      private def extensionCall(t: Term): Option[Call] =
        applied(t).filter((m, _) => extension(m) && complete(t)).flatMap { (m, lists) =>
          explicitLists(lists) match
            case (receiver :: Nil) :: rest => Some(Call(m.symbol.name, receiver, rest))
            case _                         => None
        }

      /** Every reading of a call, at its complete application: an extension method's `r.m(a)`,
        * which is `m(r)(a)`; a member's `r.m(a)`; and the `apply` of what an extension method
        * returns, read as that method's call: on its receiver when the method was given its
        * receiver alone (`r.m(a)` where `m` gives a function), and otherwise only as a comparator's
        * `apply` of two values (`r.m(0)(a, b)`). One value given to what a call with arguments of
        * its own returns (`x.eqv(y)(build)`) selects; it is not compared.
        */
      private def call(t: Term): List[Call] =
        if !complete(t) then Nil
        else
          applied(t).toList.flatMap { (m, lists) =>
            val explicit = explicitLists(lists)
            val member = m match
              case Select(receiver, name) if !extension(m) => List(Call(name, receiver, explicit))
              case _                                       => Nil
            val returned = m match
              case Select(inner, "apply") =>
                extensionCall(inner).toList.flatMap { c =>
                  if c.explicit.isEmpty then List(c.copy(explicit = explicit))
                  else
                    explicit match
                      case List(List(_, _)) => List(Call(c.name, inner, explicit))
                      case _                => Nil
                }
              case _ => Nil
            extensionCall(t).toList ++ member ++ returned
          }

      /** The values an equality compares: the receiver and the one argument of its one explicit
        * list (`a == b`, `a.eqv(b)`), or the two arguments of that list (`Eq[A].eqv(a, b)`). A call
        * with other explicit lists is not read, as which of its arguments it compares is the
        * method's own business.
        */
      private def operands(c: Call): List[Term] =
        val receiver = if catsSyntax(c.name) then wrapped(Trees.strip(c.receiver)) else c.receiver
        c.explicit match
          case List(List(x))    => List(receiver, x)
          case List(List(x, y)) => List(x, y)
          case _                => Nil

      /** An equality: one of its values a build or holding one, none the default and none an empty
        * container (`opt == None`).
        */
      private def equality(c: Call): Boolean =
        val compared = operands(c)
        equalities(c.name) && compared.exists(o => holdsBuild(o.tpe)) &&
        !compared.exists(isDefault) && !compared.exists(empty)

      /** A lookup of a build: the element or key it looks up, the first argument of its first
        * explicit list (`table.getOrElse(b, Default)` looks up `b`), holds a build that is not the
        * default.
        */
      private def membership(c: Call): Boolean =
        c.explicit.headOption
          .flatMap(_.headOption)
          .exists(key => holdsBuild(key.tpe) && !isDefault(key)) && (
          (searches(c.name) && argumentsAs(c.receiver.tpe, collections).exists(holdsBuild)) ||
            (lookups(c.name) && argumentsAs(c.receiver.tpe, keyed).headOption.exists(holdsBuild))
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

      /** A type test: one of a build's singleton type names it; one of another value's singleton
        * type (`_: None.type`) tests for that one value and is no wildcard; any other is a wildcard
        * that takes what passes it.
        */
      private def tested(pattern: Tree, required: TypeRepr, path: Path): Arms =
        required.dealias match
          case t: TermRef if Trees.plainName(t.termSymbol) == default => none
          case _: TermRef if singleton(required) => Arms(List(path -> plain(required)), Nil)
          case _: TermRef                        => none
          case _ => Arms(Nil, List((path, pattern.pos, Some(required))))

      /** The wildcards of a match that take builds its arms leave out: each covers a part where an
        * arm names a build, at that part or around it, whatever else the arms fix; REF-9 asks every
        * arm to name its builds. A type test at that part is one if a build of that type passes it.
        */
      private def covering(all: List[Arms]): List[Position] =
        val named = all.flatMap(_.named)
        all.flatMap(_.wildcards).collect {
          case (at, pos, required)
              if named.exists((part, build) =>
                part.startsWith(at) && required.forall(r => at != part || build <:< r)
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
            val found = cases.map(c => arms(c.pattern, Nil))
            covering(found).foreach(pos => error(pos, s"build-wildcard: ${Rules.Ref9}"))
            if found.exists(_.named.nonEmpty) && unchecked(selector) then
              error(selector.pos, s"build-unchecked: ${Rules.Ref9}")
            super.traverseTree(tree)(owner)
          case Select(qualifier, "ordinal") if isBuild(qualifier.tpe) =>
            error(tree.pos, s"build-ordinal: ${Rules.Ref9}")
            super.traverseTree(tree)(owner)
          case t: Term =>
            val readings = call(t)
            if readings.exists(equality) then error(t.pos, s"build-equality: ${Rules.Ref9}")
            else if readings.exists(membership) then
              error(t.pos, s"build-membership: ${Rules.Ref9}")
            super.traverseTree(tree)(owner)
          case _ => super.traverseTree(tree)(owner)
