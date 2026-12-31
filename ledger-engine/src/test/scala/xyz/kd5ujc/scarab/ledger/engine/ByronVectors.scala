// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.syntax.all.*
import io.circe.{Decoder, HCursor, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Value}
import xyz.kd5ujc.scarab.ledger.{ByronDelegation, ByronGenesis, CborRead, TxIn}
import xyz.kd5ujc.scarab.ledger.byron.{
  AppVersion,
  ByronCert,
  ByronLedger,
  ByronLedgerState,
  ByronOut,
  ByronParams,
  ByronVersion,
  DelegationState,
  ProtocolProposal,
  ScheduledDelegation,
  SoftforkRule,
  SoftwareProposal,
  TxFeePolicy,
  UpdateState
}

/** `fixtures/reference/byron-mempool-payload`: what the released Byron ledger answers on payloads
  * submitted to the mempool (oracle `scripts/oracle/byron-mempool-payload`).
  */
object ByronVectors:
  /** The parts of a state a case may change, each present if it did. */
  final case class After(
      utxo: Option[Map[TxIn, ByronOut]],
      delegation: Option[DelegationState],
      update: Option[UpdateState]
  ):
    def on(state: ByronLedgerState): ByronLedgerState =
      state.copy(
        utxo = utxo.getOrElse(state.utxo),
        delegation = delegation.getOrElse(state.delegation),
        update = update.getOrElse(state.update)
      )

  /** The reference's answer: the constructor of the rule's error for a refusal. */
  enum Answer:
    case Malformed
    case Refused(canonical: Bytes, id: Bytes, error: String)
    case Accepted(canonical: Bytes, id: Bytes, after: After)

  final case class Case(
      name: String,
      from: Option[String],
      slot: BigInt,
      payload: Bytes,
      answer: Answer
  )

  /** The payload of the case `of` with one CBOR head longer: the first `before` and the last
    * `after` bytes as they were, `between` instead of the rest. `sameAsOf` tells whether its
    * canonical bytes are the case's, and is absent where the reference does not read it.
    */
  final case class Widened(
      of: String,
      head: Int,
      before: Int,
      after: Int,
      between: Bytes,
      sameAsOf: Option[Boolean]
  ):
    def payload(original: Bytes): Bytes =
      original.take(before) ++ between ++ original.drop(original.size - after)

  private given Decoder[Bytes] = Decoder.decodeString.emap(Bytes.fromHex(_).leftMap(_.toString))

  private def record[A](raw: Bytes)(
      decode: xyz.kd5ujc.scarab.codec.Node => Either[
        xyz.kd5ujc.scarab.ledger.LedgerDecodeError,
        A
      ]
  ): Either[xyz.kd5ujc.scarab.ledger.LedgerDecodeError, A] =
    CborRead.decode(raw).flatMap(decode)

  private def list(n: Node): Option[Vector[Node]] = n.value match
    case Value.Arr(xs) => Some(xs)
    case _             => None

  private def whole(n: Node): Option[BigInt] = n.value match
    case Value.UInt(v)                         => Some(v)
    case Value.Tag(number, big) if number == 2 => string(big).map(raw => BigInt(1, raw.toArray))
    case _                                     => None

  /** A fee's coefficients are `Nano`s, which have a sign. */
  private def signed(n: Node): Option[BigInt] = n.value match
    case Value.NInt(v) => Some(v)
    case Value.Tag(number, big) if number == 3 =>
      string(big).map(raw => -1 - BigInt(1, raw.toArray))
    case _ => whole(n)

  private def string(n: Node): Option[Bytes] = n.value match
    case Value.ByteString(raw) => Some(raw)
    case _                     => None

  private def read(raw: Bytes): Option[Node] = CborRead.decode(raw).toOption

  /** The list in the byte string under tag 24. */
  private def nested(n: Node): Option[Vector[Node]] = n.value match
    case Value.Tag(number, inner) if number == 24 => string(inner).flatMap(read).flatMap(list)
    case _                                        => None

  /** The parameters in the encoding of an update that sets every one, field by field in the order
    * the oracle's `parametersJson` gives them: not by the update's own reader, which these check.
    */
  private def parameters(encoded: Node): Option[ByronParams] =
    for
      fields <- list(encoded).filter(_.size == 14)
      set <- fields.traverse(list(_).collect { case Vector(x) => x })
      n = (i: Int) => set.lift(i).flatMap(whole)
      softfork <- list(set(11)).flatMap(_.traverse(whole))
      fee <- list(set(12)).flatMap(_.lift(1)).flatMap(nested).flatMap(_.traverse(signed))
      rule <- softfork match
        case Vector(init, min, decrement) => Some(SoftforkRule(init, min, decrement))
        case _                            => None
      policy <- fee match
        case Vector(summand, multiplier) => Some(TxFeePolicy(summand, multiplier))
        case _                           => None
      params <- (n(0), n(1), n(2), n(3), n(4), n(5), n(6), n(7), n(8), n(9), n(10), n(13)).mapN(
        (script, slot, block, header, tx, proposal, mpc, heavy, vote, propose, ttl, unlock) =>
          ByronParams(
            scriptVersion = script,
            slotDurationMs = slot,
            maxBlockSize = block,
            maxHeaderSize = header,
            maxTxSize = tx,
            maxProposalSize = proposal,
            mpcThd = mpc,
            heavyDelThd = heavy,
            updateVoteThd = vote,
            updateProposalThd = propose,
            updateProposalTtl = ttl,
            softforkRule = rule,
            txFeePolicy = policy,
            unlockStakeEpoch = unlock
          )
      )
    yield params

  private given Decoder[ByronParams] = Decoder[Bytes].emap(raw =>
    read(raw).flatMap(parameters).toRight(s"not the parameters: ${raw.hex}")
  )

  /** The id of the first output that the block payment `[transaction, witnesses]` spends. */
  def firstSpent(payment: Bytes): Option[Bytes] =
    for
      aux <- read(payment).flatMap(list)
      tx <- aux.headOption.flatMap(list)
      input <- tx.headOption.flatMap(list).flatMap(_.headOption).flatMap(list)
      reference <- input.lift(1).flatMap(nested)
      id <- reference.headOption.flatMap(string)
    yield id

  private given Decoder[ByronVersion] =
    Decoder[(BigInt, BigInt, BigInt)].emap(ByronVersion.from(_, _, _).leftMap(_.message))

  private given Decoder[(TxIn, ByronOut)] = Decoder.instance(c =>
    (c.get[Bytes]("id"), c.get[BigInt]("index"), c.get[Bytes]("address"), c.get[BigInt]("value"))
      .mapN((id, index, address, value) => TxIn(id, index) -> ByronOut(address, value))
  )

  private given Decoder[DelegationState] = Decoder.instance(c =>
    (
      c.get[Vector[(BigInt, Bytes, Bytes)]]("scheduled"),
      c.get[Vector[(BigInt, Bytes)]]("keyEpochs"),
      c.get[Vector[(Bytes, Bytes)]]("map"),
      c.get[Vector[(Bytes, BigInt)]]("slots")
    ).mapN((scheduled, epochs, delegates, slots) =>
      DelegationState(
        scheduled.map(ScheduledDelegation(_, _, _)),
        epochs.toSet,
        delegates.toMap,
        slots.toMap
      )
    )
  )

  private def metadata(c: HCursor): Decoder.Result[Map[String, Bytes]] =
    c.get[Vector[Json]]("metadata")
      .flatMap(
        _.traverse(j => (j.hcursor.get[String]("tag"), j.hcursor.get[Bytes]("hash")).tupled)
      )
      .map(_.toMap)

  private given Decoder[(String, AppVersion)] = Decoder.instance(c =>
    (c.get[String]("name"), c.get[BigInt]("number"), c.get[BigInt]("slot"), metadata(c))
      .mapN((name, number, slot, tags) => name -> AppVersion(number, slot, tags))
  )

  private given Decoder[(Bytes, ProtocolProposal)] = Decoder.instance(c =>
    (c.get[Bytes]("id"), c.get[ByronVersion]("version"), c.get[ByronParams]("parameters"))
      .mapN((id, version, params) => id -> ProtocolProposal(version, params))
  )

  private given Decoder[(Bytes, SoftwareProposal)] = Decoder.instance(c =>
    (c.get[Bytes]("id"), c.get[String]("name"), c.get[BigInt]("number"), metadata(c))
      .mapN((id, name, number, tags) => id -> SoftwareProposal(name, number, tags))
  )

  private given Decoder[UpdateState] = Decoder.instance(c =>
    for
      version <- c.get[ByronVersion]("adoptedVersion")
      params <- c.get[ByronParams]("adoptedParameters")
      // no payload makes either, so the fixture has none
      _ <- c.get[Vector[Json]]("candidates").ensure(unexpected(c, "candidates"))(_.isEmpty)
      _ <- c.get[Int]("endorsements").ensure(unexpected(c, "endorsements"))(_ == 0)
      applications <- c.get[Vector[(String, AppVersion)]]("applications")
      protocol <- c.get[Vector[(Bytes, ProtocolProposal)]]("protocol")
      software <- c.get[Vector[(Bytes, SoftwareProposal)]]("software")
      confirmed <- c.get[Vector[(Bytes, BigInt)]]("confirmed")
      votes <- c.get[Vector[(Bytes, Set[Bytes])]]("votes")
      registered <- c.get[Vector[(Bytes, BigInt)]]("registered")
    yield UpdateState(
      version,
      params,
      Vector.empty,
      applications.toMap,
      protocol.toMap,
      software.toMap,
      confirmed.toMap,
      votes.toMap,
      Set.empty,
      registered.toMap
    )
  )

  private def unexpected(c: HCursor, field: String) =
    io.circe.DecodingFailure(s"$field are not read", c.downField(field).history)

  private given Decoder[After] = Decoder.instance(c =>
    (
      c.get[Option[Vector[(TxIn, ByronOut)]]]("utxo").map(_.map(_.toMap)),
      c.get[Option[DelegationState]]("delegation"),
      c.get[Option[UpdateState]]("update")
    ).mapN(After(_, _, _))
  )

  private given Decoder[Answer] = Decoder.instance { c =>
    def read[A](last: Decoder.Result[A])(answer: (Bytes, Bytes, A) => Answer) =
      (c.get[Bytes]("canonical"), c.get[Bytes]("id"), last).mapN(answer)
    if c.downField("malformed").succeeded then Right(Answer.Malformed)
    else if c.downField("refused").succeeded then
      read(c.get[String]("refused"))(Answer.Refused(_, _, _))
    else read(c.get[After]("after"))(Answer.Accepted(_, _, _))
  }

  private given Decoder[Case] = Decoder.instance(c =>
    (
      c.get[String]("name"),
      c.get[Option[String]]("from"),
      c.get[BigInt]("slot"),
      c.get[Bytes]("payload"),
      c.as[Answer]
    ).mapN(Case(_, _, _, _, _))
  )

  private given Decoder[Widened] = Decoder.instance(c =>
    (
      c.get[String]("of"),
      c.get[Int]("head"),
      c.get[Int]("before"),
      c.get[Int]("after"),
      c.get[Bytes]("between"),
      c.get[Option[Boolean]]("sameAsOf")
    ).mapN(Widened(_, _, _, _, _, _))
  )

  /** `fixtures/reference/byron-block-payment`: a block's payment in other encodings, the outputs
    * before it and after every encoding the reference reads.
    */
  final case class BlockPayments(
      funds: Map[TxIn, ByronOut],
      after: Map[TxIn, ByronOut],
      cases: Vector[BlockPayment]
  )

  /** `spend` is a later payment that names the first output by the hash of the bytes received; it
    * is absent where the reference's decoder refuses the payment.
    */
  final case class BlockPayment(name: String, tx: Bytes, spend: Option[Bytes])

  private def orThrow[A](result: Either[Any, A]): A =
    result.fold(e => throw new AssertionError(e.toString), identity)

  private def linesOf(corpus: String): Vector[HCursor] =
    Files
      .readString(Path.of("fixtures/reference", corpus, "cases.jsonl"))
      .linesIterator
      .map(l => orThrow(parser.parse(l)).hcursor)
      .toVector

  private val lines: Vector[HCursor] = linesOf("byron-mempool-payload")

  val blockPayments: BlockPayments =
    val read = linesOf("byron-block-payment")
    def outputs(field: String) =
      orThrow(read.head.get[Vector[(TxIn, ByronOut)]](field)).toMap
    BlockPayments(
      outputs("funds"),
      outputs("after"),
      read.tail.map(c =>
        BlockPayment(
          orThrow(c.get[String]("name")),
          orThrow(c.get[Bytes]("tx")),
          c.downField("spentByReceived").success.map(p => orThrow(p.get[Bytes]("tx")))
        )
      )
    )

  private def all[A: Decoder](kind: String): Vector[A] =
    lines.filter(_.downField(kind).succeeded).map(c => orThrow(c.get[A](kind)))

  private val network: HCursor = all[Json]("genesis").head.hcursor

  /** The state the reference makes of the genesis. */
  val origin: After = orThrow(network.get[After]("state"))

  /** The state made by hand, of the greatest versions. */
  val greatest: After = all[After]("greatest").head

  val cases: Vector[Case] = all[Case]("case")
  val widened: Vector[Widened] = all[Widened]("widened")

  /** The genesis, with every one of its outputs at an address, a redeem address too. */
  val genesis: ByronGenesis =
    val certificates =
      orThrow(network.get[Vector[Bytes]]("certificates")).map(c =>
        orThrow(record(c)(ByronCert.decode))
      )
    ByronGenesis(
      Bytes.fromArray(new Array[Byte](32)),
      orThrow(network.get[Vector[Bytes]]("genesisKeys")).sorted,
      certificates.map(c => ByronDelegation(c.epoch, c.issuer, c.delegate, c.signature)),
      0,
      origin.utxo.toVector.flatten.map((_, o) => o.address -> o.value),
      orThrow(network.get[ByronParams]("parameters")),
      orThrow(network.get[BigInt]("k")),
      orThrow(network.get[Long]("protocolMagic")),
      Vector.empty
    )

  val config: ByronLedger.Config = ByronLedger.Config(genesis, requiresNetworkMagic = true)
