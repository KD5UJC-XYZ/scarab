// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.{Functor, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.Tell
import xyz.kd5ujc.scarab.ledger.era.TxCert
import xyz.kd5ujc.scarab.ledger.era.rules.{CERTS, CertsEnv, CertsEvent, CertsPredFailure}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judgment, RuleT}
import xyz.kd5ujc.scarab.ledger.state.{CertState, Conway}

/** The judgment of Conway's era rules the ledger-rules report runs besides MEMPOOL
  * ([[xyz.kd5ujc.scarab.ledger.era.rules.ConwayMempoolRun]]) and LEDGER
  * ([[xyz.kd5ujc.scarab.ledger.era.rules.ConwayLedgerRun]]): CERTS on a transaction's certificates
  * ([[certs]]), in one judgment with every failure accumulated (`RuleT.Policy.Accumulate`) and its
  * events discarded, as the reference's `applySTSOptsEither` with `EPDiscard` runs a rule.
  */
object LedgerRulesEra:
  /** A judgment's outcome: a defect, the failures in the reference's order, or the state after. */
  type Judged[D, Rec, S] = Either[D, Either[NonEmptyChain[Rec], S]]

  private object Certificates:
    type F[A] = RuleT[CertsPredFailure[Conway], LedgerDefect, CertState[Conway], A]
    import RuleT.given

    given Tell[F, Chain[CertsEvent[Conway]]] = new Tell[F, Chain[CertsEvent[Conway]]]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(events: Chain[CertsEvent[Conway]]): F[Unit] = Monad[F].unit

  /** CERTS (`CERTS.conwayCertsTransition`, `Conway/Rules/Certs.hs:203-246`, cardano-ledger
    * f649f975) on `certificates` from `state`, at the root.
    */
  def certs(
      globals: Globals,
      env: CertsEnv[Conway],
      state: CertState[Conway],
      certificates: Vector[TxCert[Conway]]
  ): Judged[LedgerDefect, CertsPredFailure[Conway], CertState[Conway]] =
    import Certificates.{*, given}
    import RuleT.given
    Judgment
      .judge(
        CERTS.conwayCertsTransition[Conway, Nothing, F](env, certificates),
        RuleT.Policy.Accumulate
      )(globals, state)
      .map(_.map(_._1))
