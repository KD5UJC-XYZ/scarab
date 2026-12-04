// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  Certificate,
  NativeScript as FlatNativeScript,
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
    * flat update's: the same delegates, and each delegate's update as stored and as its values, the
    * flat side's read from its stored fields by the typed update's stored reader.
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
      Cbor.decode(term).toOption.map(_.value) match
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

  /** A native script's own node, without its children: its form and what it holds itself. */
  private def head(s: FlatNativeScript): (Int, Option[Bytes], Option[BigInt]) = s match
    case FlatNativeScript.Sig(h)                               => (s.ordinal, Some(h), None)
    case FlatNativeScript.NOfK(n, _)                           => (s.ordinal, None, Some(n))
    case FlatNativeScript.InvalidBefore(t)                     => (s.ordinal, None, Some(t))
    case FlatNativeScript.InvalidHereafter(t)                  => (s.ordinal, None, Some(t))
    case FlatNativeScript.AllOf(_) | FlatNativeScript.AnyOf(_) => (s.ordinal, None, None)

  /** Where the era's native script differs from the flat tree `flat` below its root, each read
    * once: at each node, walked with a list of the nodes left (stack safe whatever the nesting),
    * the era's node holds the flat node's form and values, and its children
    * ([[NativeScriptRep.children]], what `getRequireAllOf` and its kind return) are the flat node's
    * children and the items of the script's bytes, read as plain CBOR, in count and order, each
    * child's bytes its item's.
    */
  def childrenDifferences[F <: NativeForm](
      era: NativeScriptRep[F],
      flat: FlatNativeScript
  ): Vector[String] =
    @tailrec def go(
        left: List[(NativeScriptRep[F], FlatNativeScript, Node)],
        found: Vector[String]
    ): Vector[String] =
      left match
        case Nil => found
        case (e, f, n) :: rest =>
          val fs = flatChildren(f)
          val items = childItems(n).getOrElse(Vector.empty)
          val here = check("native script node", head(e.script), head(f)) ++
            check("native script bytes", e.raw, n.original) ++
            check(
              "native script children's count",
              (e.children.size, fs.size),
              (items.size, items.size)
            )
          go(
            e.children.lazyZip(fs).lazyZip(items).map((c, g, i) => (c, g, i)).toList ++ rest,
            found ++ here
          )
    Cbor.decode(era.raw).toOption match
      case Some(root) => go(List((era, flat, root)), Vector.empty)
      case None       => Vector("the native script's bytes are not read")
