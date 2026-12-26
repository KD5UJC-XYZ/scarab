// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, CborOrder, Node, Unique, Value}
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** A block as fetched over node-to-node BlockFetch (`[tag, block]`). Every component keeps its
  * original encoding: hashes and ledger rules are computed over these bytes, never over a
  * re-encoding.
  */
sealed trait Block:
  def era: Era
  def header: Header

object Block:
  /** Shelley..Conway block: header, transactions and the body commitment recomputed from the
    * original bytes. `bodySize` /`bodyHash` are what the header's `block_body_size`
    * /`block_body_hash` must equal.
    *
    * @param segments
    *   the parts of the body after the header (the bodies, the witness sets, the auxiliary data
    *   and, from Alonzo, the invalid transactions), each as the bytes it was read from: the
    *   reference keeps them and writes them again (`AlonzoBlockBodyInternal`,
    *   `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:181-186, 222-258`,
    *   cardano-ledger f649f975). Empty for a block not read from bytes.
    */
  final case class Shelley(
      era: Era,
      header: Header.Shelley,
      transactions: Vector[Transaction],
      bodySize: Long,
      bodyHash: Bytes,
      segments: Vector[Bytes] = Vector.empty,
      unread: Vector[LeiosBlock.Unread] = Vector.empty,
      outsideEra: Vector[LeiosBlock.OutsideEra] = Vector.empty
  ) extends Block:
    /** The first transaction, in the order of the items, that Dijkstra's types do not hold: the
      * failure retained by release Dijkstra decoding when deferred past CBOR decode checks.
      */
    def firstUnheld: Option[xyz.kd5ujc.scarab.ledger.era.EraTxError] =
      (unread.map(u => u.index -> u.cause.error) ++
        outsideEra.map(o => o.index -> xyz.kd5ujc.scarab.ledger.era.EraTxError.NotInEra(o.field)))
        .minByOption(_._1)
        .map(_._2)

    /** `before` with the bytes of every transaction of the body added, valid or not: the ledger
      * state's `shelleyCumulativeTxBytes` after the block (`applyHelper`, ouroboros-consensus
      * 2416493b `Shelley/Ledger/Ledger.hs:749-756`), each transaction's `sizeTxF`
      * ([[Transaction.size]]) widened to `Word64` and summed modulo 2^64, as `Word64` 's `sum` and
      * `+` are. A block's bytes are bounded by [[MaxInputBytes]], so neither the widening nor the
      * sum of one block can wrap; the running total is the reference's `Word64` all the same.
      */
    def addTxBytes(before: Word64): Word64 =
      transactions.foldLeft(before)((total, t) =>
        Word64.wrappingAdd(total, Word64.fromUnsigned(t.size))
      )

  /** A Dijkstra block, tag 8: the Leios header and the body `[transactions, leios_cert / nil,
    * peras_cert / nil]` of the build the Leios testnet runs ([[LeiosBlock]]), each transaction read
    * whole in one pass into Dijkstra's types ([[era.dijkstra.DijkstraTx.inBlock]]). The header is
    * its [[LeiosHeader.dijkstraView]]. No ledger rule of Dijkstra consumes it yet (#54).
    */
  final case class Dijkstra(block: LeiosBlock) extends Block:
    def era: Era = Era.Dijkstra
    def header: Header.Shelley = block.header.dijkstraView
    def bodySize: Long = block.bodySize
    def bodyHash: Bytes = block.bodyHash

  /** Byron main or epoch-boundary block: the header is decoded, the body stays raw (the ledger
    * decodes it, see `ByronBody`). `size` is the block's encoded size.
    */
  final case class Byron(header: Header.Byron, body: Bytes, extra: Bytes, size: Int) extends Block:
    def era: Era = Era.Byron

  /** One transaction: original body/witness/auxiliary-data bytes and phase-2 validity flag. */
  final case class Transaction(
      body: Bytes,
      witnesses: Bytes,
      auxiliaryData: Option[Bytes],
      isValid: Boolean
  ):
    lazy val id: Bytes = Blake2b.hash256.hash(body)

    /** `sizeTxF` (cardano-ledger 9df9f98c: Shelley to Mary
      * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:154-176`, Alonzo to Conway
      * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:377-384,485-496`): the length of
      * `toCBORForSizeComputation`, the list `[body, witnesses, auxiliary data or null]` whose parts
      * keep the bytes they were read from. The `is_valid` flag is not counted.
      */
    lazy val size: Long = 1L + body.size + witnesses.size + auxiliaryData.fold(1L)(_.size.toLong)

  /** The most bytes a block takes: BlockFetch's 2500000 bytes a message (`largeByteLimit`,
    * `Ouroboros/Network/Protocol/BlockFetch/Codec.hs:42-45`, ouroboros-network c45735a5).
    */
  val MaxInputBytes: Int = 2500000

  /** A block is read with no budget of items, string bytes or nesting, as the reference reads it:
    * BlockFetch's codec bounds its bytes ([[MaxInputBytes]]), and the rules its body (`maxBBSize`)
    * and transactions (`maxTxSize`) after decoding (#749).
    */
  private val limits = Cbor.Limits.Unbounded

  /** Decode a block; `byronEpochSlots` (10k of the Byron genesis) only matters for Byron blocks. */
  def decode(raw: Bytes, byronEpochSlots: BigInt): Either[ChainError, Block] =
    decodeWith(raw, Some(byronEpochSlots), DecoderVersion.of, DetachedRecords.Shapes.block, None)

  /** [[decode]] for `build`. */
  def decode(
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  ): Either[ChainError, Block] =
    decodeWith(
      raw,
      Some(byronEpochSlots),
      DecoderVersion.of,
      DetachedRecords.Shapes.blockAt(DecoderVersion.of, build),
      Some(build)
    )

  /** [[decode]] with the block read at the decoder version `version` names for its era, as given.
    */
  def decode(
      raw: Bytes,
      byronEpochSlots: BigInt,
      version: Era => DecoderVersion
  ): Either[ChainError, Block] =
    decodeWith(raw, Some(byronEpochSlots), version, DetachedRecords.Shapes.blockAt(version), None)

  /** [[decode]] with explicit `version` and `build`. */
  def decode(
      raw: Bytes,
      byronEpochSlots: BigInt,
      version: Era => DecoderVersion,
      build: ReferenceBuild
  ): Either[ChainError, Block] =
    decodeWith(
      raw,
      Some(byronEpochSlots),
      version,
      DetachedRecords.Shapes.blockAt(version, build),
      Some(build)
    )

  /** Decode a block of a Shelley-based era; a Byron block is an error. */
  def decodeShelley(raw: Bytes): Either[ChainError, Block] =
    decodeWith(raw, None, DecoderVersion.of, DetachedRecords.Shapes.block, None)

  /** [[decodeShelley]] for `build`. */
  def decodeShelley(raw: Bytes, build: ReferenceBuild): Either[ChainError, Block] =
    decodeWith(
      raw,
      None,
      DecoderVersion.of,
      DetachedRecords.Shapes.blockAt(DecoderVersion.of, build),
      Some(build)
    )

  /** [[decodeShelley]] with the block read at the decoder version `version` names for its era, as
    * given.
    */
  def decodeShelley(raw: Bytes, version: Era => DecoderVersion): Either[ChainError, Block] =
    decodeWith(raw, None, version, DetachedRecords.Shapes.blockAt(version), None)

  /** [[decodeShelley]] with explicit `version` and `build`. */
  def decodeShelley(
      raw: Bytes,
      version: Era => DecoderVersion,
      build: ReferenceBuild
  ): Either[ChainError, Block] =
    decodeWith(raw, None, version, DetachedRecords.Shapes.blockAt(version, build), Some(build))

  /** The header of a block, read as [[decode]] reads it: the whole block parsed as CBOR, the
    * envelope, then the header of the era its tag names; the body's contents (transactions,
    * auxiliary data, its hash) are not decoded. A block whose CBOR, envelope or header [[decode]]
    * refuses is refused with the same error, as the two share that code; a well-formed block whose
    * body's contents do not decode still gives its header. The node's ChainSync server sends a
    * block's header from it: the reference reads a stored block's header bytes alone, located by
    * the offsets its secondary index keeps (`readHeader`, `Storage/ImmutableDB/Impl/Iterator.hs`
    * 694-704, ouroboros-consensus 82ecba32), which Scarab's index does not keep.
    */
  def decodeHeader(raw: Bytes, byronEpochSlots: BigInt): Either[ChainError, Header] =
    decodeWith(raw, DetachedRecords.Shapes.block)(
      readHeader(_, Some(byronEpochSlots), DecoderVersion.of, None)
    )

  /** [[decodeHeader]] for `build`. */
  def decodeHeader(
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  ): Either[ChainError, Header] =
    decodeWith(raw, DetachedRecords.Shapes.blockAt(DecoderVersion.of, build))(
      readHeader(_, Some(byronEpochSlots), DecoderVersion.of, Some(build))
    )

  /** What a block commits to, read without its body's contents. */
  private[ledger] enum Commitment:
    /** A Byron block's header alone: its proof is over the decoded payloads. */
    case Byron(header: Header.Byron)

    /** The header, and the digest of the body as received that `block_body_hash` names. */
    case Shelley(header: Header.Shelley, bodyHash: Bytes)

  /** [[decode]] (without `byronEpochSlots`, [[decodeShelley]]) with the block's [[Commitment]] put
    * to `commits` before the body's contents are read: a block it refuses costs the parse of its
    * CBOR, its header and its digest, and none of its transactions is decoded.
    */
  private[ledger] def decodeCommitted[E](
      raw: Bytes,
      byronEpochSlots: Option[BigInt],
      build: Option[ReferenceBuild]
  )(refused: ChainError => E)(commits: Commitment => Either[E, Unit]): Either[E, Block] =
    val shape = build.fold(DetachedRecords.Shapes.block)(
      DetachedRecords.Shapes.blockAt(DecoderVersion.of, _)
    )
    DetachedRecords.read(raw, limits, shape)(e => refused(fail(LedgerDecodeError.Syntax(e))))(
      root =>
        for
          commitment <- commitment(root, byronEpochSlots, DecoderVersion.of, build).leftMap(refused)
          _ <- commits(commitment)
          block <- read(root, byronEpochSlots, DecoderVersion.of, build).leftMap(refused)
        yield block
    )

  /** A block whose transactions hold a `RecD` record written as an empty indefinite list is read as
    * the reference reads it, its parts spanning the fields after the list ([[DetachedRecords]]).
    */
  private def decodeWith(
      raw: Bytes,
      byronEpochSlots: Option[BigInt],
      version: Era => DecoderVersion,
      shape: DetachedRecords.Shape,
      explicitBuild: Option[ReferenceBuild]
  ): Either[ChainError, Block] =
    decodeWith(raw, shape)(read(_, byronEpochSlots, version, explicitBuild))

  private def decodeWith[A](raw: Bytes, shape: DetachedRecords.Shape)(
      reader: Node => Either[ChainError, A]
  ): Either[ChainError, A] =
    DetachedRecords.read(raw, limits, shape)(e => fail(LedgerDecodeError.Syntax(e)))(reader)

  /** What a block's envelope holds, by its tag: the block of that era, not read yet. */
  private enum Enveloped:
    case Byron(boundary: Boolean, block: Node, epochSlots: BigInt)
    case Shelley(era: Era, block: Node)

    /** A Dijkstra block, which [[LeiosBlock]] reads from its envelope again. */
    case Dijkstra

  /** The envelope `[tag, block]`, read before the block of any era: `enforceSize "CardanoBlock" 2`
    * (ouroboros-consensus 82ecba329 `Ouroboros/Consensus/Cardano/Node.hs:184`), then the era its
    * tag names. A Byron block needs `byronEpochSlots`.
    */
  private def envelope(
      root: Node,
      byronEpochSlots: Option[BigInt],
      explicitBuild: Option[ReferenceBuild]
  ): Either[ChainError, Enveloped] =
    for
      outer <- enforceSize(root, 2)
      tag <- outer(0).value match
        case Value.UInt(t) => Right(t)
        case _ =>
          Left(
            fail(
              LedgerDecodeError.Expected(
                DecodeField.BlockEra,
                LedgerDecodeError.Shape.Unsigned,
                outer(0).value
              )
            )
          )
      era <- Era
        .fromBlockTag(tag)
        .toRight(fail(LedgerDecodeError.UnknownTag(DecodeField.BlockEra, tag)))
      inside <- era match
        case Era.Byron =>
          byronEpochSlots
            .toRight(fail(LedgerDecodeError.ByronBlockUnexpected))
            .map(Enveloped.Byron(tag == 0, outer(1), _))
        // `[header, [txs, leios_cert / nil, peras_cert / nil]]` in the Leios build, or
        // `[header, DijkstraBlockBody]` in release 11.1 / 11.2
        case Era.Dijkstra =>
          explicitBuild match
            case None | Some(ReferenceBuild.Leios | ReferenceBuild.Release12_0) =>
              Right(Enveloped.Dijkstra)
            case Some(ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2) =>
              Right(Enveloped.Shelley(Era.Dijkstra, outer(1)))
        case _ => Right(Enveloped.Shelley(era, outer(1)))
    yield inside

  private def read(
      root: Node,
      byronEpochSlots: Option[BigInt],
      at: Era => DecoderVersion,
      explicitBuild: Option[ReferenceBuild]
  ): Either[ChainError, Block] =
    envelope(root, byronEpochSlots, explicitBuild).flatMap {
      case Enveloped.Byron(boundary, n, epochSlots) =>
        byron(boundary, n, epochSlots).map((header, parts) =>
          Byron(header, parts(1).original, parts(2).original, n.original.size)
        )
      case Enveloped.Shelley(Era.Dijkstra, n) =>
        val build = explicitBuild.getOrElse(Header.defaultBuildFor(Era.Dijkstra))
        dijkstraRelease(at(Era.Dijkstra), n, build)
      case Enveloped.Shelley(era, n) =>
        val build = explicitBuild.getOrElse(Header.defaultBuildFor(era))
        for
          (header, parts) <- shelley(era, at(era), n, build)
          body <- segregated(parts, era, at(era))
        yield Shelley(era, header, body.transactions, body.size, body.hash, body.segments)
      case Enveloped.Dijkstra =>
        LeiosBlock
          .read(root, explicitBuild.getOrElse(Header.defaultBuildFor(Era.Dijkstra)))
          .map(Dijkstra(_))
    }

  /** [[read]] up to the header, and the digest of the body after it, whose contents are not read.
    */
  private def commitment(
      root: Node,
      byronEpochSlots: Option[BigInt],
      at: Era => DecoderVersion,
      explicitBuild: Option[ReferenceBuild]
  ): Either[ChainError, Commitment] =
    envelope(root, byronEpochSlots, explicitBuild).flatMap {
      case Enveloped.Byron(boundary, n, epochSlots) =>
        byron(boundary, n, epochSlots).map((header, _) => Commitment.Byron(header))
      case Enveloped.Shelley(Era.Dijkstra, n) =>
        val build = explicitBuild.getOrElse(Header.defaultBuildFor(Era.Dijkstra))
        for
          parts <- array(n, 2)
          header <- Header.fromRaw(Era.Dijkstra, parts(0).original, at(Era.Dijkstra), build)
        yield Commitment.Shelley(header, Blake2b.hash256.hash(parts(1).original))
      case Enveloped.Shelley(era, n) =>
        val build = explicitBuild.getOrElse(Header.defaultBuildFor(era))
        shelley(era, at(era), n, build).map((header, parts) =>
          Commitment.Shelley(header, segregatedHash(parts.drop(1).map(_.original)))
        )
      case Enveloped.Dijkstra =>
        LeiosBlock
          .commitment(root)
          .map((header, bodyHash) => Commitment.Shelley(header.dijkstraView, bodyHash))
    }

  /** [[read]] up to the header: the same envelope and the same header, and nothing after it. */
  private def readHeader(
      root: Node,
      byronEpochSlots: Option[BigInt],
      at: Era => DecoderVersion,
      explicitBuild: Option[ReferenceBuild]
  ): Either[ChainError, Header] =
    envelope(root, byronEpochSlots, explicitBuild).flatMap {
      case Enveloped.Byron(boundary, n, epochSlots) => byron(boundary, n, epochSlots).map(_._1)
      case Enveloped.Shelley(Era.Dijkstra, n) =>
        val build = explicitBuild.getOrElse(Header.defaultBuildFor(Era.Dijkstra))
        array(n, 2).flatMap(parts =>
          Header.fromRaw(Era.Dijkstra, parts(0).original, at(Era.Dijkstra), build)
        )
      case Enveloped.Shelley(era, n) =>
        val build = explicitBuild.getOrElse(Header.defaultBuildFor(era))
        shelley(era, at(era), n, build).map(_._1)
      case Enveloped.Dijkstra => LeiosBlock.header(root).map(_.dijkstraView)
    }

  /** A Dijkstra block under release 11.1 (`f649f975`: `[header, [invalid_txs / nil, txs, leios_cert
    * / nil, peras_cert / nil]]`) or release 11.2 (`29a7d656`: `[header, [txs, leios_cert / nil,
    * peras_cert / nil]]`). `bodyHash` is Blake2b-256 of the memoized body node
    * (`Dijkstra/BlockBody/Internal.hs:119-123`).
    */
  private def dijkstraRelease(
      version: DecoderVersion,
      n: Node,
      build: ReferenceBuild
  ): Either[ChainError, Block] =
    dijkstraReleaseWith(
      version,
      n,
      build,
      build match
        case ReferenceBuild.Release11_1 => era.dijkstra.DijkstraTx.inRelease11_1Block
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          era.dijkstra.DijkstraTx.inBlockFor(build)
    )

  private[ledger] def dijkstraReleaseWith(
      version: DecoderVersion,
      n: Node,
      build: ReferenceBuild,
      reader: Node => Either[era.EraTxError, era.dijkstra.DijkstraTx[era.TxLevel.Top]]
  ): Either[ChainError, Block] =
    enum DecodedTx:
      case Parsed(tx: (Bytes, Bytes, Option[Bytes], Boolean))
      case DeferredOutside(
          tx: (Bytes, Bytes, Option[Bytes], Boolean),
          outside: LeiosBlock.OutsideEra
      )
      case DeferredUnread(
          tx: (Bytes, Bytes, Option[Bytes], Boolean),
          unread: LeiosBlock.Unread
      )
    def deferredParts(
        txNode: Node,
        release11_1: Boolean
    ): Either[ChainError, (Bytes, Bytes, Option[Bytes], Boolean)] =
      val expectedLen = if release11_1 then 3 else 4
      CborRead.arrayN(txNode, expectedLen, DecodeField.Transaction).leftMap(fail).flatMap { xs =>
        val aux = xs(2).value match
          case Value.Null => None
          case _          => Some(xs(2).original)
        val valid =
          if release11_1 then Right(true)
          else CborRead.bool(xs(3), DecodeField.IsValid).leftMap(fail)
        valid.map(v => (xs(0).original, xs(1).original, aux, v))
      }
    def decodeTx(txNode: Node, index: Int, release11_1: Boolean): Either[ChainError, DecodedTx] =
      reader(txNode) match
        case Right(t: era.dijkstra.DijkstraTx.TopTx) =>
          Right(
            DecodedTx.Parsed(
              (
                t.body.raw,
                t.wits.raw,
                t.auxData.map(_.raw),
                t.isValid == era.IsPhase2Valid.Phase2Valid
              )
            )
          )
        case Left(err) =>
          LeiosBlock
            .classifyTxError(index, err, e => ChainError.Decode(DecodeField.Transaction, e))
            .flatMap {
              case Left(outside) =>
                deferredParts(txNode, release11_1).map(DecodedTx.DeferredOutside(_, outside))
              case Right(unread) =>
                deferredParts(txNode, release11_1).map(DecodedTx.DeferredUnread(_, unread))
            }
    def nullable[A](node: Node)(f: Node => Either[ChainError, A]): Either[ChainError, Option[A]] =
      node.value match
        case Value.Null => Right(None)
        case _          => f(node).map(Some(_))
    def invalidSet(node: Node): Either[ChainError, Vector[Int]] =
      node.value match
        case Value.Null => Right(Vector.empty)
        case _ =>
          val inner = node.value match
            case Value.Tag(258, wrapped) => wrapped
            case _                       => node
          for
            items <- list(inner)
            _ <- Either.cond(
              items.nonEmpty,
              (),
              fail(LedgerDecodeError.ArrayLength(DecodeField.Block, 1, 0))
            )
            indices <- items.traverse { item =>
              item.value match
                case Value.UInt(i) if i >= 0 && i <= 65535 => Right(i.toInt)
                case _ =>
                  Left(
                    fail(
                      LedgerDecodeError.Expected(
                        DecodeField.Block,
                        LedgerDecodeError.Shape.Unsigned,
                        item.value
                      )
                    )
                  )
            }
            _ <- indices.foldLeftM(Set.empty[Int]) { (acc, idx) =>
              Either.cond(
                !acc.contains(idx),
                acc + idx,
                fail(LedgerDecodeError.DuplicateKey(DecodeField.Block))
              )
            }
          yield indices
    for
      parts <- array(n, 2)
      header <- Header.fromRaw(Era.Dijkstra, parts(0).original, version, build)
      bodyNode = parts(1)
      (transactions, unread, outsideEra) <- build match
        case ReferenceBuild.Release11_1 =>
          for
            xs <- list(bodyNode)
            invalid <- xs
              .lift(0)
              .toRight(fail(LedgerDecodeError.ArrayLength(DecodeField.Block, 4, xs.size)))
              .flatMap(invalidSet)
            txNodes <- xs
              .lift(1)
              .toRight(fail(LedgerDecodeError.ArrayLength(DecodeField.Block, 4, xs.size)))
              .flatMap(list)
            decodedTxs <- txNodes.zipWithIndex.traverse((txNode, idx) =>
              decodeTx(txNode, idx, release11_1 = true)
            )
            _ <- xs
              .lift(2)
              .toRight(fail(LedgerDecodeError.ArrayLength(DecodeField.Block, 4, xs.size)))
              .flatMap(nullable(_)(LeiosBlock.certificate(_, build)))
            _ <- xs
              .lift(3)
              .toRight(fail(LedgerDecodeError.ArrayLength(DecodeField.Block, 4, xs.size)))
              .flatMap(
                nullable(_)(c =>
                  CborRead
                    .bytes(c, DecodeField.PerasCertificate)(using
                      ByteStrings.forBuild(version, build)
                    )
                    .leftMap(fail)
                )
              )
            // `f649f975` `Dijkstra/BlockBody/Internal.hs:225-229`: `forM_ (IntSet.toList invalidTxs)`
            // checks out-of-range indices in ascending order after duplicate detection, before excess
            // element rejection (`048b78d2` `Decoder.hs:700-708`).
            _ <- invalid.sorted.traverse_(idx =>
              Either.cond(
                idx < decodedTxs.size,
                (),
                fail(LedgerDecodeError.TransactionIndex(Value.UInt(idx), decodedTxs.size))
              )
            )
            _ <- Either.cond(
              xs.sizeIs == 4,
              (),
              fail(LedgerDecodeError.ArrayLength(DecodeField.Block, 4, xs.size))
            )
            invalidLookup = invalid.toSet
            txs = decodedTxs.zipWithIndex.map { case (d, idx) =>
              val (b, w, a, _) = d match
                case DecodedTx.Parsed(p)             => p
                case DecodedTx.DeferredOutside(p, _) => p
                case DecodedTx.DeferredUnread(p, _)  => p
              Transaction(b, w, a, !invalidLookup.contains(idx))
            }
            unreads = decodedTxs.collect { case DecodedTx.DeferredUnread(_, u) => u }
            outsides = decodedTxs.collect { case DecodedTx.DeferredOutside(_, o) => o }
          yield (txs, unreads, outsides)
        case ReferenceBuild.Release11_2 =>
          for
            xs <- array(bodyNode, 3)
            txNodes <- list(xs(0))
            decodedTxs <- txNodes.zipWithIndex.traverse((txNode, idx) =>
              decodeTx(txNode, idx, release11_1 = false)
            )
            _ <- nullable(xs(1))(LeiosBlock.certificate(_, build))
            _ <- nullable(xs(2))(c =>
              CborRead
                .bytes(c, DecodeField.PerasCertificate)(using ByteStrings.forBuild(version, build))
                .leftMap(fail)
            )
            txs = decodedTxs.map {
              case DecodedTx.Parsed((b, w, a, v))             => Transaction(b, w, a, v)
              case DecodedTx.DeferredOutside((b, w, a, v), _) => Transaction(b, w, a, v)
              case DecodedTx.DeferredUnread((b, w, a, v), _)  => Transaction(b, w, a, v)
            }
            unreads = decodedTxs.collect { case DecodedTx.DeferredUnread(_, u) => u }
            outsides = decodedTxs.collect { case DecodedTx.DeferredOutside(_, o) => o }
          yield (txs, unreads, outsides)
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          Left(fail(LedgerDecodeError.UnknownTag(DecodeField.BlockEra, Era.Dijkstra.blockTag)))
      bodyBytes = bodyNode.original
    yield Shelley(
      Era.Dijkstra,
      header,
      transactions,
      bodyBytes.size.toLong,
      Blake2b.hash256.hash(bodyBytes),
      Vector.empty,
      unread,
      outsideEra
    )

  /** A Byron block's header, with its size hint, and its three parts. */
  private def byron(
      boundary: Boolean,
      n: Node,
      epochSlots: BigInt
  ): Either[ChainError, (Header.Byron, Vector[Node])] =
    for
      // `enforceSize "Block" 3` and `enforceSize "BoundaryBlock" 3` (cardano-ledger f649f975
      // `eras/byron/ledger/impl/src/Cardano/Chain/Block/Block.hs:329,486`)
      parts <- enforceSize(n, 3)
      header <- Header.byronFromRaw(parts(0).original, boundary, epochSlots)
      hint <- Header.byronSizeHint(BigInt(n.original.size) + 9)
    // GetHeader ByronBlock includes the CBOR-in-CBOR and EBB tag overhead (7 + 2),
    // consensus 82ecba329 Byron/Ledger/Block.hs:154–175.
    yield (header.withSizeHint(hint), parts)

  /** A Shelley-based block's header and its parts. */
  private def shelley(
      era: Era,
      version: DecoderVersion,
      n: Node,
      build: ReferenceBuild
  ): Either[ChainError, (Header.Shelley, Vector[Node])] =
    for
      // `decodeRecordNamed "Block"` (`libs/cardano-ledger-core/src/Cardano/Ledger/Block.hs:106`,
      // cardano-ledger f649f975): a definite list or an indefinite one, unlike the envelope
      parts <- array(n, if era.hasInvalidTransactions then 5 else 4)
      header <- Header.fromRaw(era, parts(0).original, version, build)
    yield (header, parts)

  /** The transactions of a block body in the segregated layout of Shelley to Conway (`[header,
    * bodies, witnesses, auxiliary data, invalid]`, the header first and so ignored here) with the
    * size and the digest the header's `block_body_size` and `block_body_hash` commit to.
    */
  private[ledger] final case class SegregatedBody(
      transactions: Vector[Transaction],
      size: Long,
      hash: Bytes,
      segments: Vector[Bytes]
  )

  /** The digest of a segregated body: the hash of its segments' hashes, over their bytes as
    * received.
    */
  private def segregatedHash(segments: Vector[Bytes]): Bytes =
    Blake2b.hash256.hash(Bytes(segments.flatMap(s => Blake2b.hash256.hash(s).value)))

  private[ledger] def segregated(
      parts: Vector[Node],
      era: Era,
      version: DecoderVersion
  ): Either[ChainError, SegregatedBody] =
    for
      bodies <- list(parts(1))
      witnesses <- list(parts(2))
      _ <- Either.cond(
        bodies.sizeIs == witnesses.size,
        (),
        fail(LedgerDecodeError.BodyWitnessCount(bodies.size, witnesses.size))
      )
      aux <- parts(3).value match
        case Value.Map(entries) =>
          for
            _ <- auxiliaryEntries(entries, era, version)
            kvs <- entries.traverse { case (k, v) => index(k, bodies.size).map(_ -> v.original) }
          yield kvs.toMap
        case _ =>
          Left(
            fail(
              LedgerDecodeError.Expected(
                DecodeField.AuxiliaryData,
                LedgerDecodeError.Shape.Map,
                parts(3).value
              )
            )
          )
      invalid <-
        if era.hasInvalidTransactions then
          list(parts(4)).flatMap(_.traverse(index(_, bodies.size))).flatMap(increasing)
        else Right(Set.empty[Int])
      components = parts.drop(1).map(_.original)
    yield SegregatedBody(
      bodies.indices.toVector.map(i =>
        Transaction(bodies(i).original, witnesses(i).original, aux.get(i), !invalid.contains(i))
      ),
      components.map(_.size.toLong).sum,
      segregatedHash(components),
      components
    )

  /** A block of a Shelley-based era read up to its body's segments, none of them read: the era its
    * envelope names, its header, the decoder version of the era, the items of the block's list and
    * whether the list is indefinite. Each segment ([[bodies]], [[witnesses]], [[auxiliary]]) is
    * given if the list holds it, and otherwise refused where the reference's decoder reads it: at
    * the token after the list's last item, the end of the input after a definite list, which is the
    * last item of the block's envelope, and the break of an indefinite one. The list's length
    * ([[length]]) is checked apart, after the reader of the segments has read them, as
    * `decodeRecordNamed "Block"` checks it after the header's and the body's decoders
    * (`Block.hs:99-111`, `Decoding/Decoder.hs:691-709`, cardano-ledger f649f975). Made only by
    * [[decodeSegments]], for a reader that reads the segments itself, in the reference's order
    * (`era.ShelleyEraBlock`).
    */
  private[ledger] final class Segments private[Block] (
      val era: Era,
      val header: Header.Shelley,
      val version: DecoderVersion,
      items: Vector[Node],
      indefinite: Boolean
  ):
    /** The segment of the transactions' bodies, a list. */
    def bodies: Either[ChainError, Node] =
      item(1, DecodeField.Block, LedgerDecodeError.Shape.Array)

    /** The segment of the transactions' witness sets, a list. */
    def witnesses: Either[ChainError, Node] =
      item(2, DecodeField.Block, LedgerDecodeError.Shape.Array)

    /** The segment of the auxiliary data, a map. */
    def auxiliary: Either[ChainError, Node] =
      item(3, DecodeField.AuxiliaryData, LedgerDecodeError.Shape.Map)

    /** The block's list of four items, its header and three segments, the reference's record of
      * `1 + numSegComponents` items (`Block.hs:106-111`, cardano-ledger f649f975), once they are
      * read: a definite list of another length refused by `matchSize`, the declared length the one
      * asked for and the record's the one read (`Decoder.hs:700-708`, `:1407-1416`); an indefinite
      * list with an item after the record refused for that item, where the break is looked for
      * ("Excess terms in array").
      */
    def length: Either[ChainError, Unit] =
      Either.cond(
        items.sizeIs == 4,
        (),
        fail(
          if indefinite then LedgerDecodeError.IndefiniteLength(DecodeField.Block)
          else LedgerDecodeError.ArrayLength(DecodeField.Block, items.size, 4)
        )
      )

    // the item at `i`, or the refusal of the token after the list's last item by the reader of
    // the segment of `site` and `shape`: the end of the input, or the break, which the parser
    // gives as no value and the refusal names as the token it is (major type 7, 31)
    private def item(
        i: Int,
        site: DecodeField,
        shape: LedgerDecodeError.Shape
    ): Either[ChainError, Node] =
      items
        .lift(i)
        .toRight(
          fail(
            if indefinite then LedgerDecodeError.Expected(site, shape, Value.Simple(31))
            else LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)
          )
        )

    /** The block of these segments, read by [[segregated]] once its length is checked: its
      * transactions' parts, and the size and the hash of its body, of the bytes they were read
      * from.
      */
    private[Block] def block: Either[ChainError, Shelley] =
      length
        .flatMap(_ => segregated(items, era, version))
        .map(body => Shelley(era, header, body.transactions, body.size, body.hash, body.segments))

  /** A block of Shelley, Allegra or Mary read as [[decodeShelley]] reads it for `build`, up to its
    * header: the whole block parsed as CBOR and the envelope, with the same refusals; then the
    * block's list, of any length, and its header (the header refused where the list holds none, as
    * a segment is, [[Segments]]), its body's segments not read and the list's length not checked. A
    * block of a later era is read up to its header as the block decoder reads it, and given by its
    * era (the `Left`), a Dijkstra block whole. The checks of [[segregated]] (the counts of bodies
    * and witness sets, the auxiliary data's indices) and of the list's length are left to the
    * reader of the segments.
    *
    * 12.0 reads a block of another era by its own decoders. The builds before it are not told apart
    * here: such a block is read by its era's default build ([[Header.defaultBuildFor]]), a Dijkstra
    * block by the Leios build's decoder, whichever of them `build` is.
    */
  private[ledger] def decodeSegments(
      raw: Bytes,
      build: ReferenceBuild
  ): Either[ChainError, Either[Era, Segments]] =
    val (shape, explicitBuild) = build match
      case ReferenceBuild.Release12_0 =>
        (DetachedRecords.Shapes.blockAt(DecoderVersion.of, build), Some(build))
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        (DetachedRecords.Shapes.block, None)
    def buildFor(era: Era): ReferenceBuild = explicitBuild.getOrElse(Header.defaultBuildFor(era))
    decodeWith(raw, shape)(root =>
      envelope(root, None, explicitBuild).flatMap {
        case Enveloped.Shelley(era, n) if !era.hasInvalidTransactions =>
          segmentsOf(era, n).map(Right(_))
        // a block of an era with invalid transactions, read up to its header as the block
        // decoder reads it
        case Enveloped.Shelley(era, n) =>
          shelley(era, DecoderVersion.of(era), n, buildFor(era)).map(_ => Left(era))
        case Enveloped.Dijkstra =>
          LeiosBlock.read(root, buildFor(Era.Dijkstra)).map(_ => Left(Era.Dijkstra))
        // no epoch slots are given, so the envelope refuses a Byron block before this
        case Enveloped.Byron(_, _, _) => Left(fail(LedgerDecodeError.ByronBlockUnexpected))
      }
    )

  /** The block encoded as `raw`, its CBOR parsed once and read by the era its envelope names: a
    * block of Shelley, Allegra or Mary up to its segments, as [[decodeSegments]] reads it (the
    * `Right`), for a reader that reads them in the reference's order; any other as
    * [[decodeShelley]] reads it, with the same refusals (the `Left`). The node reads a block's
    * bytes once whichever era's reader takes it (`Prepared.decode`, #85), as the reference's block
    * decoder reads the era's tag, then that era's block (`decodeDiskHfcBlock`,
    * `Ouroboros/Consensus/Cardano/Node.hs:174-196`, ouroboros-consensus 2416493b).
    */
  private[ledger] def decodeByEra(raw: Bytes): Either[ChainError, Either[Block, Segments]] =
    decodeByEraWith(raw, DetachedRecords.Shapes.block, None)

  /** [[decodeByEra]] for `build`. */
  private[ledger] def decodeByEra(
      raw: Bytes,
      build: ReferenceBuild
  ): Either[ChainError, Either[Block, Segments]] =
    decodeByEraWith(raw, DetachedRecords.Shapes.blockAt(DecoderVersion.of, build), Some(build))

  private def decodeByEraWith(
      raw: Bytes,
      shape: DetachedRecords.Shape,
      explicitBuild: Option[ReferenceBuild]
  ): Either[ChainError, Either[Block, Segments]] =
    decodeWith(raw, shape)(root =>
      envelope(root, None, explicitBuild).flatMap {
        case Enveloped.Shelley(era, n) if !era.hasInvalidTransactions && era != Era.Dijkstra =>
          segmentsOf(era, n).map(Right(_))
        case Enveloped.Shelley(_, _) | Enveloped.Dijkstra | Enveloped.Byron(_, _, _) =>
          read(root, None, DecoderVersion.of, explicitBuild).map(Left(_))
      }
    )

  /** The block's list `n` of a block of `era`, of any length, and its header, as [[Segments]] holds
    * them: the header refused where the list holds none, as a segment is.
    */
  private def segmentsOf(era: Era, n: Node): Either[ChainError, Segments] =
    val version = DecoderVersion.of(era)
    for
      items <- CborRead.array(n, DecodeField.Block).leftMap(fail)
      first <- items.headOption.toRight(
        fail(
          if n.isIndefinite then
            LedgerDecodeError.Expected(
              DecodeField.Header,
              LedgerDecodeError.Shape.Array,
              Value.Simple(31)
            )
          else LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)
        )
      )
      header <- Header.fromRaw(era, first.original, version)
    yield new Segments(era, header, version, items, n.isIndefinite)

  private[ledger] object Segments:
    /** What a reader of the segments reads them with, each refusal the block decoder's: a segment
      * that is an array ([[list]]), the auxiliary data a map ([[auxiliaryMap]]), a key of it of the
      * shape `decodeInt` reads ([[key]]), an index within the bodies ([[index]]), the counts of
      * bodies and witness sets equal ([[counts]]), a duplicate index ([[duplicate]]), and the block
      * once its segments are read and its length checked ([[block]]).
      */
    def list(n: Node): Either[ChainError, Vector[Node]] = Block.list(n)

    def auxiliaryMap(n: Node): Either[ChainError, Vector[(Node, Node)]] = n.value match
      case Value.Map(entries) => Right(entries)
      case _ =>
        Left(
          fail(
            LedgerDecodeError.Expected(
              DecodeField.AuxiliaryData,
              LedgerDecodeError.Shape.Map,
              n.value
            )
          )
        )

    /** The key `n` as `decodeInt` reads it (an integer item in the range of `Int64`), refused as
      * the key it is not, where the entry is read; the block decoder's own reading refuses it as an
      * index the bodies do not have, after the map ([[segregated]]).
      */
    def key(n: Node): Either[ChainError, BigInt] =
      integer(n).toRight(
        fail(
          LedgerDecodeError.Expected(
            DecodeField.AuxiliaryData,
            LedgerDecodeError.Shape.Integer,
            n.value
          )
        )
      )

    /** The index `key` of the key `n` within `bound` bodies. */
    def index(n: Node, key: BigInt, bound: Int): Either[ChainError, Int] =
      Either.cond(
        key >= 0 && key < bound,
        key.toInt,
        fail(LedgerDecodeError.TransactionIndex(n.value, bound))
      )

    def counts(bodies: Int, witnesses: Int): Either[ChainError, Unit] =
      Either.cond(
        bodies == witnesses,
        (),
        fail(LedgerDecodeError.BodyWitnessCount(bodies, witnesses))
      )

    val duplicate: ChainError = fail(LedgerDecodeError.DuplicateKey(DecodeField.AuxiliaryData))

    /** The block of `segments` once the reader of the segments has read them ([[Segments.block]]).
      */
    def block(segments: Segments): Either[ChainError, Shelley] = segments.block

  /** The entries of a block body's auxiliary data map, keyed by its transactions' indices, read by
    * `decodeIntMap` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:
    * 858-878`, cardano-ledger f649f975; `Shelley/BlockBody/Internal.hs:262-264`,
    * `Alonzo/BlockBody/Internal.hs:227-229` at that pin): each entry's key read by `decodeInt` and
    * its value as the era's auxiliary data (`decodeKeyValue`, `DecCBOR (Annotator (TxAuxData
    * era))`) in wire order, before the indices are checked against the bodies
    * (`auxDataSeqDecoder`). From decoder version 9 it is
    * `decodeMapLikeEnforceNoDuplicatesInternal`, which refuses a map that names an index twice;
    * every entry is then kept. Below 9 `IntMap.fromList` keeps the last entry of an index, after
    * every value is read; so does the sorted map here, in the order of the keys, as the reference's
    * `IntMap` is ordered, so that keys of one hash code cost no more than others.
    *
    * A kept entry is left to the era's transaction decoder, with the reader and at the version used
    * here ([[AuxiliaryScripts.read]]). So only the entries the map drops are read here: those whose
    * key has the shape `decodeInt` reads and a later entry repeats. A block whose dropped entry is
    * no auxiliary data of its era is refused, as the reference refuses it. Reading every entry here
    * would move the refusal of an entry an index names once ahead of the refusals of the bodies and
    * witness sets, which the era's block-body decoder reads before its auxiliary data. A key of
    * another shape decides nothing here; the index check refuses it, as before.
    *
    * The reference raises each refusal of auxiliary data while the entry is decoded, not when its
    * `Annotator` runs, which only assembles what was decoded and slices its bytes (`Mem`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:172-179`; `TimelockRaw`,
    * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245`; `guardPlutus` in
    * `decoderByKey` and `auxDataField`, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:
    * 263-300`, cardano-ledger f649f975), so a dropped entry is refused as a kept one is.
    */
  private def auxiliaryEntries(
      entries: Vector[(Node, Node)],
      era: Era,
      version: DecoderVersion
  ): Either[ChainError, Unit] =
    if version.atLeast(9) then
      Either.cond(
        !Unique.repeats(entries.map(_._1.value))(using CborOrder.values),
        (),
        fail(LedgerDecodeError.DuplicateKey(DecodeField.AuxiliaryData))
      )
    else
      val keyed = entries.map((key, value) => integer(key) -> value).zipWithIndex
      val last = SortedMap.from(keyed.collect { case ((Some(key), _), at) => key -> at })
      given ByteStrings = ByteStrings.of(version)
      keyed.traverse_ {
        case ((Some(key), value), at) if !last.get(key).contains(at) =>
          AuxiliaryScripts.read(value.original, era, version.value).leftMap(fail).void
        case _ => Right(())
      }

  /** The shape cborg's `decodeInt` reads on a 64-bit machine: an integer item, not a bignum, in the
    * range of `Int64`.
    */
  private def integer(n: Node): Option[BigInt] = n.value match
    case Value.UInt(i) if i.isValidLong => Some(i)
    case Value.NInt(i) if i.isValidLong => Some(i)
    case _                              => None

  /** The invalid transactions of a block body, Alonzo to Conway: indices in range
    * ([[LedgerDecodeError.TransactionIndex]], the reference's `fail` at
    * `Alonzo/BlockBody/Internal.hs:240-245`, cardano-ledger f649f975), each greater than the one
    * before it. `alignedValidFlags` (`:278-286`) takes `Seq.replicate (index - previous - 1)` for
    * each, which throws for a repeated or a decreasing index
    * ([[LedgerDecodeError.InvalidTransactionOrder]]).
    */
  private def increasing(indices: Vector[Int]): Either[ChainError, Set[Int]] =
    indices
      .zip(indices.drop(1))
      .collectFirst {
        case (previous, index) if index <= previous =>
          fail(LedgerDecodeError.InvalidTransactionOrder(previous, index))
      }
      .toLeft(indices.toSet)

  private def fail(reason: LedgerDecodeError): ChainError =
    ChainError.Decode(DecodeField.Block, reason)
  private def array(n: Node, size: Int): Either[ChainError, Vector[Node]] =
    CborRead.arrayN(n, size, DecodeField.Block).leftMap(fail)
  private def enforceSize(n: Node, size: Int): Either[ChainError, Vector[Node]] =
    CborRead.enforceSize(n, size, DecodeField.Block).leftMap(fail)
  private def list(n: Node): Either[ChainError, Vector[Node]] = n.value match
    case Value.Arr(xs) => Right(xs)
    case _ =>
      Left(
        fail(LedgerDecodeError.Expected(DecodeField.Block, LedgerDecodeError.Shape.Array, n.value))
      )
  private def index(n: Node, bound: Int): Either[ChainError, Int] = n.value match
    case Value.UInt(i) if i < bound => Right(i.toInt)
    case _ => Left(fail(LedgerDecodeError.TransactionIndex(n.value, bound)))
