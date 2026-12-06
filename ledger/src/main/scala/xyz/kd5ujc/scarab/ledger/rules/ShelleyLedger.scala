// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.mtl.{Ask, Raise, Stateful}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.{Certificate, LedgerFailure, PredicateFailure, Purpose, Tx, TxEnv}
import xyz.kd5ujc.scarab.ledger.state.{Withdrawals as _, *}

// LEDGER, LEDGERS and BBODY for the eras before Conway (`Shelley/Rules/Ledger.hs`, `Ledgers.hs`,
// `Bbody.hs`, with `Alonzo/Rules/Ledger.hs`, `Bbody.hs`), on the ledger state counted with the
// node's phase-2 counters ([[Counted]]).

/** `LedgerEnv` (`Shelley/Rules/Ledger.hs`): the block-level context of a transaction (slot, epoch,
  * the position in the block, the evaluator and the clock, `TxEnv`) and the chain account
  * (`esChainAccountState`), which the MIR certificates draw on.
  */
final case class ShelleyLedgerEnv(ctx: TxEnv, account: ChainAccountState)

/** LEDGER (`Shelley/Rules/Ledger.hs:300`, `ledgerTransition`, and `Alonzo/Rules/Ledger.hs:111`,
  * cardano-ledger `f649f975`): for a transaction whose scripts pass (phase-2 valid; every one
  * before Alonzo) the withdrawals are checked against the accounts
  * (`testIncompleteAndMissingWithdrawals`, `Shelley/Rules/Ledger.hs:343-361`, each failure
  * recorded) and drained, and the certificates run (DELEGS); then, for every transaction, UTXOW.
  * DELEGS and UTXOW always run (`trans`). The environment of UTXOW holds the certificate state
  * *before* the transaction, which is what its refunds and the genesis delegates it checks
  * signatures of come from. A transaction that failed phase 2 only collects its collateral (UTXOW).
  */
object ShelleyLedger:
  def sts[E <: EraTag](using
      pre: PreConway[E]
  ): JudgedSts[ShelleyLedgerEnv, Counted[LedgerState[E]], Tx, PredicateFailure, LedgerFailure] =
    new JudgedSts[ShelleyLedgerEnv, Counted[LedgerState[E]], Tx, PredicateFailure, LedgerFailure]:
      private val certs: monocle.Lens[Counted[LedgerState[E]], ShelleyCertState] =
        Counted.state[LedgerState[E]].andThen(pre.cert)

      private given Embed[ShelleyCertState, Counted[LedgerState[E]], LedgerFailure, LedgerFailure] =
        Embed(certs, identity)

      private given Embed[Counted[UTxOState[E]], Counted[
        LedgerState[E]
      ], LedgerFailure, LedgerFailure] =
        Embed(Counted.utxoOfEra[E], identity)

      def transition[F[_]: Monad](env: ShelleyLedgerEnv, tx: Tx)(using
          ask: Ask[F, Globals],
          st: Stateful[F, Counted[LedgerState[E]]],
          raise: Raise[F, LedgerFailure],
          judge: Judge[F, PredicateFailure]
      ): F[Unit] =
        val ctx = env.ctx
        val id = tx.body.id
        for
          before <- st.get
          pp = pre.curPParams.get(before.state.utxo)
          certBefore = pre.cert.get(before.state)
          utxo = before.state.utxo.utxo.utxo
          _ <-
            if !tx.isValid then Monad[F].unit
            else
              for
                globals <- Sts.globals[F]
                view <- Refuse.vocab[F, Withdrawals.View](
                  Withdrawals.viewOf(
                    ShelleyCertLens.states.get(certBefore),
                    tx.body.withdrawals,
                    globals.networkId.wire
                  )(_.balance.toBigInt)
                )
                _ <- Withdrawals.record[F](view)
                drained <- Refuse.vocab[F, ShelleyCertState](
                  Purpose
                    .sortedWithdrawals(tx.body)
                    .traverse((a, _) => Convert.credential[Staking](a.credential))
                    .map(ShelleyCertOps.drain(certBefore, _))
                )
                _ <- st.modify(certs.replace(drained))
                _ <- JudgedSts.trans[F, DelegsEnv, ShelleyCertState, Counted[
                  LedgerState[E]
                ], Vector[Certificate], PredicateFailure, LedgerFailure, LedgerFailure](
                  ShelleyDelegs,
                  DelegsEnv(ctx, pp, id, env.account),
                  tx.body.certificates
                )
              yield ()
          _ <- JudgedSts.trans[F, UtxoEnv[ShelleyCertState], Counted[
            UTxOState[E]
          ], Counted[LedgerState[E]], StAnnTx, PredicateFailure, LedgerFailure, LedgerFailure](
            ShelleyUtxow.sts[E],
            UtxoEnv(ctx, pp, certBefore),
            StAnnTx(tx, utxo)
          )
        yield ()

/** LEDGERS (`Shelley/Rules/Ledgers.hs`): the transactions of a block, in order, each by LEDGER with
  * its position in the block. The block's verdict is its first failure, so a transaction's rules
  * run to their first failure ([[Judge.raising]]), raised as the transaction's.
  */
object ShelleyLedgers:
  def sts[E <: EraTag](using
      PreConway[E]
  ): Sts[ShelleyLedgerEnv, Counted[LedgerState[E]], Vector[Tx], LedgerFailure] =
    new Sts[ShelleyLedgerEnv, Counted[LedgerState[E]], Vector[Tx], LedgerFailure]:
      def transition[F[_]: Monad](env: ShelleyLedgerEnv, txs: Vector[Tx])(using
          ask: Ask[F, Globals],
          st: Stateful[F, Counted[LedgerState[E]]],
          raise: Raise[F, LedgerFailure]
      ): F[Unit] =
        TxIx.enumerate(txs).traverse_ { (tx, ix) =>
          ShelleyLedger
            .sts[E]
            .transition[F](env.copy(ctx = env.ctx.copy(txIndex = ix.index)), tx)(using
              summon[Monad[F]],
              ask,
              st,
              raise,
              Judge.raising[F, PredicateFailure, LedgerFailure](
                LedgerFailure.Rejected(tx.body.id, _)
              )
            )
        }
