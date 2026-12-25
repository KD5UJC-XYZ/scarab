// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.syntax.all.*
import java.io.BufferedInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.zip.GZIPInputStream
import scala.util.Using
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value}
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  KesParameters,
  LedgerGlobals,
  ProtocolParams,
  SystemStart,
  TestLedger,
  TxIn,
  TxOut,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.mempack.{MemPack, TxOutMemPack}
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  Conway,
  LedgerState,
  Network,
  NonZero,
  PositiveUnitInterval,
  ProtVer,
  ShelleyBasedEra,
  UtxoTables,
  Word64
}
import xyz.kd5ujc.scarab.models.runtime.DecodeError
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, HaskellStateCodecs, Params, Versions}

/** The LEDGER transitions of the Dugite conformance archive (`fixtures/dugite-conway`), read with
  * the storage module's codecs of the reference's states. The outputs of a dumped state are MemPack
  * bytes in a CBOR map, not the CBOR a snapshot holds, so they are read apart.
  */
object DugiteVectors:
  private val Archive = Path.of("fixtures/dugite-conway/ledger-vectors-pv11.tar.gz")
  private val Prefix = "conformance_dump_"

  /** One transition's dumps, as the archive holds them. */
  final case class Dumped(
      name: String,
      env: Bytes,
      state: Bytes,
      transaction: Bytes,
      after: Option[Bytes]
  )

  /** LEDGER's environment of a transition. */
  final case class Env(
      slot: BigInt,
      epoch: Option[BigInt],
      index: BigInt,
      params: ProtocolParams,
      treasury: BigInt,
      reserves: BigInt
  )

  /** A transition; `transaction` is its own bytes, not read here. */
  final case class Transition(
      name: String,
      env: Env,
      state: LedgerState[Conway],
      transaction: Bytes,
      after: Option[LedgerState[Conway]]
  )

  enum Unread:
    case Cbor(cause: xyz.kd5ujc.scarab.codec.Cbor.Error)
    case State(cause: DecodeError)
    case Output(cause: MemPack.Failure)

    /** The dump has another shape than the reference's encoding of `part`. */
    case Shape(part: Part)

  enum Part:
    case Environment, Epoch, Account, Number, LedgerState, UtxoState, Outputs, OutputKey,
      OutputValue

  /** The `Globals` of the reference's Imp tests (shelley testlib `ImpTest.hs:821-831`,
    * cardano-ledger a88b60bd): slots of a second in epochs of 4,320, `k` = 108 and `f` = 1/5.
    */
  val globals: Globals =
    val start = Instant.parse("2017-09-23T21:44:51Z")
    val k = 108L
    val epochLength = 4320L
    val coefficient = Rational(1, 5)
    Globals(
      LedgerGlobals(
        maxSupply = BigInt("45000000000000000"),
        epochLength = BigInt(epochLength),
        activeSlotsCoeff = coefficient,
        network = Network.Testnet,
        systemStart = SystemStart(start),
        stabilityWindow = BigInt(k) * 3 * 5,
        alonzo = TestLedger.alonzoUpgrade,
        kes = KesParameters.Mainnet
      ),
      EpochGeometry(
        systemStart = start,
        slotLengthMillis = 1000L,
        epochLength = Word64.fromUnsigned(epochLength),
        securityParam = NonZero.from(Word64.fromUnsigned(k)).fold(e => sys.error(s"$e"), identity),
        activeSlotsCoeff =
          PositiveUnitInterval.fromRational(coefficient).fold(e => sys.error(s"$e"), identity)
      )
    )

  /** Every LEDGER transition of the archive, by its number. */
  def dumps(): Vector[Dumped] =
    val files = Using.resource(
      new GZIPInputStream(new BufferedInputStream(Files.newInputStream(Archive)))
    )(in => entries(in.readAllBytes()))
    val byCase = files
      .collect {
        case (Array("LEDGER", name, file), bytes) if file.startsWith(Prefix) =>
          (name, file.stripPrefix(Prefix).stripSuffix(".cbor"), bytes)
      }
      .groupBy(_._1)
    byCase.toVector.sortBy(_._1.stripPrefix("test_").toInt).map { (name, parts) =>
      val of = parts.map((_, part, bytes) => part -> bytes).toMap
      Dumped(name, of("env"), of("st"), of("sig"), of.get("st_out"))
    }

  /** The regular files of a ustar archive, each path by its segments. */
  private def entries(tar: Array[Byte]): Vector[(Array[String], Bytes)] =
    val block = 512
    def text(at: Int, length: Int): String =
      new String(tar.slice(at, at + length).takeWhile(_ != 0), StandardCharsets.US_ASCII).trim
    Vector
      .unfold(0) { at =>
        Option.when(at + block <= tar.length && tar(at) != 0) {
          val size = Integer.parseInt(text(at + 124, 12), 8)
          val directory = text(at + 345, 155)
          val name = text(at, 100)
          val path = if directory.isEmpty then name else s"$directory/$name"
          val regular = tar(at + 156) == '0' || tar(at + 156) == 0
          val data = Bytes.wrap(tar.slice(at + block, at + block + size))
          val next = at + block + (size + block - 1) / block * block
          (Option.when(regular)(path.split('/') -> data), next)
        }
      }
      .flatten

  def read(d: Dumped): Either[Unread, Transition] =
    for
      env <- environment(d.env)
      before <- ledgerState(d.state)
      after <- d.after.traverse(ledgerState)
    yield Transition(d.name, env, before, d.transaction, after)

  private def cbor(bytes: Bytes): Either[Unread, Node] =
    Cbor.decode(bytes, HaskellState.limits).leftMap(Unread.Cbor(_))

  private def number(node: Node): Either[Unread, BigInt] = node.value match
    case Value.UInt(n) => Right(n)
    case _             => Left(Unread.Shape(Part.Number))

  private def environment(bytes: Bytes): Either[Unread, Env] =
    cbor(bytes).flatMap(_.value match
      case Value.Arr(Vector(slot, epoch, index, params, account)) =>
        for
          s <- number(slot)
          e <- epoch.value match
            case Value.Arr(items) if items.size <= 1 => items.headOption.traverse(number)
            case _                                   => Left(Unread.Shape(Part.Epoch))
          i <- number(index)
          pp <- Params
            .codec(ShelleyBasedEra.SConway)
            .decodeBytes(params.original, HaskellState.limits)
            .leftMap(Unread.State(_))
          (treasury, reserves) <- account.value match
            case Value.Arr(Vector(t, r)) => (number(t), number(r)).tupled
            case _                       => Left(Unread.Shape(Part.Account))
        yield Env(s, e, i, pp, treasury, reserves)
      case _ => Left(Unread.Shape(Part.Environment)))

  private def output(key: Node, value: Node): Either[Unread, (TxIn, TxOut)] =
    given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
    for
      in <- key.value match
        case Value.ByteString(b) if b.size == 34 =>
          b.littleEndian(32, 2)
            .map(ix => TxIn(b.slice(0, 32).compact, BigInt(ix)))
            .toRight(Unread.Shape(Part.OutputKey))
        case _ => Left(Unread.Shape(Part.OutputKey))
      out <- value.value match
        case Value.ByteString(b) => TxOutMemPack.decode[Conway](b).leftMap(Unread.Output(_))
        case _                   => Left(Unread.Shape(Part.OutputValue))
    yield in -> out

  /** A `LedgerState` whose outputs are MemPack: read as the state of no outputs, with them put
    * back.
    */
  private def ledgerState(bytes: Bytes): Either[Unread, LedgerState[Conway]] =
    given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)
    def array(items: Vector[Bytes]): Bytes =
      Bytes((0x80 + items.size).toByte +: items.flatMap(_.toArray))
    val noOutputs = Bytes(Vector(0xa0.toByte))
    for
      root <- cbor(bytes)
      (cert, utxo) <- root.value match
        case Value.Arr(Vector(c, u)) => Right((c, u))
        case _                       => Left(Unread.Shape(Part.LedgerState))
      (outputs, rest) <- utxo.value match
        case Value.Arr(outs +: others) if others.size == 5 => Right((outs, others))
        case _                                             => Left(Unread.Shape(Part.UtxoState))
      held <- outputs.value match
        case Value.Map(pairs) => pairs.traverse(output)
        case _                => Left(Unread.Shape(Part.Outputs))
      ls <- HaskellStateCodecs
        .ledgerState[Conway]
        .decodeBytes(
          array(Vector(cert.original, array(noOutputs +: rest.map(_.original)))),
          HaskellState.limits
        )
        .leftMap(Unread.State(_))
    yield ls.copy(utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(held.toMap))))
