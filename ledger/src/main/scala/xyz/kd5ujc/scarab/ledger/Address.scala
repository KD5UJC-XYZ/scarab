// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.crypto.Blake2b
import cats.syntax.order.*
import scala.annotation.tailrec
import scala.collection.immutable.{HashMap, TreeMap}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique}
import xyz.kd5ujc.scarab.ledger.DecodeSite.Qualifier
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** A 28-byte key or script hash identifying who may spend or who owns stake. */
enum Credential:
  case Key(keyHash: Bytes)
  case Script(scriptHash: Bytes)

  def hash: Bytes = this match
    case Key(h)    => h
    case Script(h) => h

  def isKey: Boolean = this match
    case Key(_)    => true
    case Script(_) => false

  /** The ledger's JSON rendering, e.g. `keyHash-ab12…`. */
  def render: String = this match
    case Key(h)    => s"keyHash-${h.hex}"
    case Script(h) => s"scriptHash-${h.hex}"

object Credential:
  /** The ledger's derived `Ord (Credential kr)`: a script before a key (`data Credential =
    * ScriptHashObj | KeyHashObj`, cardano-ledger f649f975 `Cardano/Ledger/Credential.hs:98-101`),
    * then the hash, whose `Ord` is its bytes', unsigned and lexicographic: the order of [[Bytes]].
    */
  given Ordering[Credential] = (a, b) =>
    (a, b) match
      case (Script(x), Script(y)) => x.compareTo(y)
      case (Key(x), Key(y))       => x.compareTo(y)
      case (Script(_), Key(_))    => -1
      case (Key(_), Script(_))    => 1

  /** Conway credential encoding `[0, keyhash] / [1, scripthash]`. */
  def decode(n: Node, what: DecodeSite)(using ByteStrings): Either[LedgerDecodeError, Credential] =
    CborRead.arrayN(n, 2, what).flatMap { xs =>
      // `Summands "Credential"` (`Credential.hs:327-334`): the tag is a full-width `Word`
      (CborRead.uint(xs(0), what), CborRead.bytesN(xs(1), 28, what)).tupled.flatMap { (t, h) =>
        CborRead.small(t) match
          case Some(0) => Right(Key(h))
          case Some(1) => Right(Script(h))
          case _       => Left(LedgerDecodeError.UnknownTag(what, t))
      }
    }

/** Certificate pointer of a pointer address: slot, transaction index, certificate index. The
  * reference holds them as a `Word32` and two `Word16` s (`Ptr`, `Credential.hs` 258); the fields
  * are wider here so the persisted codec stays as it was, and every pointer, whether read from an
  * address ([[Ptr.read]]) or made by DELEGS ([[Ptr.ofCertificate]]), is made to fit.
  */
final case class Ptr(slot: BigInt, txIx: BigInt, certIx: BigInt):
  /** Whether the fields fit a `Word32` and two `Word16`s. */
  def fits: Boolean =
    slot.signum >= 0 && txIx.signum >= 0 && certIx.signum >= 0 &&
      slot.bitLength <= 32 && txIx.bitLength <= 16 && certIx.bitLength <= 16

  /** `mkPtrNormalized` (`Credential.hs` 279-285): this pointer, or [[Ptr.zero]] if a field does not
    * fit.
    */
  def normalised: Ptr = if fits then this else Ptr.zero

object Ptr:
  given Ordering[Ptr] = Ordering.by(p => (p.slot, p.txIx, p.certIx))

  /** The pointer to no certificate (`Ptr 0 0 0`): what a pointer that does not fit is made into. */
  val zero: Ptr = Ptr(0, 0, 0)

  private val slotMask: BigInt = BigInt(0xffffffffL)
  private val indexMask: BigInt = BigInt(0xffffL)

  /** The pointer DELEGS gives the certificate at position `certIx` of the transaction at `txIx`
    * (cardano-ledger f649f975 `Shelley/Rules/Delegs.hs:192-194`): the slot is cut to its low 32
    * bits (`SlotNo32 (fromIntegral @Word64 @Word32 slot64)`, `Credential.hs:233`) and the
    * certificate index to 16 (`fromIntegral @Int @Word16`). The transaction index is kept: it is
    * the `TxIx` LEDGERS gave the transaction ([[xyz.kd5ujc.scarab.ledger.state.TxIx.enumerate]]),
    * which is never past 65,535.
    */
  def ofCertificate(slot: BigInt, txIx: Int, certIx: Int): Ptr =
    Ptr(slot & slotMask, txIx, BigInt(certIx) & indexMask)

  /** What a decoder does with a pointer whose natural does not fit its field. The decoder of a
    * protocol version below 9 normalises it (`mkPtrNormalized`, `Credential.hs` 270-285, chosen by
    * `decodePtrLenient`, `Address.hs` 780-788); from 9 (Conway) it refuses the address
    * (`decodePtr`, `Address.hs` 769-777, whose naturals are read by `decodeVariableLengthWord32`
    * and `decodeVariableLengthWord16`, 832-870: at most 5 and 3 groups of 7 bits, and no more bits
    * than the field has).
    */
  enum Policy:
    case Normalise, Refuse

  /** Why a pointer could not be read. */
  enum Failure(val message: String):
    case Truncated extends Failure("pointer address: truncated natural")
    case OutOfRange extends Failure("pointer address: pointer out of range")

  /** A natural of a pointer, as the reference reads one it does not bound
    * (`decodeVariableLengthWord64`, `Address.hs` 872-882): the 7-bit groups shifted into a
    * `Word64`, so the bits beyond the 64th are lost, and how many groups there were.
    */
  private final case class Natural(word: Word64, groups: Int)

  /** A field of the pointer: the widest value it holds and the most groups its strict decoder
    * reads.
    */
  private final case class Field(max: Word64, groups: Int):
    def holds(n: Natural, policy: Policy): Boolean =
      n.word <= max && (policy == Policy.Normalise || n.groups <= groups)

  private val slotField = Field(Word64.fromUnsigned(0xffffffffL), 5)
  private val indexField = Field(Word64.fromUnsigned(0xffffL), 3)

  /** The natural that starts at `from`, in time linear in its groups, and where it ends. */
  private def natural(bytes: Vector[Byte], from: Int): Either[Failure, (Natural, Int)] =
    @tailrec def go(at: Int, acc: Long): Either[Failure, (Natural, Int)] =
      if at >= bytes.size then Left(Failure.Truncated)
      else
        val b = bytes(at)
        val shifted = (acc << 7) | (b & 0x7f)
        if (b & 0x80) != 0 then go(at + 1, shifted)
        else Right((Natural(Word64.fromUnsigned(shifted), at + 1 - from), at + 1))
    go(from, 0L)

  /** The pointer at the start of `bytes` and the number of bytes it took; what follows is the
    * caller's (the reference reads the three naturals and stops). A pointer whose fields do not fit
    * is the [[zero]] pointer or a [[Failure.OutOfRange]], as the `policy` says.
    */
  def read(bytes: Vector[Byte], policy: Policy): Either[Failure, (Ptr, Int)] =
    for
      slot <- natural(bytes, 0)
      txIx <- natural(bytes, slot._2)
      certIx <- natural(bytes, txIx._2)
      end = certIx._2
      ptr <-
        if slotField.holds(slot._1, policy) && indexField.holds(txIx._1, policy) &&
          indexField.holds(certIx._1, policy)
        then Right(Ptr(slot._1.word.toBigInt, txIx._1.word.toBigInt, certIx._1.word.toBigInt))
        else if policy == Policy.Normalise then Right(zero)
        else Left(Failure.OutOfRange)
    yield (ptr, end)

  /** The pointer as the reference writes it (`putPtr`, `Address.hs` 347-351): each field as the
    * shortest run of 7-bit groups, high bit set on all but the last. Only for a pointer that fits.
    */
  def encode(ptr: Ptr): Bytes =
    def field(n: BigInt): Array[Byte] =
      val groups = math.max(1, (n.bitLength + 6) / 7)
      Array.tabulate(groups) { i =>
        val group = (n >> (7 * (groups - 1 - i))).toInt & 0x7f
        (if i < groups - 1 then group | 0x80 else group).toByte
      }
    Bytes.fromArray(field(ptr.slot) ++ field(ptr.txIx) ++ field(ptr.certIx))

/** A ledger address with its original bytes. Only the parts the ledger acts on are decoded. */
final case class Address(raw: Bytes, kind: Address.Kind)

object Address:
  enum Kind:
    /** Shelley payment address; `stake` is the delegating credential of a base address and
      * `pointer` the certificate pointer of a pointer address.
      */
    case Shelley(network: Int, payment: Credential, stake: Option[Credential], pointer: Option[Ptr])

    /** Byron bootstrap address; `root` is the 28-byte address root (empty if it did not parse). */
    case Byron(root: Bytes)

  /** How an era's decoder reads the address of a transaction output. The reference picks it by the
    * decoder version, which is the lowest protocol version of the era (`fromCborBothAddr`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs` of cardano-ledger-core 1.21.0.0,
    * lines 459-477): below 7 (Shelley to Alonzo) "we did not check if a binary blob representing an
    * address was fully consumed, so unfortunately we must preserve this behavior", and the bytes
    * after the address are dropped (`fromCborBackwardsBothAddr`, 489-503); from 7 (Babbage) the
    * address must take every byte (`fromCborRigorousBothAddr`, 479-487). A pointer that does not
    * fit its fields is normalised to `Ptr 0 0 0` before version 9 and refused from it
    * (`Ptr.Policy`). Multi-asset values follow the same version: pruned below 9, strict from 9
    * (`Value.Decoding`); in Shelley and Allegra the value is a coin and nothing else. In every
    * version a pointer address is kept as the pointer is written again (`cAddrNormalized`, 470-476,
    * `putPtr`): the bytes that were read are not kept.
    */
  enum Mode(
      val pointers: Ptr.Policy,
      val values: Value.Decoding,
      val dropsTrailing: Boolean,
      val headers: Headers
  ):
    /** Shelley and Allegra: bytes after a Shelley address are ignored and not kept, and an output
      * value is a coin: the era's `Value` is `Coin` (`type instance Value ShelleyEra = Coin`,
      * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs`, and the same for `AllegraEra` in
      * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Era.hs`, cardano-ledger f649f975).
      */
    case CoinOnly
        extends Mode(Ptr.Policy.Normalise, Value.Decoding.CoinOnly, true, Headers.Reference)

    /** Mary and Alonzo: bytes after a Shelley address are ignored and not kept. */
    case Backwards
        extends Mode(Ptr.Policy.Normalise, Value.Decoding.Pruning, true, Headers.Reference)

    /** Babbage: the address is the whole byte string; a pointer that does not fit is normalised. */
    case Rigorous
        extends Mode(Ptr.Policy.Normalise, Value.Decoding.Pruning, false, Headers.Reference)

    /** Conway: the address is the whole byte string and a pointer that does not fit is refused. */
    case Strict extends Mode(Ptr.Policy.Refuse, Value.Decoding.Rejecting, false, Headers.Reference)

    /** What the node itself wrote (the stores, the state codecs): read as [[Rigorous]] reads a
      * Babbage address, but a Shelley header of any low nibble is taken. Those addresses are
      * already normalised, an output an earlier build stored with the pointer as it came is read as
      * the reference reads it, and an output whose header an earlier build took and stored before
      * #723 keeps reading (ADR 0006); a block never reaches this mode.
      */
    case Stored extends Mode(Ptr.Policy.Normalise, Value.Decoding.Pruning, false, Headers.Stored)

  /** Which headers of a Shelley address a [[Mode]] takes. */
  enum Headers:
    /** The reference's: a Shelley header may set no bit of `headerNonShelleyBits = 0b10001110`
      * (`decodeAddrStateLenientT`,
      * `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:655-666`, cardano-ledger f649f975),
      * so only the low bit names the network (`headerNetworkId`, `:557-561`) and a header with bits
      * 1 to 3 set is refused. Every era's reader of an output's address goes through it
      * (`fromCborBothAddr`, `:459-477`) (#723).
      */
    case Reference

    /** Any low nibble, for what an earlier build stored ([[Mode.Stored]]). */
    case Stored

  object Mode:
    /** `fromCborBothAddr` branches at 7 and 9, independently of the output's era
      * (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-477`, f649f975).
      */
    def at(version: DecoderVersion): Mode =
      if version.atLeast(9) then Strict
      else if version.atLeast(7) then Rigorous
      else Backwards

    def of(era: Era): Mode =
      if era.ordinal < Era.Mary.ordinal then CoinOnly
      else if era.ordinal < Era.Babbage.ordinal then Backwards
      else if era.ordinal < Era.Conway.ordinal then Rigorous
      else Strict

  /** The first byte of a bootstrap address, exactly: `headerByron = 0b10000010` and
    * `isByronAddress` is an equality test (`Cardano/Ledger/Address.hs`, cardano-ledger-core
    * 1.21.0.0). Any other header of kind 8 is read on the Shelley path, which has no such kind and
    * fails.
    */
  private val ByronHeader = 0x82

  /** Bits 1 to 3 of a header, which neither a Shelley address nor a reward account may set
    * (`headerNonShelleyBits`, `headerIsAccountAddress`,
    * `Cardano/Ledger/Address.hs:554-555, 930-932`, cardano-ledger f649f975): only bit 0 names the
    * network.
    */
  private[ledger] val UnusedHeaderBits = 0x0e

  /** The address in `raw`. A Byron-kind address (header byte 0x82) is decoded as the reference
    * decodes a bootstrap address, over the whole byte string in every era
    * (`decodeBootstrapAddress`, `Cardano/Ledger/Address.hs`, which runs `decodeFull'` of the Byron
    * `Address`, cardano-ledger-core 1.21.0.0): the CBOR envelope, the CRC-32 of the payload and the
    * payload itself must all read ([[byron.ByronAddress.decode]]), and the failure is the typed
    * cause of that decoder. A Shelley address of an era that drops trailing bytes
    * ([[Mode.CoinOnly]], [[Mode.Backwards]]) is cut where the reference cuts it: [[Address.raw]] is
    * the address without the bytes after it, as the reference keeps it in the UTxO
    * (`UnsafeCompactAddr sbsCropped`); the output that carried it keeps its own bytes. A pointer
    * address is kept as the normalised pointer, written again.
    */
  def decode(raw: Bytes, mode: Mode = Mode.Rigorous): Either[LedgerDecodeError, Address] =
    val header = raw.byteOr(0)(-1)(_ & 0xff)
    if header < 0 then Left(LedgerDecodeError.Empty(DecodeField.Address))
    // the reference checks the header before it reads anything after it (`:660-666`)
    else if header < 0x80 && (header & UnusedHeaderBits) != 0 && mode.headers == Headers.Reference
    then Left(LedgerDecodeError.AddressHeader(header))
    else
      val kind = header >> 4
      val network = header & 0x0f
      def hash(offset: Int) =
        Either.cond(
          raw.size >= offset + 28,
          Bytes(raw.value.slice(offset, offset + 28)),
          LedgerDecodeError.AddressLength(DecodeField.PaymentCredential, offset + 28, raw.size)
        )
      def payment =
        hash(1).map(h => if (kind & 1) == 0 then Credential.Key(h) else Credential.Script(h))
      // The address of `length` bytes; the bytes after it are dropped if the era allows them.
      def own(length: Int, context: DecodeSite): Either[LedgerDecodeError, Bytes] =
        if raw.size == length then Right(raw)
        else if raw.size > length && mode.dropsTrailing then Right(raw.take(length))
        else Left(LedgerDecodeError.AddressLength(context, length, raw.size))
      kind match
        case 0 | 1 | 2 | 3 =>
          for
            p <- payment
            s <- hash(29)
            kept <- own(57, DecodeField.BaseAddressLength)
          yield Address(
            kept,
            Kind.Shelley(
              network,
              p,
              Some(if (kind & 2) == 0 then Credential.Key(s) else Credential.Script(s)),
              None
            )
          )
        case 4 | 5 =>
          for
            p <- payment
            read <- Ptr
              .read(raw.value.drop(29), mode.pointers)
              .left
              .map(LedgerDecodeError.Pointer(_))
            _ <- own(29 + read._2, DecodeField.PointerAddressTrailingBytes)
          yield
            // `putAddr`: the header from its fields, the payment credential, the pointer written again
            val head = Bytes.fromArray(Array((header & 0xf1).toByte))
            Address(
              head ++ raw.slice(1, 29) ++ Ptr.encode(read._1),
              Kind.Shelley(network, p, None, Some(read._1))
            )
        case 6 | 7 =>
          for
            kept <- own(29, DecodeField.EnterpriseAddressLength)
            p <- payment
          yield Address(kept, Kind.Shelley(network, p, None, None))
        case 8 if header == ByronHeader =>
          byron.ByronAddress.decode(raw).map(b => Address(raw, Kind.Byron(b.root)))
        case _ => Left(LedgerDecodeError.AddressHeader(header))

  /** Byron bootstrap address root for a genesis non-AVVM balance is the address itself. */
  def byronGenesisTxId(raw: Bytes): Bytes = Blake2b.hash256.hash(raw)

/** Reward (stake) address: header 0xe0/0xf0 | network, then a 28-byte credential hash. */
final case class RewardAccount(network: Int, credential: Credential)

object RewardAccount:
  /** The derived `Ord AccountAddress` (`Cardano/Ledger/Address.hs:182-187`, cardano-ledger
    * f649f975): the network, `Testnet` (0) before `Mainnet` (1) (`BaseTypes.hs:878-881`), then the
    * credential.
    */
  given Ordering[RewardAccount] = (a, b) =>
    val networks = Integer.compare(a.network, b.network)
    if networks != 0 then networks
    else summon[Ordering[Credential]].compare(a.credential, b.credential)

  /** `decodeAccountAddress` (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:906-955`,
    * cardano-ledger f649f975), what every era reads a reward account with
    * (`fromCborAccountAddress`, `:913-916`): the header is `0b111x000y` (`headerIsAccountAddress`,
    * `:930-932`), so bits 1 to 3 are clear and bit 0 names the network (#723); then a 28-byte hash
    * and nothing after it.
    */
  def decode(raw: Bytes): Either[LedgerDecodeError, RewardAccount] =
    val header = raw.byteOr(0)(-1)(_ & 0xff)
    // in the reference's order (`decodeAccountAddressT`, `:942-953`): a header, then a valid one,
    // then the hash and nothing after it
    if header < 0 then Left(LedgerDecodeError.AddressLength(DecodeField.RewardAccount, 29, 0))
    else if (header & Address.UnusedHeaderBits) != 0 || header >> 5 != 7 then
      Left(LedgerDecodeError.RewardAccountHeader(header))
    else if raw.size != 29 then
      Left(LedgerDecodeError.AddressLength(DecodeField.RewardAccount, 29, raw.size))
    else
      val h = raw.drop(1).compact
      if (header & 0x10) == 0 then Right(RewardAccount(header & 0x0f, Credential.Key(h)))
      else Right(RewardAccount(header & 0x0f, Credential.Script(h)))

/** Lovelace plus native assets. Mint values may be negative; UTxO values never are. */
final case class Value(coin: BigInt, assets: Map[Bytes, Map[Bytes, BigInt]]):
  def +(o: Value): Value = Value(coin + o.coin, Value.merge(assets, o.assets, 1))
  def -(o: Value): Value = Value(coin - o.coin, Value.merge(assets, o.assets, -1))
  def isZero: Boolean = coin == 0 && assets.isEmpty

  /** The coin and the assets as a case class shows them, each map as `Map(...)` in the order of its
    * keys: the text of a refusal that holds a value does not tell which class of map the rules
    * worked it out in ([[Value.sum]]).
    */
  override def toString: String =
    s"Value($coin,${Value.shown(assets)(Value.shown(_)(_.toString))})"

  /** Bytes of the value as the ledger serialises it (`serialize v` in `validateOutputTooBigUTxO`):
    * a bare unsigned integer for an ada-only value, otherwise `[coin, {policy: {name: quantity}}]`
    * whatever encoding the transaction arrived in. A map of more than 23 entries is written
    * indefinite-length (`encodeMap`, `variableMapLenEncoding`, `lengthThreshold = 23` in
    * cardano-ledger-binary `Encoding/Encoder.hs`, every protocol major from 2): two bytes in total,
    * one byte fewer than the definite head of a map of 256 entries or more.
    */
  def serializedSize: Int =
    import Value.{headSize, mapHead, uintSize}
    if assets.isEmpty then uintSize(coin)
    else
      val inner = assets.valuesIterator.map { names =>
        val entries = names.iterator.map { case (name, q) =>
          headSize(name.size) + name.size + uintSize(q.abs)
        }.sum
        2 + 28 + mapHead(names.size) + entries
      }.sum
      1 + uintSize(coin) + mapHead(assets.size) + inner

object Value:
  /** The assets a mint field creates, its positive quantities: what the value consumed counts
    * (`filterMultiAsset (> 0)` in `getConsumedMaryValue`, cardano-ledger f649f975
    * `Mary/UTxO.hs:72-82`).
    */
  def minted(mint: Map[Bytes, Map[Bytes, BigInt]]): Value =
    Value(0, select(mint)(q => Option.when(q > 0)(q)))

  /** The assets a mint field destroys, its negative quantities negated: what the value produced
    * counts (`burnedMultiAssets`, `Mary/UTxO.hs:93-97`).
    */
  def burned(mint: Map[Bytes, Map[Bytes, BigInt]]): Value =
    Value(0, select(mint)(q => Option.when(q < 0)(-q)))

  private def shown[A](entries: Map[Bytes, A])(value: A => String): String =
    entries.toVector.sortBy(_._1).map((k, v) => s"$k -> ${value(v)}").mkString("Map(", ", ", ")")

  // sorted maps, as [[sum]]'s and for its reason
  private def select(mint: Map[Bytes, Map[Bytes, BigInt]])(
      keep: BigInt => Option[BigInt]
  ): Map[Bytes, Map[Bytes, BigInt]] =
    TreeMap.from(
      mint.view
        .map((policy, assets) =>
          policy -> TreeMap.from(assets.view.flatMap((name, q) => keep(q).map(name -> _)))
        )
        .filter(_._2.nonEmpty)
    )

  /** Size of a CBOR head carrying `n` (a length or an unsigned integer up to 2^32). */
  private[ledger] def headSize(n: BigInt): Int =
    if n < 24 then 1
    else if n < 256 then 2
    else if n < 65536 then 3
    else if n < TwoToThe32 then 5
    else 9

  private val TwoToThe32 = BigInt(1) << 32

  private def uintSize(n: BigInt): Int = headSize(n)

  /** Bytes of a map's length prefix (and break): exact head up to 23 entries, else `0xbf ... 0xff`.
    */
  private[ledger] def mapHead(n: Int): Int = if n <= 23 then headSize(n) else 2

  val zero: Value = Value(0, Map.empty)
  def coin(c: BigInt): Value = Value(c, Map.empty)

  /** The sum of `values`, the value a fold of `+` gives, accumulated in sorted maps as the
    * reference sums its `Data.Map` s (`<>` of `MultiAsset`, `canonicalMapUnion`,
    * `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:175-177` and
    * `libs/cardano-data/src/Data/CanonicalMaps.hs:41-66`, cardano-ledger 29a7d656): what it costs
    * is the comparisons of the keys, whatever their hash codes, where a hash map's cost is the
    * square of the names that share one. The rules sum the outputs a transaction spends so, and
    * compare the sum; it is not an output's value, which keeps the maps it was read into.
    */
  def sum(values: IterableOnce[Value]): Value =
    val (coin, assets) =
      values.iterator.foldLeft((BigInt(0), TreeMap.empty[Bytes, TreeMap[Bytes, BigInt]])) {
        case ((c, acc), v) =>
          c + v.coin -> v.assets.foldLeft(acc) { case (held, (policy, names)) =>
            val merged = names.foldLeft(held.getOrElse(policy, TreeMap.empty[Bytes, BigInt])) {
              case (in, (name, quantity)) =>
                val total = in.getOrElse(name, BigInt(0)) + quantity
                if total.signum == 0 then in - name else in.updated(name, total)
            }
            if merged.isEmpty then held - policy else held.updated(policy, merged)
          }
      }
    Value(coin, assets)

  /** `a + sign * b` per (policy, name), with the zero quantities and the policies left empty
    * dropped (so a map with zero quantities in it comes out without them, as it always did).
    *
    * Sums are taken over a transaction's inputs one after the other, so the left side is the one
    * that grows. The entries of `b` are folded into `a`: a persistent map shares what they do not
    * touch, and an ada-only value costs nothing (issue 133: this was a third of the time the rules
    * spent on mainnet, where the inputs carry many tokens). What `a` does not hold starts in a
    * sorted map, for [[sum]]'s reason: the names of a collateral return, subtracted from what the
    * collateral holds, may share a hash code.
    */
  private def merge(
      a: Map[Bytes, Map[Bytes, BigInt]],
      b: Map[Bytes, Map[Bytes, BigInt]],
      sign: Int
  ): Map[Bytes, Map[Bytes, BigInt]] =
    if b.isEmpty then normal(a)
    else
      val from: Map[Bytes, Map[Bytes, BigInt]] = if a.isEmpty then TreeMap.empty else normal(a)
      b.foldLeft(from) { case (acc, (policy, names)) =>
        val merged = names.foldLeft(acc.getOrElse(policy, TreeMap.empty[Bytes, BigInt])) {
          case (held, (name, quantity)) =>
            val sum = held.getOrElse(name, BigInt(0)) + (if sign > 0 then quantity else -quantity)
            if sum.signum == 0 then held - name else held.updated(name, sum)
        }
        if merged.isEmpty then acc - policy else acc.updated(policy, merged)
      }

  /** `assets` without zero quantities and empty policies: itself, when it has none. */
  private def normal(assets: Map[Bytes, Map[Bytes, BigInt]]): Map[Bytes, Map[Bytes, BigInt]] =
    if assets.forall((_, names) => names.nonEmpty && names.forall(_._2.signum != 0)) then assets
    else
      assets.iterator
        .map((policy, names) => policy -> names.filter(_._2.signum != 0))
        .filter(_._2.nonEmpty)
        .toMap

  /** How a multi-asset map is read, by the decoder version of the era (`decodeMultiAsset`,
    * cardano-ledger `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs`).
    */
  enum Decoding:
    /** Shelley and Allegra: the era's value is a `Coin` and nothing else (`ShelleyTxOut`,
      * `decCBOR`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs` lines 156-160, over
      * `type instance Value ShelleyEra = Coin` and `Value AllegraEra = Coin`, cardano-ledger
      * f649f975), so a value that carries a multi-asset part does not decode.
      */
    case CoinOnly

    /** Decoder version below 9 (Mary to Babbage): duplicate keys are silently merged, the last
      * entry wins (`decodeMap` below version 9, `Binary/Decoding/Decoder.hs`), then zero quantities
      * and policies left empty are pruned (`decodeWithPrunning`, `pruneZeroMultiAsset`).
      */
    case Pruning

    /** Decoder version 9 and above (Conway): a duplicate policy or asset name, a zero quantity and
      * an empty asset map are decode failures (`decodeConway`, `decodeNonEmptyMap`,
      * `decodeNonZeroAmount`).
      */
    case Rejecting

    /** From version 12 the outer multi-asset map must also be non-empty (`Mary/Value.hs:319-340`,
      * cardano-ledger f649f975).
      */
    case NonEmpty

  object Decoding:
    /** The value type belongs to the era; `decodeMultiAsset` branches at versions 9 and 12
      * (`eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:319-340`, f649f975).
      */
    def of(era: Era, version: DecoderVersion): Decoding =
      if era.ordinal < Era.Mary.ordinal then CoinOnly
      else if version.atLeast(12) then NonEmpty
      else if version.atLeast(9) then Rejecting
      else Pruning

  private val Int64Min = -(BigInt(1) << 63)
  private val Int64Max = (BigInt(1) << 63) - 1

  /** Whether a decoder refuses a multi-asset map too big for the compact form of the builds before
    * 12.0 ([[compactable]]).
    */
  enum CompactBound derives CanEqual:
    case Enforced, Lifted

  object CompactBound:
    /** From decoder version 12: 12.0 checks the bound only below it (`decodeMultiAssetInternal`,
      * `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:397-409`, cardano-ledger 48bf9494), the
      * builds before it in every version (`Mary/Value.hs:319-329`, cardano-ledger f649f975).
      */
    def from12(build: ReferenceBuild): CompactBound = build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        Enforced
      case ReferenceBuild.Release12_0 => Lifted

    /** Under the rules of `decoding`, which name the decoder version. */
    def of(decoding: Decoding, build: ReferenceBuild): CompactBound = decoding match
      case Decoding.CoinOnly | Decoding.Pruning | Decoding.Rejecting => Enforced
      case Decoding.NonEmpty                                         => from12(build)

  /** The refusal of `assets` names under `policies` policies the compact form has no room for,
    * where `bound` is enforced.
    */
  private[ledger] def bounded(
      bound: CompactBound,
      what: DecodeSite,
      assets: Int,
      policies: Int
  ): Either[LedgerDecodeError, Unit] = bound match
    case CompactBound.Lifted => Right(())
    case CompactBound.Enforced =>
      Either.cond(
        compactable(assets, policies),
        (),
        LedgerDecodeError.MultiAssetTooBig(what, assets, policies)
      )

  /** The maps of policies and names each given once and none dropped. Those past the compact form's
    * bound, which only a decoder with the bound lifted gives, are sorted maps, as the reference's
    * are: nothing else limits how many of their keys share a hash code, and a hash map of such keys
    * costs the square of their number.
    */
  private[ledger] def distinct(
      read: Vector[(Bytes, Vector[(Bytes, BigInt)])]
  ): Map[Bytes, Map[Bytes, BigInt]] =
    if compactable(read.map(_._2.size).sum, read.size) then
      read.iterator.map((p, qs) => p -> qs.toMap).toMap
    else TreeMap.from(read.iterator.map((p, qs) => p -> TreeMap.from(qs)))

  /** The most the compact form holds: `44 * assets + 28 * policies <= 65535`
    * (`isMultiAssetSmallEnough`, checked after the maps are read in every decoder version before
    * 12.0, [[CompactBound]]).
    */
  private val CompactLimit = 65535

  /** `isMultiAssetSmallEnough` (`eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:744-746`,
    * cardano-ledger 29a7d656), counted in 64 bits as the reference's `Int` is: in 32 bits the sum
    * wraps past 48,806,445 names and a value that large would pass.
    */
  private[ledger] def compactable(assets: Int, policies: Int): Boolean =
    44L * assets + 28L * policies <= CompactLimit

  private def int64(what: DecodeSite, q: BigInt) =
    Either.cond(
      q >= Int64Min && q <= Int64Max,
      q,
      LedgerDecodeError.NumberOutOfRange(what, q, Int64Min, Int64Max)
    )

  /** `coin / [coin, multiasset<uint>]`. Coin and quantities are `Word64` (`decodeWord64`): an
    * unsigned integer item holds no more, and a bignum is not one. The pair is `MaryValue`, a
    * `RecD` record below decoder version 12 (`decodeMaryValue` and `decodeValuePair`,
    * `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:287-311`, cardano-ledger f649f975): an
    * indefinite list passes the peek of its token type and is then refused before its coin is read
    * ([[CborRead.record]]). A stored output may hold one, which the builds before this rule took
    * from a body, and `records` reads it ([[ConwayParam.Records]]).
    */
  def decode(
      n: Node,
      what: DecodeSite,
      decoding: Decoding,
      records: ConwayParam.Records,
      build: ReferenceBuild = ReferenceBuild.Release11_1
  )(using ByteStrings): Either[LedgerDecodeError, Value] = n.value match
    case xyz.kd5ujc.scarab.codec.Value.UInt(c) => Right(coin(c))
    case _ if decoding == Decoding.CoinOnly    => Left(LedgerDecodeError.MultiAssetNotAllowed(what))
    case _ =>
      for
        // `decodeValuePair` uses decodeRecordNamed from 12 (Mary/Value.hs:298-310, f649f975).
        xs <-
          if decoding == Decoding.NonEmpty then CborRead.arrayN(n, 2, what)
          else records.record(n, 2, what)
        c <- CborRead.uint(xs(0), what)
        assets <- multiasset(xs(1), what, signed = false, decoding, build)
      yield Value(c, assets)

  /** A multi-asset map: output quantities are `Word64` (`decodeWord64`; the unsigned integer item
    * already holds no more), mint quantities `Int64` (`decodeIntegerBounded64`), under the rules of
    * `decoding`.
    */
  def multiasset(
      n: Node,
      what: DecodeSite,
      signed: Boolean,
      decoding: Decoding,
      build: ReferenceBuild = ReferenceBuild.Release11_1
  )(using ByteStrings): Either[LedgerDecodeError, Map[Bytes, Map[Bytes, BigInt]]] =
    for
      policies <- CborRead
        .map(n, what)
        .flatMap(_.traverse { case (p, inner) =>
          for
            policy <- CborRead.bytesN(p, 28, what / Qualifier.Policy)
            names <- CborRead.map(inner, what)
            quantities <- names.traverse { case (name, q) =>
              for
                assetName <- CborRead.bytes(name, what / Qualifier.AssetName)
                _ <- Either.cond(
                  assetName.size <= 32,
                  (),
                  LedgerDecodeError.AssetNameLength(what, assetName, build)
                )
                quantity <-
                  if signed then CborRead.int(q, what).flatMap(int64(what, _))
                  else CborRead.uint(q, what)
              yield assetName -> quantity
            }
          yield policy -> quantities
        })
      read <- decoding match
        case Decoding.Pruning   => Right(lastWins(policies).map((p, qs) => p -> lastWins(qs)))
        case Decoding.Rejecting => rejecting(policies, what)
        case Decoding.NonEmpty =>
          rejecting(policies, what).flatMap(as =>
            Either.cond(as.nonEmpty, as, LedgerDecodeError.Empty(what))
          )
        case Decoding.CoinOnly => Left(LedgerDecodeError.MultiAssetNotAllowed(what))
      kept = read.map((p, qs) => p -> qs.filter(_._2.signum != 0)).filter(_._2.nonEmpty)
      count = kept.iterator.map(_._2.size).sum
      // the bound is checked on what the value keeps before its maps are built, so a value too big
      // to compact costs its sort and no more, whatever the hash codes of its keys
      _ <- bounded(CompactBound.of(decoding, build), what, count, kept.size)
    yield built(read)

  /** Of each key the first position and the last value, as `toMap` keeps them: below version 9 a
    * repeated policy or asset name is the last entry (`decodeWithPrunning`, over `Map.fromList`).
    * Found by a stable sort of the keys, so it costs a sort whatever their hash codes.
    */
  private def lastWins[V](kvs: Vector[(Bytes, V)]): Vector[(Bytes, V)] =
    if !Unique.repeats(kvs.map(_._1)) then kvs
    else
      kvs.zipWithIndex
        .sortBy(_._1._1)
        .foldLeft(List.empty[(Bytes, Int, V)]) {
          case ((key, first, _) :: rest, ((k, v), _)) if key == k => (key, first, v) :: rest
          case (runs, ((k, v), at))                               => (k, at, v) :: runs
        }
        .sortBy(_._2)
        .map((k, _, v) => k -> v)
        .toVector

  /** The maps of a value whose policies and names are each given once, at their first position and
    * with their last value, as a store holds and writes them.
    *
    * A stored value's maps are written in the order a map iterates them (`Codec[Map]` in
    * `storage`), so they are built here exactly as `normal(read.map(_ -> _.toMap).toMap)` builds
    * them, which is what this decoder did, with that expression's class and order of each map, but
    * without a hash map of the entries that are dropped: those cost the square of their number when
    * their keys share a hash code, and nothing bounds them.
    *   - When nothing is dropped, the expression's own maps: every entry is kept, and the bound on
    *     the compact form bounds them.
    *   - Otherwise `normal` rebuilds the value: each policy's map filtered, in the order the map of
    *     every policy iterates them, the empty ones dropped. A policy of at most four names is
    *     filtered as before (four entries at most); a larger one was a `HashMap`, whose filter is
    *     the `HashMap` of the names kept, built from those alone (bounded by the compact form).
    *   - The order of the map of every policy is that of a `HashMap` of them when there are more
    *     than four ([[inHashOrder]]), which a map of at most two keys per hash code gives.
    *
    * That this is the expression's result relies on the layout of Scala's `HashMap`: it depends on
    * the keys' hash codes alone, and on which hash codes several keys share, and its filter keeps
    * that layout. The stored bytes rely on that layout already. `PruningMapsSuite` compares this
    * with the expression, map by map and byte by byte, and is what notices a change of it.
    */
  private def built(
      read: Vector[(Bytes, Vector[(Bytes, BigInt)])]
  ): Map[Bytes, Map[Bytes, BigInt]] =
    if read.forall((_, qs) => qs.nonEmpty && qs.forall(_._2.signum != 0)) then distinct(read)
    else
      val order = if read.sizeIs <= 4 then read else inHashOrder(read)
      order.iterator
        .map((p, qs) => p -> filtered(qs))
        .filter(_._2.nonEmpty)
        .toMap

  /** A policy's names without those of quantity zero, as `qs.toMap.filter` gives them. */
  private def filtered(qs: Vector[(Bytes, BigInt)]): Map[Bytes, BigInt] =
    if qs.sizeIs <= 4 then qs.toMap.filter(_._2.signum != 0)
    else HashMap.from(qs.iterator.filter(_._2.signum != 0))

  /** A key of the map that gives the order of the policies: a hash code, the first or the second
    * key of it.
    */
  private final case class Slot(hash: Int, second: Boolean):
    override def hashCode: Int = hash

  /** `keyed` (keys given once each) in the order a `HashMap` of their keys iterates them. Its
    * layout depends on the hash codes alone and on which are shared, a shared one being a node of
    * its keys in the order they were added, so a `HashMap` of one slot per hash code, and two for a
    * shared one, iterates the hash codes in that order, and the keys of a shared one follow in the
    * order of `keyed`. The keys are grouped by a stable sort of their hash codes.
    */
  private def inHashOrder[A](keyed: Vector[(Bytes, A)]): Vector[(Bytes, A)] =
    val groups = TreeMap.from(
      keyed
        .sortBy(_._1.hashCode)
        .foldLeft(List.empty[(Int, Vector[(Bytes, A)])]) {
          case ((h, group) :: rest, entry) if h == entry._1.hashCode => (h, group :+ entry) :: rest
          case (done, entry) => (entry._1.hashCode, Vector(entry)) :: done
        }
    )
    val slots = groups.iterator.flatMap((h, group) =>
      Iterator(Slot(h, second = false)) ++ Option.when(group.sizeIs > 1)(Slot(h, second = true))
    )
    HashMap
      .from(slots.map(_ -> ()))
      .keysIterator
      .collect { case Slot(h, false) => h }
      .flatMap(h => groups.get(h).iterator.flatten)
      .toVector

  private def rejecting(
      policies: Vector[(Bytes, Vector[(Bytes, BigInt)])],
      what: DecodeSite
  ): Either[LedgerDecodeError, Vector[(Bytes, Vector[(Bytes, BigInt)])]] =
    for
      _ <- Either.cond(
        !Unique.repeats(policies.map(_._1)),
        (),
        LedgerDecodeError.DuplicateKey(what / Qualifier.Policy)
      )
      _ <- policies.traverse_ { case (_, qs) =>
        for
          _ <- Either.cond(qs.nonEmpty, (), LedgerDecodeError.Empty(what / Qualifier.Assets))
          _ <- Either.cond(
            !Unique.repeats(qs.map(_._1)),
            (),
            LedgerDecodeError.DuplicateKey(what / Qualifier.AssetName)
          )
          _ <- Either.cond(qs.forall(_._2.signum != 0), (), LedgerDecodeError.ZeroQuantity(what))
        yield ()
      }
    yield policies

/** The datum of an output. */
enum Datum:
  case NoDatum
  case Hash(hash: Bytes)

  /** Inline datum: the bytes of the plutus data (the content of the `#6.24` wrapper). */
  case Inline(data: Bytes)

/** A transaction output with its original encoding.
  *
  * @param valueSize
  *   Size in bytes of the value as it arrived (informational: the size rules use
  *   [[Value.serializedSize]], the canonical re-serialisation).
  */
final case class TxOut(
    raw: Bytes,
    address: Address,
    value: Value,
    datum: Datum,
    scriptRef: Option[Script],
    valueSize: Int
):
  def hasDatum: Boolean = datum != Datum.NoDatum
  def hasScriptRef: Boolean = scriptRef.isDefined

  // The reads below are of `raw`, which this output was already decoded from under the policy of
  // its decoder: they take any form and any key that decode took.
  private given ByteStrings = ByteStrings.Chunked

  /** The reference script with its Plutus bytes, re-read from the output's encoding. */
  def referenceScript: Option[Script] =
    scriptRef.flatMap { kept =>
      val reread = for
        node <- TxOut.node(raw)
        f <- CborRead.fields(node, DecodeField.Output, FieldKeys.Stored)
        field <- f
          .get(3)
          .toRight(LedgerDecodeError.MissingField(DecodeField.Output, DecodeField.ReferenceScript))
        script <- Script.decodeWrappedWithBytes(field, ScriptKind.newestKnown)
      yield script
      reread.toOption.orElse(Some(kept))
    }

  /** Size in bytes of the reference script as the ledger counts it for the reference-script fee:
    * the Plutus script bytes, or the encoding of a native script. A `Long`, as the reference's
    * `originalBytesSize` (`Hashes.hs:379`) is a 64-bit `Int`, so that the sizes of a transaction's
    * scripts add up as the reference adds them (`txNonDistinctRefScriptsSize`,
    * `Conway/UTxO.hs:166-170`, cardano-ledger f649f975).
    */
  def referenceScriptSize: Long =
    if scriptRef.isEmpty then 0L
    else
      val size = for
        node <- TxOut.node(raw)
        f <- CborRead.fields(node, DecodeField.Output, FieldKeys.Stored)
        field <- f
          .get(3)
          .toRight(LedgerDecodeError.MissingField(DecodeField.Output, DecodeField.ReferenceScript))
        inner <- field.value match
          case xyz.kd5ujc.scarab.codec.Value.Tag(t, i) if t == 24 =>
            CborRead.bytes(i, DecodeField.ReferenceScript)
          case _ =>
            Left(LedgerDecodeError.ExpectedTag(DecodeField.ReferenceScript, 24, field.value))
        script <- CborRead.decode(inner)
        parts <- CborRead.arrayN(script, 2, DecodeField.Script)
        tag <- CborRead.uint(parts(0), DecodeField.ScriptType)
        payload <-
          if tag == 0 then Right(parts(1).original.size)
          else CborRead.bytes(parts(1), DecodeField.PlutusScript).map(_.size)
      yield payload.toLong
      size.getOrElse(0L)

  /** Size of the output for the Babbage and Conway minimum: the length of its original encoding.
    * The reference measures the output as it was decoded, `Sized` by the span the decoder consumed
    * (`decodeSized`, `Decoding/Sized.hs`, cardano-ledger f649f975), and the body keeps that size
    * (`btbrOutputs :: StrictSeq (Sized (TxOut era))`, `Babbage/TxBody.hs`;
    * `validateOutputTooSmallUTxO`, `Babbage/Rules/Utxo.hs`). The array and the map form, the
    * address as it came (a pointer included) and any non-minimal encoding therefore count as they
    * arrived.
    */
  def ledgerSize: Int = raw.size

object TxOut:
  def apply(address: Address, value: Value): TxOut =
    TxOut(Bytes.empty, address, value, Datum.NoDatum, None, 0)

  /** The forms of an output that an era's decoder reads. `ShelleyTxOut` (Shelley, Allegra and Mary)
    * is the two-element array alone (`decodeRecordNamed "ShelleyTxOut" (const 2)`,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs`); `AlonzoTxOut` adds the three-element
    * array with a datum hash (`DecCBOR (AlonzoTxOut era)`,
    * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs`); `BabbageTxOut` (Babbage and Conway)
    * adds the map (`decodeBabbageTxOut`, `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs`),
    * all of cardano-ledger f649f975. An indefinite array of the output itself is read as a definite
    * one in every era; its value is a definite list only ([[Value.decode]]).
    *
    * `decodeBabbageTxOut` chooses the map form by `peekTokenType`, for `TypeMapLenIndef` and
    * `TypeMapLen` alone (`Babbage/TxOut.hs:549-553`): a map whose length is written in eight bytes
    * (`TypeMapLen64`, [[CborRead.mapLength64]]) is read as a list and refused (#701). `wideMaps` is
    * whether such a map is the map form.
    */
  enum Forms(
      val arities: Set[Int],
      val admitsMap: Boolean,
      val wideMaps: Boolean,
      val keys: FieldKeys,
      val records: ConwayParam.Records
  ):
    case Pair extends Forms(Set(2), false, false, FieldKeys.FullWidth, ConwayParam.Records.Body)
    case PairOrDatumHash
        extends Forms(Set(2, 3), false, false, FieldKeys.FullWidth, ConwayParam.Records.Body)
    case PairDatumHashOrMap
        extends Forms(Set(2, 3), true, false, FieldKeys.FullWidth, ConwayParam.Records.Body)

    /** A stored output is read in any form and with the map keys an earlier build accepted and
      * stored, so the stores keep reading what they wrote (ADR 0006): every form of the latest era,
      * a map with any width of length ([[wideMaps]], #701), the keys as their low 32 bits
      * ([[FieldKeys.Stored]]), and its value as a definite or an indefinite list
      * ([[ConwayParam.Records.Stored]]).
      */
    case Stored extends Forms(Set(2, 3), true, true, FieldKeys.Stored, ConwayParam.Records.Stored)

  object Forms:
    def of(era: Era): Forms =
      if era.ordinal < Era.Alonzo.ordinal then Pair
      else if era.ordinal < Era.Babbage.ordinal then PairOrDatumHash
      else PairDatumHashOrMap

  /** An output of a block or transaction, or a stored one (`forms`); its reference script is of a
    * language no newer than `newest` ([[ScriptKind.newest]] of the era, [[ScriptKind.newestKnown]]
    * for a stored output).
    */
  def decode(
      n: Node,
      mode: Address.Mode,
      forms: Forms,
      newest: ScriptKind
  )(using ByteStrings): Either[LedgerDecodeError, TxOut] =
    decode(n, mode, forms, newest, mode.values)

  /** The address policy and the value type are independent when reading at an explicit version. */
  def decode(
      n: Node,
      mode: Address.Mode,
      forms: Forms,
      newest: ScriptKind,
      values: Value.Decoding,
      build: ReferenceBuild = ReferenceBuild.Release11_1
  )(using ByteStrings): Either[LedgerDecodeError, TxOut] =
    n.value match
      case xyz.kd5ujc.scarab.codec.Value.Arr(xs) if forms.arities.contains(xs.size) =>
        for
          a <- CborRead.bytes(xs(0), DecodeField.OutputAddress).flatMap(Address.decode(_, mode))
          v <- Value.decode(xs(1), DecodeField.OutputValue, values, forms.records, build)
          d <-
            if xs.sizeIs == 3 then
              CborRead.bytesN(xs(2), 32, DecodeField.DatumHash).map(Datum.Hash(_))
            else Right(Datum.NoDatum)
        yield TxOut(n.original, a, v, d, None, xs(1).original.size)
      case xyz.kd5ujc.scarab.codec.Value.Map(_)
          if forms.admitsMap && (forms.wideMaps || !CborRead.mapLength64(n)) =>
        for
          f <- CborRead.fields(n, DecodeField.Output, forms.keys)
          a <- f
            .get(0)
            .toRight(LedgerDecodeError.MissingField(DecodeField.Output, DecodeField.Address))
            .flatMap(CborRead.bytes(_, DecodeField.OutputAddress))
            .flatMap(Address.decode(_, mode))
          vn <- f
            .get(1)
            .toRight(LedgerDecodeError.MissingField(DecodeField.Output, DecodeField.Value))
          v <- Value.decode(vn, DecodeField.OutputValue, values, forms.records, build)
          _ <- Either.cond(
            f.keySet.subsetOf(Set(0, 1, 2, 3)),
            (),
            LedgerDecodeError.UnknownFields(DecodeField.Output, f.keySet -- Set(0, 1, 2, 3))
          )
          d <- f.get(2).traverse(datumOption(_, forms != Forms.Stored))
          s <- f.get(3).traverse(Script.decodeWrapped(_, newest))
        yield TxOut(n.original, a, v, d.getOrElse(Datum.NoDatum), s, vn.original.size)
      case _ => Left(LedgerDecodeError.OutputForm(forms, n.value))

  /** `datum_option = [0, hash] / [1, #6.24(bytes .cbor plutus_data)]`. The inline datum is read as
    * Plutus `Data` where the output is read from a block or a transaction (`read`): the reference's
    * `BinaryData` is made by `makeBinaryData`, which decodes the bytes as `Data` at the era's
    * lowest protocol version and refuses them otherwise (`Plutus/Data.hs:217-239`, cardano-ledger
    * f649f975). A stored output was read so when it was taken, and is not read again (#721).
    */
  private def datumOption(n: Node, read: Boolean)(using
      ByteStrings
  ): Either[LedgerDecodeError, Datum] =
    CborRead.arrayN(n, 2, DecodeField.DatumOption).flatMap { xs =>
      CborRead.uint(xs(0), DecodeField.DatumOptionTag).flatMap {
        case t if t == 0 => CborRead.bytesN(xs(1), 32, DecodeField.DatumHash).map(Datum.Hash(_))
        case t if t == 1 =>
          xs(1).value match
            case xyz.kd5ujc.scarab.codec.Value.Tag(g, inner) if g == 24 =>
              CborRead
                .bytes(inner, DecodeField.InlineDatum)
                .flatMap(b =>
                  if read then Data.readBytes(b, DecodeField.InlineDatum).as(Datum.Inline(b))
                  else Right(Datum.Inline(b))
                )
            case _ => Left(LedgerDecodeError.ExpectedTag(DecodeField.InlineDatum, 24, xs(1).value))
        case t => Left(LedgerDecodeError.UnknownTag(DecodeField.DatumOption, t))
      }
    }

  /** An output read from its own bytes, as the stores keep it and as a rule re-reads it: in every
    * form of [[Forms.Stored]].
    */
  def fromBytes(
      raw: Bytes,
      mode: Address.Mode = Address.Mode.Stored
  )(using ByteStrings): Either[LedgerDecodeError, TxOut] =
    DetachedRecords.read(raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.storedOutput)(
      LedgerDecodeError.Syntax(_)
    )(decode(_, mode, Forms.Stored, ScriptKind.newestKnown))

  /** The encoding of an output read again, as an item: framed as it was read when its value is a
    * detached record ([[DetachedRecords]]). Read without the records, such an output is refused or
    * holds its value as an empty indefinite list, which no output read before holds (a value is a
    * coin or a list of two).
    */
  def node(raw: Bytes): Either[LedgerDecodeError, Node] =
    DetachedRecords.read(raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.storedOutput)(
      LedgerDecodeError.Syntax(_)
    )(n => valueAt(n).as(n))

  /** The value of an output's list or map form is not an empty indefinite list. */
  private def valueAt(n: Node): Either[LedgerDecodeError, Unit] =
    val value = n.value match
      case xyz.kd5ujc.scarab.codec.Value.Arr(xs) => xs.lift(1)
      case xyz.kd5ujc.scarab.codec.Value.Map(kvs) =>
        kvs.collectFirst { case (k, v) if k.value == xyz.kd5ujc.scarab.codec.Value.UInt(1) => v }
      case _ => None
    value match
      case Some(v)
          if v.isIndefinite && v.value == xyz.kd5ujc.scarab.codec.Value.Arr(Vector.empty) =>
        Left(LedgerDecodeError.ArrayLength(DecodeField.OutputValue, 2, 0))
      case _ => Right(())

/** `[transaction_id, index]` */
final case class TxIn(id: Bytes, index: BigInt):
  def render: String = s"${id.hex}#$index"

object TxIn:
  /** The transaction id (as bytes, as its hex sorts), then the index: the ledger's `TxIn` order.
    * Sorting a transaction's inputs is on the path of every script purpose (issue 133), so no
    * string is built per comparison.
    */
  given Ordering[TxIn] = (a, b) =>
    val ids = a.id.compareTo(b.id)
    if ids != 0 then ids else a.index.compare(b.index)

  /** `txouts` (`libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:146-158`, cardano-ledger
    * f649f975, the same at 9df9f98c): each output of the transaction `txId` with the input that
    * names it, zipped with `[minBound ..] :: [TxIx]`
    * ([[xyz.kd5ujc.scarab.ledger.state.TxIx.enumerate]]), so an output past index 65,535 has none
    * and is not created.
    */
  def txouts[A](txId: Bytes, outputs: Vector[A]): Vector[(TxIn, A)] =
    xyz.kd5ujc.scarab.ledger.state.TxIx
      .enumerate(outputs)
      .map((out, ix) => TxIn(txId, BigInt(ix.index)) -> out)

  /** `mkCollateralTxIn` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:52-61`,
    * cardano-ledger f649f975, the same at 9df9f98c): the input of the collateral return of the
    * transaction `txId` of `outputCount` outputs, at the index after its last output, or at
    * `maxBound` (65,535) when that index does not fit a `TxIx`.
    */
  def mkCollateralTxIn(txId: Bytes, outputCount: Int): TxIn =
    val ix = xyz.kd5ujc.scarab.ledger.state.TxIx
    TxIn(txId, BigInt(ix.txIxFromIntegral(outputCount).getOrElse(ix.maxBound).index))

  /** `collOuts` (`Babbage/Collateral.hs:43-50`, cardano-ledger f649f975, the same at 9df9f98c): the
    * collateral return, if any, at its input ([[mkCollateralTxIn]]).
    */
  def collOuts[A](txId: Bytes, outputCount: Int, collateralReturn: Option[A]): Option[(TxIn, A)] =
    collateralReturn.map(mkCollateralTxIn(txId, outputCount) -> _)

  /** `decodeRecordNamed` of a transaction id and a `TxIx`, a `Word16` (`newtype TxIx = TxIx {unTxIx
    * :: Word16}`, `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:917-921`,
    * cardano-ledger f649f975): an index past 65535 is refused, as `decodeWord16` refuses it (#720).
    */
  def decode(n: Node)(using ByteStrings): Either[LedgerDecodeError, TxIn] =
    CborRead
      .arrayN(n, 2, DecodeField.Input)
      .flatMap(xs =>
        (
          CborRead.bytesN(xs(0), 32, DecodeField.InputId),
          CborRead
            .uint(xs(1), DecodeField.InputIndex)
            .flatMap(i =>
              Either.cond(
                i <= MaxIndex,
                i,
                LedgerDecodeError.NumberOutOfRange(DecodeField.InputIndex, i, 0, MaxIndex)
              )
            )
        )
          .mapN(TxIn.apply)
      )

  private val MaxIndex = BigInt(0xffff)
