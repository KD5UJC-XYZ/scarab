// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.Eval
import cats.data.EitherT
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, TreeFold, Value}
import xyz.kd5ujc.scarab.node.PrefixTokens

/** The 11.1 submission reader's fallback for a chunked metadata byte string. Its outer loop reads
  * each chunk with decCBOR (cardano-ledger f649f975, Metadata.hs:224-231), which at version 12
  * accepts either a definite byte array or a sequence of definite chunks (048b78d2,
  * Decoding/Decoder.hs:1429-1447). All other fields use the ordinary CBOR reader. Every rebuilt
  * node retains its original span, including a top body containing a subtransaction's metadata.
  */
private[mempool] object DijkstraMetadata11:
  private enum Site:
    case Top, Body, Subs, Sub, Aux, AuxMap, Labels, Datum, Plain

  def prefix(raw: Bytes, limits: Cbor.Limits): Either[Cbor.Error, Node] =
    type Read[A] = EitherT[Eval, Cbor.Error, A]
    def done[A](a: A): Read[A] = EitherT.rightT(a)
    def read[A](e: Either[Cbor.Error, A]): Read[A] = EitherT.fromEither(e)
    def defer[A](f: => Read[A]): Read[A] = EitherT(Eval.defer(f.value))
    val heads = new PrefixTokens(raw, Cbor.Error.UnexpectedEnd)
    def plain(at: Int): Read[Node] = read(Cbor.decodePrefix(raw.drop(at), limits))
    def children(start: Int, count: Option[Long])(
        child: (Int, Vector[Node]) => Read[Node]
    ): Read[(Vector[Node], Int)] =
      def loop(at: Int, acc: Vector[Node]): Read[(Vector[Node], Int)] =
        if count.contains(acc.size.toLong) then done((acc, at))
        else if count.isEmpty && raw.lift(at).contains(0xff.toByte) then done((acc, at + 1))
        else child(at, acc).flatMap(n => defer(loop(at + n.original.size, acc :+ n)))
      loop(start, Vector.empty)

    def item(at: Int, site: Site): Read[Node] = defer {
      read(heads.head(at)).flatMap { h =>
        def node(v: Value, end: Int) = Node(v, raw.slice(at, end))
        val count = Option.unless(h.info == 31)(h.argument)
        def sequence(f: Int => Site) =
          children(h.next, count)((pos, xs) => item(pos, f(xs.size)))
            .map((xs, end) => node(Value.Arr(xs), end))
        def mapping(keySite: Site, valueSite: Node => Site): Read[Node] =
          if count.exists(_ > limits.maxItems.toLong) then
            read(Left(Cbor.Error.MapPairLimitExceeded))
          else
            children(h.next, count.map(_ * 2)) { (pos, xs) =>
              if xs.size % 2 == 0 then item(pos, keySite)
              else item(pos, xs.lastOption.fold(Site.Plain)(valueSite))
            }.flatMap { (xs, end) =>
              if xs.size % 2 != 0 then read(Left(Cbor.Error.UnmatchedMapKey))
              else done(node(Value.Map(TreeFold.pairs(xs)), end))
            }
        def field(key: BigInt, next: Site)(n: Node) =
          if n.value == Value.UInt(key) then next else Site.Plain
        def tagged(next: Site) =
          item(h.next, next).map(n => node(Value.Tag(h.argument, n), h.next + n.original.size))
        if (h.info >= 28 && h.info < 31) || count.exists(_ < 0) then plain(at)
        else
          (site, h.major) match
            case (Site.Top, 4) =>
              sequence {
                case 0     => Site.Body
                case 2 | 3 => Site.Aux
                case _     => Site.Plain
              }
            case (Site.Body, 5)                      => mapping(Site.Plain, field(23, Site.Subs))
            case (Site.Subs, 6) if h.argument == 258 => tagged(Site.Subs)
            case (Site.Subs, 4)                      => sequence(_ => Site.Sub)
            case (Site.Sub, 4) => sequence(i => if i == 2 then Site.Aux else Site.Plain)
            case (Site.Aux, 4) => sequence(i => if i == 0 then Site.Labels else Site.Plain)
            case (Site.Aux, 6) if h.argument == 259 => tagged(Site.AuxMap)
            case (Site.AuxMap, 5)                   => mapping(Site.Plain, field(0, Site.Labels))
            case (Site.Aux | Site.Labels, 5)        => mapping(Site.Plain, _ => Site.Datum)
            case (Site.Datum, 4)                    => sequence(_ => Site.Datum)
            case (Site.Datum, 5)                    => mapping(Site.Datum, _ => Site.Datum)
            case (Site.Datum, 2) if h.info == 31 =>
              children(h.next, None) { (pos, _) =>
                if raw.byteOr(pos)(false)(b => (b & 0xe0) == 0x40) then plain(pos)
                else read(Left(Cbor.Error.InvalidStringChunk))
              }.flatMap { (chunks, end) =>
                read(chunks.traverse(_.value match
                  case Value.ByteString(b) => Right(b)
                  case _                   => Left(Cbor.Error.InvalidStringChunk))).map(parts =>
                  node(Value.ByteString(Bytes(parts.flatMap(_.value))), end)
                )
              }
            case _ => plain(at)
      }
    }
    item(0, Site.Top).value.value
