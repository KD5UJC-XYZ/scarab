// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.annotation.tailrec
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  Certificate,
  NativeScript as FlatNativeScript,
  ParamUpdate,
  RewardAccount,
  TxBody as FlatTxBody,
  Update as FlatUpdate
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{EraTag, StakePoolParams, Withdrawals}

/** The comparisons the test kits of Shelley, Allegra and Mary share against the node's flat
  * decoder, each read on the flat side apart from the code under test: the update's proposals by
  * delegate, the withdrawals by reward account, a pool registration's metadata hash, a native
  * script's children, and the fields of later eras left empty.
  */
object EarlyEraTestKit:
  /** One field of the era's value against the flat value's, a difference named by the field. */
  private def check[A](field: String, era: A, flat: A): Vector[String] =
    if era == flat then Vector.empty else Vector(s"$field: era $era, flat $flat")

  /** Where the update's proposals, the map PPUP reads ([[KeptUpdate.proposed]]), differ from the
    * flat update's: the same delegates, and each delegate's update as stored and as its values read
    * from them by the typed update's stored reader ([[KeptPParamsUpdate.fromStored]]), and its
    * values the flat interpretation's ([[proposalValueDifferences]]).
    */
  def proposalDifferences[E <: EraTag](era: Option[KeptUpdate[E]], flat: Option[FlatUpdate])(using
      EraPParamsToBabbage[E],
      Era[E]
  ): Vector[String] =
    check(
      "update proposals",
      era.map(
        _.proposed.updates.toVector.map((h, k) => h.bytes -> (k.stored, Right(k.update))).toMap
      ),
      flat.map(
        _.proposals.map((raw, fields) =>
          raw -> (fields, KeptPParamsUpdate.fromStored[E](fields).map(_.update))
        )
      )
    ) ++ proposalValueDifferences(era, flat)

  /** Where the values each delegate's update sets differ from the flat interpretation of the flat
    * proposal's fields ([[ParamUpdate.typed]], a reader apart from the era's field readers): the
    * era's update written by its encoder ([[PParamsUpdate.encodePParamsUpdate]]), each field it
    * sets read by that interpretation, so a field the era's reader left unset or read wrong is a
    * difference, by delegate.
    */
  def proposalValueDifferences[E <: EraTag](
      era: Option[KeptUpdate[E]],
      flat: Option[FlatUpdate]
  )(using EraPParamsToBabbage[E]): Vector[String] =
    def fields(encoded: Bytes): Either[Bytes, ParamUpdate] =
      Cbor.decode(encoded, Cbor.Limits.Unbounded).toOption.map(_.value) match
        case Some(Value.Map(kvs)) =>
          kvs
            .traverse((k, v) =>
              k.value match
                case Value.UInt(key) if key.isValidInt => Right(key.toInt -> v.original)
                case _                                 => Left(encoded)
            )
            .map(fs => ParamUpdate(fs.toMap))
        case _ => Left(encoded)
    check(
      "update proposals' values",
      era.map(
        _.proposed.updates.toVector
          .map((h, k) =>
            h.bytes -> fields(PParamsUpdate.encodePParamsUpdate(k.update).bytes)
              .map(ParamUpdate.typed)
          )
          .toMap
      ),
      flat.map(_.proposals.map((raw, f) => raw -> Right(ParamUpdate.typed(f))))
    )

  /** Where the withdrawals, each account projected back onto the node's reward account
    * ([[Convert.rewardAccountBack]]), differ from the flat body's, account by account.
    */
  def withdrawalDifferences(era: Withdrawals, flat: FlatTxBody): Vector[String] =
    check(
      "withdrawals",
      era.unWithdrawals.toVector.map((a, c) => Convert.rewardAccountBack(a) -> c.value).toMap,
      flat.withdrawals.map((a: RewardAccount, c) => a -> c.value)
    )

  /** Where the metadata hash of each pool registration differs from the hash the flat
    * registration's metadata term holds, read from that term's own bytes as plain CBOR: the value
    * POOL checks the length of.
    */
  def poolMetadataDifferences(era: Vector[StakePoolParams], flat: FlatTxBody): Vector[String] =
    def hash(term: Bytes): Either[Bytes, Bytes] =
      Cbor.decode(term, Cbor.Limits.Unbounded).toOption.map(_.value) match
        case Some(Value.Arr(Vector(_, h))) =>
          h.value match
            case Value.ByteString(b) => Right(b)
            case _                   => Left(term)
        case _ => Left(term)
    check(
      "pool registrations' metadata hashes",
      era.map(_.metadata.map(m => Right(m.hash))),
      flat.certificates.collect { case Certificate.RegisterPool(p) => p.metadata.map(hash) }
    )

  /** The fields of the eras after Mary, which the flat body leaves empty, compared as empty. */
  def laterEraDifferences(flat: FlatTxBody): Vector[String] =
    Vector(
      check("later eras' fields", Option.empty[Bytes], flat.scriptDataHash),
      check(
        "Alonzo's and Babbage's fields",
        (Vector.empty, Vector.empty, Option.empty[BigInt], Vector.empty, None, None),
        (
          flat.collateral,
          flat.requiredSigners,
          flat.networkId,
          flat.referenceInputs,
          flat.collateralReturn,
          flat.totalCollateral
        )
      ),
      check(
        "Conway's fields",
        (false, BigInt(0), Option.empty[BigInt], 0, 0),
        (
          flat.hasGovernance,
          flat.donation,
          flat.currentTreasury,
          flat.votes.size,
          flat.proposals.size
        )
      )
    ).flatten

  /** A native script as the walk reads it ([[childrenDifferences]]): its bytes, its tree and the
    * nodes of its children, in order.
    */
  trait ScriptNode[N]:
    def raw(n: N): Bytes
    def script(n: N): FlatNativeScript
    def children(n: N): Vector[N]

  given [F <: NativeForm]: ScriptNode[NativeScriptRep[F]] with
    def raw(n: NativeScriptRep[F]): Bytes = n.raw
    def script(n: NativeScriptRep[F]): FlatNativeScript = n.script
    def children(n: NativeScriptRep[F]): Vector[NativeScriptRep[F]] = n.children

  /** The items a native script's item holds as its children: the list of all (1), any (2) and at
    * least (3, after its count) of `[tag, ...]`, none for a signature or a time lock.
    */
  private def childItems(n: Node): Option[Vector[Node]] =
    n.value match
      case Value.Arr(xs) =>
        xs.headOption.map(_.value) match
          case Some(Value.UInt(t)) if t == 1 || t == 2 =>
            xs.lift(1).map(_.value).collect { case Value.Arr(cs) => cs }
          case Some(Value.UInt(t)) if t == 3 =>
            xs.lift(2).map(_.value).collect { case Value.Arr(cs) => cs }
          case Some(_) => Some(Vector.empty)
          case None    => None
      case _ => None

  private def flatChildren(s: FlatNativeScript): Vector[FlatNativeScript] = s match
    case FlatNativeScript.AllOf(ss)   => ss
    case FlatNativeScript.AnyOf(ss)   => ss
    case FlatNativeScript.NOfK(_, ss) => ss
    case FlatNativeScript.Sig(_) | FlatNativeScript.InvalidBefore(_) |
        FlatNativeScript.InvalidHereafter(_) =>
      Vector.empty

  /** A native script's own node, without its children: its wire tag (`native_script` of the eras'
    * CDDL) and what it holds itself, a key hash or a number.
    */
  private type Head = (BigInt, Option[Bytes], Option[BigInt])

  private def head(s: FlatNativeScript): Head = s match
    case FlatNativeScript.Sig(h)              => (0, Some(h), None)
    case FlatNativeScript.AllOf(_)            => (1, None, None)
    case FlatNativeScript.AnyOf(_)            => (2, None, None)
    case FlatNativeScript.NOfK(n, _)          => (3, None, Some(n))
    case FlatNativeScript.InvalidBefore(t)    => (4, None, Some(t))
    case FlatNativeScript.InvalidHereafter(t) => (5, None, Some(t))

  /** The node's own head read from its item as plain CBOR, apart from both decoders. */
  private def headOf(n: Node): Option[Head] =
    n.value match
      case Value.Arr(xs) =>
        val payload = xs.lift(1).map(_.value)
        xs.headOption.map(_.value).flatMap {
          case Value.UInt(0) =>
            payload.collect { case Value.ByteString(b) => (BigInt(0), Some(b), None) }
          case Value.UInt(t) if t == 1 || t == 2 => Some((t, None, None))
          case Value.UInt(t) if t >= 3 && t <= 5 =>
            payload.collect {
              case Value.UInt(v) => (t, None, Some(v))
              case Value.NInt(v) => (t, None, Some(v))
            }
          case _ => None
        }
      case _ => None

  /** Whether two windows hold the same bytes: at once when they are the same window of one array
    * (the era's levels and the items of its root's bytes are), else by their contents.
    */
  private[era] def sameBytes(a: Bytes, b: Bytes): Boolean =
    (a.unsafeArray eq b.unsafeArray) && a.unsafeOffset == b.unsafeOffset && a.size == b.size ||
      a == b

  /** Whether two trees are the one object, else equal (each node's children are compared when the
    * walk reaches them, so the walk stays linear when they are the same objects).
    */
  private def sameTree(a: FlatNativeScript, b: FlatNativeScript): Boolean = (a eq b) || a == b

  /** Where the era's native script differs from the flat tree `flat` below its root, its bytes read
    * once: at each node, walked with a list of the nodes left (stack safe whatever the nesting),
    * the node's own head read from its item ([[headOf]]) is the era's and the flat tree's, the
    * era's children ([[NativeScriptRep.children]], what `getRequireAllOf` and its kind return) are
    * the flat node's children and the item's in count and order, each child's bytes its item's, and
    * the era node's tree holds its children's trees as its own children.
    */
  def childrenDifferences[N](era: N, flat: FlatNativeScript)(using
      s: ScriptNode[N]
  ): Vector[String] =
    @tailrec def go(
        left: List[(N, FlatNativeScript, Node)],
        found: Vector[String]
    ): Vector[String] =
      left match
        case Nil => found
        case (e, f, n) :: rest =>
          val cs = s.children(e)
          val fs = flatChildren(f)
          val items = childItems(n).getOrElse(Vector.empty)
          val own = flatChildren(s.script(e))
          val here = check("native script node, era", Some(head(s.script(e))), headOf(n)) ++
            check("native script node, flat", Some(head(f)), headOf(n)) ++
            Option.unless(sameBytes(s.raw(e), n.original))("native script bytes: not its item's") ++
            check(
              "native script children's count",
              (cs.size, fs.size, own.size),
              (items.size, items.size, items.size)
            ) ++
            Option.unless(own.lazyZip(cs).forall((o, c) => sameTree(o, s.script(c))))(
              "native script children: not the node's own"
            )
          go(
            cs.lazyZip(fs).lazyZip(items).map((c, g, i) => (c, g, i)).toList ++ rest,
            found ++ here
          )
    Cbor.decode(s.raw(era), Cbor.Limits.Unbounded).toOption match
      case Some(root) => go(List((era, flat, root)), Vector.empty)
      case None       => Vector("the native script's bytes are not read")
