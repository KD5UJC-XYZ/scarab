// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.data.NonEmptyChain
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  LedgerFailure,
  Mismatch,
  PlutusStats,
  PredicateFailure,
  TxEnv,
  UtxoFailure
}
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Judgment,
  PreConway,
  ShelleyLedger,
  ShelleyLedgerEnv
}
import xyz.kd5ujc.scarab.ledger.state.{ChainAccountState, EraTag, LedgerState}
import xyz.kd5ujc.scarab.protocol.Era

/** The flat mempool of the eras from Shelley to Babbage as the node ran it before the pool ran the
  * era rules (#85, stage 5, slice 12), for the suites that hold the era pool to it: the era's first
  * measure on the flat transaction (the size alone before Alonzo, `Capacity.phase1` from it), then
  * the flat LEDGER (`rules.ShelleyLedger`) at the environment of the slot after the tip, the
  * transaction as submitted (a local client's), every check or, reapplied, the static ones skipped.
  */
object FlatPool:
  /** A flat judgment's answer: the flat failures, a failure that is no refusal, or the state. */
  type Answer[E <: EraTag] =
    Either[Either[NonEmptyChain[PredicateFailure], LedgerFailure], LedgerState[E]]

  def admit[E <: EraTag](
      raw: Bytes,
      era: Era,
      env: MempoolEnv,
      base: PoolLedger,
      account: ChainAccountState,
      state: LedgerState[E],
      tipSlot: BigInt,
      validation: TxEnv.Validation = TxEnv.Validation.All
  )(using pre: PreConway[E]): Answer[E] =
    val tx = MempoolState
      .parseIn(raw, era)
      .fold(r => munit.Assertions.fail(s"the flat decoders refuse it: ${r.message}"), _.tx)
    val params = base.params
    val measured = Capacity.Shape.of(era) match
      case Capacity.Shape.Bytes =>
        Either.cond(
          tx.size <= params.maxTxSize,
          (),
          NonEmptyChain.one(
            PredicateFailure.utxo(
              UtxoFailure.MaxTxSize(Mismatch(BigInt(tx.size), params.maxTxSize))
            )
          )
        )
      case Capacity.Shape.Alonzo | Capacity.Shape.Conway =>
        Capacity.phase1(tx, params).bimap(NonEmptyChain.fromNonEmptyList, _ => ())
    for
      _ <- measured.leftMap(Left(_))
      after <- Judgment
        .run(ShelleyLedger.sts[E](using pre), Judgment.Policy.Accumulate)(
          env.rules,
          ShelleyLedgerEnv(env.txEnv(tipSlot, base).copy(validation = validation), account),
          Counted(state, PlutusStats.zero),
          tx
        )
        .leftMap(Right(_))
        .flatMap(_.leftMap(Left(_)))
    yield after.state

  /** The ledger state of the pool's ledger after its transactions, before Conway. */
  def stateOf(pool: MempoolState): Option[Any] = pool.current match
    case Right(l: EarlierPoolLedger[?]) => Some(l.ls)
    case _                              => None
