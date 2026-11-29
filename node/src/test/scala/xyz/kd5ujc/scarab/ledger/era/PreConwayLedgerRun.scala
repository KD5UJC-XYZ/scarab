// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Credential as FlatCredential,
  LedgerDefect,
  LedgerFailure,
  PlutusStats,
  PredicateFailure,
  RewardAccount,
  Tx as FlatTx,
  TxEnv
}
import xyz.kd5ujc.scarab.ledger.era.rules.UtxoStateDefect
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Globals,
  Judgment,
  PreConway,
  RuleT,
  contramap,
  ShelleyLedger as FlatLedger,
  ShelleyLedgerEnv,
  ShelleyLedgers as FlatLedgers,
  Sts,
  focus
}
import xyz.kd5ujc.scarab.ledger.state.{ChainAccountState, EraTag, LedgerState}
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator

/** What the suites of Alonzo's and Babbage's LEDGER and LEDGERS on the era types share
  * (`AlonzoLedgerSuite`, `BabbageLedgerSuite`, `PreConwayLedgersBlocksSuite`): the era rules' run
  * in one judgment, the flat rules' runs, and an always-true native script whose hash locks the
  * crafted cases' inputs and names their accounts, so that a crafted transaction is accepted with
  * no key witness.
  */
object PreConwayLedgerRun:
  /** The node's defects the era rules raise: a script with no verdict, a stored output the era
    * cannot read, and the rules' own.
    */
  type Defect = Either[Either[ScriptVerdictUnavailable, UtxoStateDefect], LedgerDefect]

  /** The era rules of `E` judged on the ledger state, the governance state UTXO's PPUP changes and
    * the events told, their failures `R` and events `Ev`.
    */
  final class Run[E <: EraTag, R, Ev]:
    type S = (LedgerState[E], ShelleyGovState[E], Chain[Ev])
    type F[A] = RuleT[R, Defect, S, A]
    import RuleT.given

    given Stateful[F, LedgerState[E]] =
      summon[Stateful[F, S]].focus(Lens[S, LedgerState[E]](_._1)(l => s => (l, s._2, s._3)))
    given Stateful[F, ShelleyGovState[E]] =
      summon[Stateful[F, S]].focus(Lens[S, ShelleyGovState[E]](_._2)(g => s => (s._1, g, s._3)))
    given Tell[F, Chain[Ev]] = new Tell[F, Chain[Ev]]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(l: Chain[Ev]): F[Unit] = summon[Stateful[F, S]].modify((u, g, e) => (u, g, e ++ l))
    given Raise[F, ScriptVerdictUnavailable] =
      summon[Raise[F, Defect]].contramap(e => Left(Left(e)))
    given Raise[F, UtxoStateDefect] = summon[Raise[F, Defect]].contramap(e => Left(Right(e)))
    given Raise[F, LedgerDefect] = summon[Raise[F, Defect]].contramap(Right(_))

    /** The flat rule's evaluator, answering in `F`. */
    def evaluating(evaluator: ScriptEvaluator[Id]): ScriptEvaluator[F] =
      request => Monad[F].unit.map(_ => evaluator.evaluate(request))

    /** `program` at the root from `start` under `policy`: a defect, the failures in the reference's
      * order, or the state after.
      */
    def judge(globals: Globals, start: S, policy: RuleT.Policy)(
        program: F[Unit]
    ): Either[Defect, Either[NonEmptyChain[R], S]] =
      Judgment.judge(program, policy)(globals, start).map(_.map(_._1))

  private type G[E <: EraTag] =
    RuleT.Judged[PredicateFailure, LedgerFailure, Counted[LedgerState[E]]]

  /** The flat LEDGER (`rules.ShelleyLedger`) at the root on `tx`, every failure recorded. */
  def flatLedger[E <: EraTag](
      globals: Globals,
      ctx: TxEnv,
      account: ChainAccountState,
      state: LedgerState[E],
      tx: FlatTx
  )(using
      PreConway[E]
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[LedgerState[E]], Unit] =
    import RuleT.given
    FlatLedger
      .sts[E]
      .transition[G[E]](ShelleyLedgerEnv(ctx, account), tx)
      .judge(RuleT.Policy.Accumulate, globals, Counted(state, PlutusStats.zero))

  /** The flat LEDGERS (`rules.ShelleyLedgers`) on `txs`: the first failure of the first refused
    * transaction, raised as its refusal, or the state after.
    */
  def flatLedgers[E <: EraTag](
      globals: Globals,
      ctx: TxEnv,
      account: ChainAccountState,
      state: LedgerState[E],
      txs: Vector[FlatTx]
  )(using PreConway[E]): Either[LedgerFailure, Counted[LedgerState[E]]] =
    Sts(FlatLedgers.sts[E])(
      globals,
      ShelleyLedgerEnv(ctx, account),
      Counted(state, PlutusStats.zero),
      txs
    )

  // ---- an always-true native script, for crafted transactions with no key witness

  /** `RequireAllOf []` (`[1, []]`), which holds whatever signs. */
  val alwaysScript: Bytes =
    Cbor
      .encode(
        CborValue.Arr(
          Vector(
            xyz.kd5ujc.scarab.codec.Node(CborValue.UInt(1), Bytes.empty),
            xyz.kd5ujc.scarab.codec.Node(CborValue.Arr(Vector.empty), Bytes.empty)
          )
        ),
        Cbor.Limits.Unbounded
      )
      .fold(e => munit.Assertions.fail(s"$e"), identity)

  /** Its hash, of the native script's language tag `0` and its bytes. */
  val alwaysHash: Bytes = Blake2b.hash224.hash(Bytes(Vector(0.toByte)) ++ alwaysScript)

  /** The enterprise address the script locks, on `network`. */
  def alwaysAddress(network: Int): Address =
    Address
      .decode(Bytes(Vector((0x70 | network).toByte)) ++ alwaysHash)
      .fold(e => munit.Assertions.fail(s"$e"), identity)

  /** The account of the always-true script on `network`, which [[alwaysScript]] witnesses. */
  def scriptAccount(network: Int): RewardAccount =
    RewardAccount(network, FlatCredential.Script(alwaysHash))
