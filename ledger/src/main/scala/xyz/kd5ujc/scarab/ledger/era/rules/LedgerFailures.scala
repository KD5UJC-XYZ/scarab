// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.data.{NonEmptyList, NonEmptyMap}
import xyz.kd5ujc.scarab.ledger.MempoolProblem
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  Allegra,
  Alonzo,
  Babbage,
  Coin,
  Conway,
  Dijkstra,
  EraTag,
  KeyHash,
  Mary,
  Shelley,
  Staking
}
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

// The failures and events of LEDGER and LEDGERS as the reference declares them (cardano-ledger
// f649f975 `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs`,
// `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledgers.hs` and Shelley's `Rules/Ledger.hs` and
// `Rules/Ledgers.hs`), with the injections of every rule below LEDGER into it and into LEDGERS and
// the embeddings of UTXOW, CERTS and GOV in LEDGER and of LEDGER in LEDGERS. At 29a7d656 and
// 9df9f98c the types derive `Ord` too, and Conway's LEDGER injects Shelley's
// `AccountAlreadyRegistered` through DELEG (`StakeKeyRegisteredDELEG` here, the same credential and
// bytes), a function of the build (`InjectLedgerFailure.conwayAccountAlreadyRegistered`).

/** `EraRuleFailure "DELEGS" era`: Shelley's own (`Shelley/Rules/Delegs.hs:87`), and Allegra's,
  * Mary's, Alonzo's and Babbage's Shelley's (`Allegra/Rules/Delegs.hs:13`,
  * `Mary/Rules/Delegs.hs:13`, `Alonzo/Rules/Delegs.hs:13`, `Babbage/Rules/Delegs.hs:13`,
  * cardano-ledger f649f975; DELEGS is a rule of the eras up to Babbage only). DELEGS is the rule
  * Conway's LEDGER no longer runs: no failure at Conway, where the reference's injection calls it
  * impossible (`shelleyToConwayLedgerPredFailure`, `Conway/Rules/Ledger.hs:189-196`, cardano-ledger
  * f649f975), which this type makes so; none at Dijkstra either
  * (`shelleyToDijkstraLedgerPredFailure`, `Dijkstra/Rules/Ledger.hs:551`, cardano-ledger 9df9f98c).
  * The eras before Conway add their case.
  */
type DelegsPredFailure[E <: EraTag] = E match
  case Shelley  => ShelleyDelegsPredFailure[Shelley]
  case Allegra  => ShelleyDelegsPredFailure[Allegra]
  case Mary     => ShelleyDelegsPredFailure[Mary]
  case Alonzo   => ShelleyDelegsPredFailure[Alonzo]
  case Babbage  => ShelleyDelegsPredFailure[Babbage]
  case Conway   => Nothing
  case Dijkstra => Nothing

/** `data ShelleyLedgerPredFailure era` (`Shelley/Rules/Ledger.hs:123-128`, cardano-ledger
  * f649f975), its constructors in the order of their tags (0 to 3). The withdrawals are the
  * reference's `Withdrawals` (`Map AccountAddress Coin`, `Address.hs:980`).
  */
enum ShelleyLedgerPredFailure[E <: EraTag]:
  case UtxowFailure(failure: UtxowPredFailure[E])
  case DelegsFailure(failure: DelegsPredFailure[E])
  case ShelleyWithdrawalsMissingAccounts(withdrawals: Map[AccountAddress, Coin])

  /** Each withdrawal that does not drain its account: the amount (supplied) and the balance
    * (expected).
    */
  case ShelleyIncompleteWithdrawals(mismatches: NonEmptyMap[AccountAddress, Mismatch[RelEQ, Coin]])

/** `data ConwayLedgerPredFailure era` (`Conway/Rules/Ledger.hs:117-127`, cardano-ledger f649f975),
  * its constructors in the order of their tags (1 to 9, `:231-240`). The mempool's failure is the
  * node's typed cause ([[MempoolProblem]]), which the node renders to the reference's text, as the
  * flat failure carries it: LEDGER never gives it, MEMPOOL does.
  */
enum ConwayLedgerPredFailure[E <: EraTag]:
  case ConwayUtxowFailure(failure: UtxowPredFailure[E])
  case ConwayCertsFailure(failure: CertsPredFailure[E])
  case ConwayGovFailure(failure: GovPredFailure[E])
  case ConwayWdrlNotDelegatedToDRep(keys: NonEmptyList[KeyHash[Staking]])

  /** The treasury the body declares (supplied) and the chain's (expected). */
  case ConwayTreasuryValueMismatch(mismatch: Mismatch[RelEQ, Coin])

  /** The reference scripts' size (supplied) and the parameters' limit (expected), as the
    * reference's 64-bit `Int`.
    */
  case ConwayTxRefScriptsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])
  case ConwayMempoolFailure(problem: MempoolProblem)
  case ConwayWithdrawalsMissingAccounts(withdrawals: Map[AccountAddress, Coin])

  /** Each withdrawal that does not drain its account: the amount (supplied) and the balance
    * (expected).
    */
  case ConwayIncompleteWithdrawals(mismatches: NonEmptyMap[AccountAddress, Mismatch[RelEQ, Coin]])

/** `EraRuleFailure "LEDGER" era`: Shelley's, Allegra's, Mary's, Alonzo's and Babbage's are
  * Shelley's (`Shelley/Rules/Ledger.hs:145`, `Allegra/Rules/Ledger.hs:14`,
  * `Mary/Rules/Ledger.hs:14`, `Alonzo/Rules/Ledger.hs:49`, `Babbage/Rules/Ledger.hs:38`,
  * cardano-ledger f649f975), Conway's is its own (`Conway/Rules/Ledger.hs:129`), and Dijkstra's its
  * own (`Dijkstra/Rules/Ledger.hs:107`, cardano-ledger 9df9f98c).
  */
type LedgerPredFailure[E <: EraTag] = E match
  case Shelley  => ShelleyLedgerPredFailure[Shelley]
  case Allegra  => ShelleyLedgerPredFailure[Allegra]
  case Mary     => ShelleyLedgerPredFailure[Mary]
  case Alonzo   => ShelleyLedgerPredFailure[Alonzo]
  case Babbage  => ShelleyLedgerPredFailure[Babbage]
  case Conway   => ConwayLedgerPredFailure[Conway]
  case Dijkstra => DijkstraLedgerPredFailure[Dijkstra]

/** `data ConwayLedgerEvent era` (`Conway/Rules/Ledger.hs:262-266`, cardano-ledger f649f975). */
enum ConwayLedgerEvent[E <: EraTag]:
  case UtxowEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.UtxowEvent[E])
  case CertsEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.CertsEvent[E])
  case GovEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.GovEvent[E])

/** `data ShelleyLedgerEvent era` (`Shelley/Rules/Ledger.hs:172-175`, cardano-ledger f649f975): the
  * events of UTXOW and DELEGS, those of Shelley's, Allegra's, Mary's, Alonzo's and Babbage's
  * LEDGER.
  */
enum ShelleyLedgerEvent[E <: EraTag]:
  case UtxowEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.UtxowEvent[E])
  case DelegsEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.DelegsEvent[E])

/** `EraRuleEvent "LEDGER" era`: Shelley's, Allegra's and Mary's are Shelley's
  * (`Shelley/Rules/Ledger.hs:170`, `Allegra/Rules/Ledger.hs:39`, `Mary/Rules/Ledger.hs:39`,
  * cardano-ledger f649f975), Conway's is its own (`Conway/Rules/Ledger.hs:131`), and Dijkstra's its
  * own (`Dijkstra/Rules/Ledger.hs:109`, cardano-ledger 9df9f98c). Alonzo's and Babbage's LEDGER
  * have no such instance at f649f975; their event is Shelley's all the same, the `Event` of their
  * rule (`type Event (LEDGER era) = Shelley.ShelleyLedgerEvent era`, `Alonzo/Rules/Ledger.hs:165`,
  * `Babbage/Rules/Ledger.hs:105`).
  */
type LedgerEvent[E <: EraTag] = E match
  case Shelley  => ShelleyLedgerEvent[Shelley]
  case Allegra  => ShelleyLedgerEvent[Allegra]
  case Mary     => ShelleyLedgerEvent[Mary]
  case Alonzo   => ShelleyLedgerEvent[Alonzo]
  case Babbage  => ShelleyLedgerEvent[Babbage]
  case Conway   => ConwayLedgerEvent[Conway]
  case Dijkstra => DijkstraLedgerEvent[Dijkstra]

/** `newtype ShelleyLedgersPredFailure era` (`Shelley/Rules/Ledgers.hs:89-91`, cardano-ledger
  * f649f975), Conway's LEDGERS failure (`Conway/Rules/Ledgers.hs`).
  */
enum ShelleyLedgersPredFailure[E <: EraTag]:
  case LedgerFailure(failure: LedgerPredFailure[E])

/** `data ConwayLedgersPredFailure era` (`Conway/Rules/Ledgers.hs:65-71`, cardano-ledger cf400247,
  * e2fc929733 and 24a556573b), its constructors in the order of their tags (0 to 2, `:93-97`):
  * LEDGER's failure, and the block's limits, which LEDGERS checks after each transaction.
  */
enum ConwayLedgersPredFailure[E <: EraTag]:
  case LedgerFailureInLedgers(failure: LedgerPredFailure[E])

  /** The execution units of the block's transactions so far (supplied) past `maxBlockExUnits`
    * (expected), point-wise.
    */
  case TooManyExUnits(mismatch: Mismatch[RelLTEQ, xyz.kd5ujc.scarab.plutus.ExUnits])

  /** The reference scripts of the block's transactions so far (supplied) past
    * `maxRefScriptSizePerBlock` (expected), as the reference's 64-bit `Int`.
    */
  case BodyRefScriptsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

/** `EraRuleFailure "LEDGERS" era`: Shelley's (`Shelley/Rules/Ledgers.hs:97`, cardano-ledger
  * f649f975), which Allegra, Mary, Alonzo, Babbage and Conway take (`Allegra/Rules/Ledgers.hs:13`,
  * `Mary/Rules/Ledgers.hs:13`, `Alonzo/Rules/Ledgers.hs:46`, `Babbage/Rules/Ledgers.hs:44`,
  * `Conway/Rules/Ledgers.hs:24`, cardano-ledger f649f975), and Dijkstra's Conway's own, of the
  * builds with Dijkstra blocks (`Dijkstra/Rules/Ledgers.hs:21`, cardano-ledger cf400247). Conway's
  * is Shelley's before 12.0 and Conway's own in 12.0 (`Conway/Rules/Ledgers.hs:109`, cardano-ledger
  * 89d02d31; [[ConwayBlockLimits]]): each build's rule makes only its own.
  */
type LedgersPredFailure[E <: EraTag] = E match
  case Shelley  => ShelleyLedgersPredFailure[Shelley]
  case Allegra  => ShelleyLedgersPredFailure[Allegra]
  case Mary     => ShelleyLedgersPredFailure[Mary]
  case Alonzo   => ShelleyLedgersPredFailure[Alonzo]
  case Babbage  => ShelleyLedgersPredFailure[Babbage]
  case Conway   => ShelleyLedgersPredFailure[Conway] | ConwayLedgersPredFailure[Conway]
  case Dijkstra => ConwayLedgersPredFailure[Dijkstra]

/** `newtype ShelleyLedgersEvent era` (`Shelley/Rules/Ledgers.hs:127-129`, cardano-ledger f649f975).
  */
enum ShelleyLedgersEvent[E <: EraTag]:
  case LedgerEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.LedgerEvent[E])

/** `EraRuleEvent "LEDGERS" era`: Shelley's, Conway's and Dijkstra's are Shelley's
  * (`Shelley/Rules/Ledgers.hs:99`, `Conway/Rules/Ledgers.hs:26`, cardano-ledger f649f975;
  * `Dijkstra/Rules/Ledgers.hs:23`, cardano-ledger 9df9f98c). Allegra's, Mary's, Alonzo's and
  * Babbage's LEDGERS have no such instance at f649f975; their event is Shelley's all the same, the
  * `Event` of their rule (Shelley's `LEDGERS`, `Shelley/Rules/Ledgers.hs:181`;
  * `Alonzo/Rules/Ledgers.hs:104`, `Babbage/Rules/Ledgers.hs:108`).
  */
type LedgersEvent[E <: EraTag] = E match
  case Shelley  => ShelleyLedgersEvent[Shelley]
  case Allegra  => ShelleyLedgersEvent[Allegra]
  case Mary     => ShelleyLedgersEvent[Mary]
  case Alonzo   => ShelleyLedgersEvent[Alonzo]
  case Babbage  => ShelleyLedgersEvent[Babbage]
  case Conway   => ShelleyLedgersEvent[Conway]
  case Dijkstra => ShelleyLedgersEvent[Dijkstra]

/** `InjectRuleFailure "LEDGER" f era` (`Conway/Rules/Ledger.hs:133-187`, cardano-ledger f649f975):
  * how era `E` 's LEDGER reports a failure `F` of its own or of a rule below it. One instance per
  * era and failure type, in the companion. It is contravariant in `F`, as [[InjectUtxowFailure]]
  * is, so that Dijkstra's instance over the constructors of Conway's LEDGER failure its injection
  * maps ([[DijkstraLedger.ConwayFailure]]) serves a predicate declaring one of them.
  */
trait InjectLedgerFailure[-F, E <: EraTag]:
  def injectFailure(failure: F): LedgerPredFailure[E]

object InjectLedgerFailure:
  /** `Shelley/Rules/Ledger.hs:147` (cardano-ledger f649f975): the identity. */
  given shelley: InjectLedgerFailure[ShelleyLedgerPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Shelley]): LedgerPredFailure[Shelley] =
      failure

  /** `Shelley/Rules/Ledger.hs:149-156` (cardano-ledger f649f975): UTXOW's failure, `UtxowFailure`,
    * and UTXO's and PPUP's, `UtxowFailure . injectFailure`, as one instance over UTXOW's injection
    * ([[InjectUtxowFailure]]), whose instances at Shelley are those three types.
    */
  given shelleyUtxow[F](using inject: InjectUtxowFailure[F, Shelley]): InjectLedgerFailure[
    F,
    Shelley
  ] with
    def injectFailure(failure: F): LedgerPredFailure[Shelley] =
      ShelleyLedgerPredFailure.UtxowFailure(inject.injectFailure(failure))

  /** `Shelley/Rules/Ledger.hs:158-168` (cardano-ledger f649f975): DELEGS's failure and each failure
    * below it, `DelegsFailure . injectFailure`, as one instance over DELEGS's injection
    * ([[InjectDelegsFailure]]).
    */
  given shelleyDelegs[F](using inject: InjectDelegsFailure[F, Shelley]): InjectLedgerFailure[
    F,
    Shelley
  ] with
    def injectFailure(failure: F): LedgerPredFailure[Shelley] =
      ShelleyLedgerPredFailure.DelegsFailure(inject.injectFailure(failure))

  /** The wrapping of Shelley's `AccountAlreadyRegistered` into the LEDGER failure of an era whose
    * LEDGER is Shelley's, `DelegsFailure . DelplFailure . DelegFailure . injectFailure`, DELEG's
    * injection its `DelegAccountAlreadyRegistered` (`StakeKeyAlreadyRegisteredDELEG` here, the same
    * tag and bytes).
    */
  private def shelleyStyleAccountAlreadyRegistered[E <: EraTag](using
      ledger: LedgerPredFailure[E] =:= ShelleyLedgerPredFailure[E],
      delegs: DelegsPredFailure[E] =:= ShelleyDelegsPredFailure[E],
      delpl: DelplPredFailure[E] =:= ShelleyDelplPredFailure[E],
      deleg: DelegPredFailure[E] =:= ShelleyDelegPredFailure[E]
  ): InjectLedgerFailure[AccountAlreadyRegistered[E], E] =
    new InjectLedgerFailure[AccountAlreadyRegistered[E], E]:
      def injectFailure(failure: AccountAlreadyRegistered[E]): LedgerPredFailure[E] =
        ledger.flip(
          ShelleyLedgerPredFailure.DelegsFailure(
            delegs.flip(
              ShelleyDelegsPredFailure.DelplFailure(
                delpl.flip(
                  ShelleyDelplPredFailure.DelegFailure(
                    deleg.flip(
                      ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG(failure.credential)
                    )
                  )
                )
              )
            )
          )
        )

  /** `Shelley/Rules/Ledger.hs:152-153` (cardano-ledger 29a7d656 and 9df9f98c): Shelley's
    * `AccountAlreadyRegistered` ([[shelleyStyleAccountAlreadyRegistered]]), under the builds whose
    * ledger has the instance; the 11.1 line's (f649f975) has neither the type nor the instance.
    * LEDGERS has none at any of them (`Shelley/Rules/Ledgers.hs`).
    */
  def shelleyAccountAlreadyRegistered(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(shelleyStyleAccountAlreadyRegistered[Shelley])

  /** `Allegra/Rules/Ledger.hs:16` (cardano-ledger f649f975): the identity. */
  given allegra: InjectLedgerFailure[ShelleyLedgerPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Allegra]): LedgerPredFailure[Allegra] =
      failure

  /** `Allegra/Rules/Ledger.hs:18-19` (cardano-ledger f649f975): `UtxowFailure`. Allegra's LEDGER
    * lists its injections one type at a time, and Allegra's UTXO failure is not among them under
    * every build ([[allegraAllegraUtxo]]), so there is no instance over UTXOW's injection.
    */
  given allegraUtxow: InjectLedgerFailure[ShelleyUtxowPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Allegra]): LedgerPredFailure[Allegra] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)

  /** `Allegra/Rules/Ledger.hs:21-22` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectUtxowFailure.allegraShelleyUtxo]]), then wrapped.
    */
  def allegraShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Allegra]
  ): InjectLedgerFailure[ShelleyUtxoPredFailure[Allegra], Allegra] =
    new InjectLedgerFailure[ShelleyUtxoPredFailure[Allegra], Allegra]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Allegra]): LedgerPredFailure[Allegra] =
        ShelleyLedgerPredFailure.UtxowFailure(
          InjectUtxowFailure.allegraShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Allegra/Rules/Ledger.hs:24-25` (cardano-ledger f649f975): PPUP's failure, `UtxowFailure .
    * injectFailure`.
    */
  given allegraPpup: InjectLedgerFailure[ShelleyPpupPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyPpupPredFailure[Allegra]): LedgerPredFailure[Allegra] =
      ShelleyLedgerPredFailure.UtxowFailure(
        InjectUtxowFailure
          .allegraUtxo(using InjectUtxoFailure.allegraPpup)
          .injectFailure(failure)
      )

  /** `Allegra/Rules/Ledger.hs:27-37` (cardano-ledger f649f975): DELEGS's failure and each failure
    * below it, `DelegsFailure . injectFailure`, as one instance over DELEGS's injection
    * ([[InjectDelegsFailure]]).
    */
  given allegraDelegs[F](using inject: InjectDelegsFailure[F, Allegra]): InjectLedgerFailure[
    F,
    Allegra
  ] with
    def injectFailure(failure: F): LedgerPredFailure[Allegra] =
      ShelleyLedgerPredFailure.DelegsFailure(inject.injectFailure(failure))

  /** `Allegra/Rules/Ledger.hs:28-29` (cardano-ledger 29a7d656 and 9df9f98c): Allegra's UTXO
    * failure, `UtxowFailure . injectFailure`, under the builds whose ledger has the instance; the
    * 11.1 line's (f649f975) has none. LEDGERS has none at any of them (`Allegra/Rules/Ledgers.hs`).
    */
  def allegraAllegraUtxo(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(
        new InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra]:
          def injectFailure(failure: AllegraUtxoPredFailure[Allegra]): LedgerPredFailure[Allegra] =
            ShelleyLedgerPredFailure.UtxowFailure(
              InjectUtxowFailure.allegraUtxo(using InjectUtxoFailure.allegra).injectFailure(failure)
            )
      )

  /** `Allegra/Rules/Ledger.hs:17-18` (cardano-ledger 29a7d656 and 9df9f98c): Shelley's
    * `AccountAlreadyRegistered` ([[shelleyStyleAccountAlreadyRegistered]]), under the builds whose
    * ledger has the instance; the 11.1 line's (f649f975) has neither the type nor the instance.
    * LEDGERS has none at any of them (`Allegra/Rules/Ledgers.hs`).
    */
  def allegraAccountAlreadyRegistered(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(shelleyStyleAccountAlreadyRegistered[Allegra])

  /** `Mary/Rules/Ledger.hs:16` (cardano-ledger f649f975): the identity. */
  given mary: InjectLedgerFailure[ShelleyLedgerPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Mary]): LedgerPredFailure[Mary] = failure

  /** `Mary/Rules/Ledger.hs:18-19` (cardano-ledger f649f975): `UtxowFailure`, one type at a time as
    * Allegra's ([[allegraUtxow]]).
    */
  given maryUtxow: InjectLedgerFailure[ShelleyUtxowPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Mary]): LedgerPredFailure[Mary] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)

  /** `Mary/Rules/Ledger.hs:21-22` (cardano-ledger f649f975): Shelley's UTXO failures by the build's
    * injection into UTXO's ([[InjectUtxowFailure.maryShelleyUtxo]]), then wrapped.
    */
  def maryShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Mary]
  ): InjectLedgerFailure[ShelleyUtxoPredFailure[Mary], Mary] =
    new InjectLedgerFailure[ShelleyUtxoPredFailure[Mary], Mary]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Mary]): LedgerPredFailure[Mary] =
        ShelleyLedgerPredFailure.UtxowFailure(
          InjectUtxowFailure.maryShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Mary/Rules/Ledger.hs:24-25` (cardano-ledger f649f975): PPUP's failure, `UtxowFailure .
    * injectFailure`.
    */
  given maryPpup: InjectLedgerFailure[ShelleyPpupPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyPpupPredFailure[Mary]): LedgerPredFailure[Mary] =
      ShelleyLedgerPredFailure.UtxowFailure(
        InjectUtxowFailure.maryUtxo(using InjectUtxoFailure.maryPpup).injectFailure(failure)
      )

  /** `Mary/Rules/Ledger.hs:27-37` (cardano-ledger f649f975): DELEGS's failure and each failure
    * below it, `DelegsFailure . injectFailure`, as one instance over DELEGS's injection
    * ([[InjectDelegsFailure]]).
    */
  given maryDelegs[F](using inject: InjectDelegsFailure[F, Mary]): InjectLedgerFailure[F, Mary] with
    def injectFailure(failure: F): LedgerPredFailure[Mary] =
      ShelleyLedgerPredFailure.DelegsFailure(inject.injectFailure(failure))

  /** `Mary/Rules/Ledger.hs:28-29` (cardano-ledger 29a7d656 and 9df9f98c): Allegra's UTXO failure,
    * `UtxowFailure . injectFailure`, under the builds whose ledger has the instance; the 11.1
    * line's (f649f975) has none. LEDGERS has none at any of them (`Mary/Rules/Ledgers.hs`).
    */
  def maryAllegraUtxo(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(
        new InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary]:
          def injectFailure(failure: AllegraUtxoPredFailure[Mary]): LedgerPredFailure[Mary] =
            ShelleyLedgerPredFailure.UtxowFailure(
              InjectUtxowFailure.maryUtxo(using InjectUtxoFailure.mary).injectFailure(failure)
            )
      )

  /** `Mary/Rules/Ledger.hs:22-23` (cardano-ledger 29a7d656 and 9df9f98c): Shelley's
    * `AccountAlreadyRegistered` ([[shelleyStyleAccountAlreadyRegistered]]), under the builds whose
    * ledger has the instance; the 11.1 line's (f649f975) has neither the type nor the instance.
    * LEDGERS has none at any of them (`Mary/Rules/Ledgers.hs`).
    */
  def maryAccountAlreadyRegistered(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(shelleyStyleAccountAlreadyRegistered[Mary])

  /** `Alonzo/Rules/Ledger.hs:51` (cardano-ledger f649f975): the identity. */
  given alonzo: InjectLedgerFailure[ShelleyLedgerPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
      failure

  /** `Alonzo/Rules/Ledger.hs:53-72` (cardano-ledger f649f975): UTXOW's failure and each failure
    * below it, `UtxowFailure . injectFailure`, as one instance over UTXOW's injection
    * ([[InjectUtxowFailure]]). Shelley's UTXO failures are injected by the build's value, so theirs
    * is [[alonzoShelleyUtxo]].
    */
  given alonzoUtxow[F](using inject: InjectUtxowFailure[F, Alonzo]): InjectLedgerFailure[F, Alonzo]
  with
    def injectFailure(failure: F): LedgerPredFailure[Alonzo] =
      ShelleyLedgerPredFailure.UtxowFailure(inject.injectFailure(failure))

  /** `Alonzo/Rules/Ledger.hs:68-69` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectUtxowFailure.alonzoShelleyUtxo]]), then wrapped.
    */
  def alonzoShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Alonzo]
  ): InjectLedgerFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo] =
    new InjectLedgerFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
        ShelleyLedgerPredFailure.UtxowFailure(
          InjectUtxowFailure.alonzoShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Alonzo/Rules/Ledger.hs:74-84` (cardano-ledger f649f975): DELEGS's failure and each failure
    * below it, `DelegsFailure . injectFailure`, as one instance over DELEGS's injection
    * ([[InjectDelegsFailure]]).
    */
  given alonzoDelegs[F](using inject: InjectDelegsFailure[F, Alonzo]): InjectLedgerFailure[
    F,
    Alonzo
  ] with
    def injectFailure(failure: F): LedgerPredFailure[Alonzo] =
      ShelleyLedgerPredFailure.DelegsFailure(inject.injectFailure(failure))

  /** `Alonzo/Rules/Ledger.hs:53-54` (cardano-ledger 29a7d656 and 9df9f98c): Shelley's
    * `AccountAlreadyRegistered`, `DelegsFailure . DelplFailure . DelegFailure . injectFailure`,
    * DELEG's injection its `DelegAccountAlreadyRegistered` (`StakeKeyAlreadyRegisteredDELEG` here,
    * the same tag and bytes), under the builds whose ledger has the instance; the 11.1 line's
    * (f649f975) has neither the type nor the instance. LEDGERS has none at any of them
    * (`Alonzo/Rules/Ledgers.hs`).
    */
  def alonzoAccountAlreadyRegistered(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AccountAlreadyRegistered[Alonzo], Alonzo]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(
        new InjectLedgerFailure[AccountAlreadyRegistered[Alonzo], Alonzo]:
          def injectFailure(failure: AccountAlreadyRegistered[Alonzo]): LedgerPredFailure[Alonzo] =
            ShelleyLedgerPredFailure.DelegsFailure(
              ShelleyDelegsPredFailure.DelplFailure(
                ShelleyDelplPredFailure.DelegFailure(
                  ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG(failure.credential)
                )
              )
            )
      )

  /** `Babbage/Rules/Ledger.hs:40` (cardano-ledger f649f975): the identity. */
  given babbage: InjectLedgerFailure[ShelleyLedgerPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Babbage]): LedgerPredFailure[Babbage] =
      failure

  /** `Babbage/Rules/Ledger.hs:42-67` (cardano-ledger f649f975): UTXOW's failure and each failure
    * below it, `UtxowFailure . injectFailure`, as one instance over UTXOW's injection
    * ([[InjectUtxowFailure]]). Shelley's UTXO failures are injected by the build's value, so theirs
    * is [[babbageShelleyUtxo]].
    */
  given babbageUtxow[F](using inject: InjectUtxowFailure[F, Babbage]): InjectLedgerFailure[
    F,
    Babbage
  ] with
    def injectFailure(failure: F): LedgerPredFailure[Babbage] =
      ShelleyLedgerPredFailure.UtxowFailure(inject.injectFailure(failure))

  /** `Babbage/Rules/Ledger.hs:63-64` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectUtxowFailure.babbageShelleyUtxo]]), then wrapped.
    */
  def babbageShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Babbage]
  ): InjectLedgerFailure[ShelleyUtxoPredFailure[Babbage], Babbage] =
    new InjectLedgerFailure[ShelleyUtxoPredFailure[Babbage], Babbage]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Babbage]): LedgerPredFailure[Babbage] =
        ShelleyLedgerPredFailure.UtxowFailure(
          InjectUtxowFailure.babbageShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Babbage/Rules/Ledger.hs:69-79` (cardano-ledger f649f975): DELEGS's failure and each failure
    * below it, `DelegsFailure . injectFailure`, as one instance over DELEGS's injection
    * ([[InjectDelegsFailure]]).
    */
  given babbageDelegs[F](using inject: InjectDelegsFailure[F, Babbage]): InjectLedgerFailure[
    F,
    Babbage
  ] with
    def injectFailure(failure: F): LedgerPredFailure[Babbage] =
      ShelleyLedgerPredFailure.DelegsFailure(inject.injectFailure(failure))

  /** `Babbage/Rules/Ledger.hs:42-43` (cardano-ledger 29a7d656 and 9df9f98c): Shelley's
    * `AccountAlreadyRegistered`, `DelegsFailure . DelplFailure . DelegFailure . injectFailure`,
    * DELEG's injection its `DelegAccountAlreadyRegistered` (`StakeKeyAlreadyRegisteredDELEG` here,
    * the same tag and bytes), under the builds whose ledger has the instance; the 11.1 line's
    * (f649f975) has neither the type nor the instance. LEDGERS has none at any of them
    * (`Babbage/Rules/Ledgers.hs`).
    */
  def babbageAccountAlreadyRegistered(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AccountAlreadyRegistered[Babbage], Babbage]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(
        new InjectLedgerFailure[AccountAlreadyRegistered[Babbage], Babbage]:
          def injectFailure(
              failure: AccountAlreadyRegistered[Babbage]
          ): LedgerPredFailure[Babbage] =
            ShelleyLedgerPredFailure.DelegsFailure(
              ShelleyDelegsPredFailure.DelplFailure(
                ShelleyDelplPredFailure.DelegFailure(
                  ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG(failure.credential)
                )
              )
            )
      )

  /** `Conway/Rules/Ledger.hs:133` (cardano-ledger f649f975): the identity. */
  given conway: InjectLedgerFailure[ConwayLedgerPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayLedgerPredFailure[Conway]): LedgerPredFailure[Conway] =
      failure

  /** `Conway/Rules/Ledger.hs:135-136` (cardano-ledger f649f975):
    * `shelleyToConwayLedgerPredFailure`.
    */
  given conwayShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[Conway], Conway] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Conway]): LedgerPredFailure[Conway] =
      ConwayLedger.shelleyToConwayLedgerPredFailure[Conway](failure)

  /** `Conway/Rules/Ledger.hs:138-166` and `:186-187` (cardano-ledger f649f975): UTXOW's failure and
    * each failure below it, `ConwayUtxowFailure . injectFailure`, as one instance over UTXOW's
    * injection ([[InjectUtxowFailure]]).
    */
  given conwayUtxow[F](using inject: InjectUtxowFailure[F, Conway]): InjectLedgerFailure[F, Conway]
  with
    def injectFailure(failure: F): LedgerPredFailure[Conway] =
      ConwayLedgerPredFailure.ConwayUtxowFailure(inject.injectFailure(failure))

  /** `Conway/Rules/Ledger.hs:162-163` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectUtxowFailure.conwayShelleyUtxo]]), then wrapped.
    */
  def conwayShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Conway]
  ): InjectLedgerFailure[ShelleyUtxoPredFailure[Conway], Conway] =
    new InjectLedgerFailure[ShelleyUtxoPredFailure[Conway], Conway]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Conway]): LedgerPredFailure[Conway] =
        ConwayLedgerPredFailure.ConwayUtxowFailure(
          InjectUtxowFailure.conwayShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Conway/Rules/Ledger.hs:168-181` (cardano-ledger f649f975): CERTS's failure and each failure
    * below it, `ConwayCertsFailure . injectFailure`, as one instance over CERTS's injection
    * ([[InjectCertsFailure]]).
    */
  given conwayCerts[F](using inject: InjectCertsFailure[F, Conway]): InjectLedgerFailure[F, Conway]
  with
    def injectFailure(failure: F): LedgerPredFailure[Conway] =
      ConwayLedgerPredFailure.ConwayCertsFailure(inject.injectFailure(failure))

  /** `Conway/Rules/Ledger.hs:183-184` (cardano-ledger f649f975): `ConwayGovFailure`. */
  given conwayGov: InjectLedgerFailure[ConwayGovPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayGovPredFailure[Conway]): LedgerPredFailure[Conway] =
      ConwayLedgerPredFailure.ConwayGovFailure(failure)

  /** `Conway/Rules/Ledger.hs:137-138` (cardano-ledger 29a7d656 and 9df9f98c): Shelley's
    * `AccountAlreadyRegistered`, `ConwayCertsFailure . CertFailure . DelegFailure . injectFailure`,
    * DELEG's injection its `DelegAccountAlreadyRegistered` (`StakeKeyRegisteredDELEG` here), under
    * the builds whose ledger has the instance; the 11.1 line's (f649f975) has neither the type nor
    * the instance. LEDGERS has none at any of them (`Conway/Rules/Ledgers.hs`).
    */
  def conwayAccountAlreadyRegistered(
      build: ReferenceBuild
  ): Option[InjectLedgerFailure[AccountAlreadyRegistered[Conway], Conway]] = build match
    case ReferenceBuild.Release11_1 => None
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Some(
        new InjectLedgerFailure[AccountAlreadyRegistered[Conway], Conway]:
          def injectFailure(failure: AccountAlreadyRegistered[Conway]): LedgerPredFailure[Conway] =
            ConwayLedgerPredFailure.ConwayCertsFailure(
              ConwayCertsPredFailure.CertFailure(
                ConwayCertPredFailure.DelegFailure(
                  ConwayDelegPredFailure.StakeKeyRegisteredDELEG(failure.credential)
                )
              )
            )
      )

  /** `Dijkstra/Rules/Ledger.hs:113-119`, cardano-ledger 9df9f98c: Shelley's
    * `AccountAlreadyRegistered` through DELEG's injection ([[InjectDelegFailure.dijkstra]]), then
    * CERT's, CERTS's and ENTITIES' constructors, which have no instance of their own for it.
    */
  given dijkstraAccountAlreadyRegistered
      : InjectLedgerFailure[AccountAlreadyRegistered[Dijkstra], Dijkstra] with
    def injectFailure(failure: AccountAlreadyRegistered[Dijkstra]): LedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraEntitiesFailure(
        EntitiesPredFailure.CertsFailure(
          ConwayCertsPredFailure.CertFailure(
            ConwayCertPredFailure.DelegFailure(
              InjectDelegFailure.dijkstra.injectFailure(failure)
            )
          )
        )
      )

  /** `Dijkstra/Rules/Ledger.hs:121`, cardano-ledger 9df9f98c: the identity. */
  given dijkstra: InjectLedgerFailure[DijkstraLedgerPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraLedgerPredFailure[Dijkstra]): LedgerPredFailure[Dijkstra] =
      failure

  /** `Dijkstra/Rules/Ledger.hs:123-124`, cardano-ledger 9df9f98c:
    * `conwayToDijkstraLedgerPredFailure`, on the constructors it maps
    * ([[DijkstraLedger.ConwayFailure]]).
    */
  given dijkstraConway(using
      LegacyModeWithdrawals
  ): InjectLedgerFailure[DijkstraLedger.ConwayFailure[Dijkstra], Dijkstra] with
    def injectFailure(
        failure: DijkstraLedger.ConwayFailure[Dijkstra]
    ): LedgerPredFailure[Dijkstra] =
      DijkstraLedger.conwayToDijkstraLedgerPredFailure(failure)

  /** `Dijkstra/Rules/Ledger.hs:126-127`, cardano-ledger 9df9f98c:
    * `shelleyToDijkstraLedgerPredFailure`.
    */
  given dijkstraShelley(using
      LegacyModeWithdrawals
  ): InjectLedgerFailure[ShelleyLedgerPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ShelleyLedgerPredFailure[Dijkstra]): LedgerPredFailure[Dijkstra] =
      DijkstraLedger.shelleyToDijkstraLedgerPredFailure(failure)

  /** `Dijkstra/Rules/Ledger.hs:129-166`, cardano-ledger 9df9f98c: UTXOW's failure and each failure
    * below it, `DijkstraUtxowFailure . injectFailure`, as one instance over UTXOW's injection
    * ([[InjectUtxowFailure]]), whose instances at Dijkstra are those failures, Shelley's, Alonzo's,
    * Babbage's and Conway's UTXO failures over the constructors Dijkstra's UTXO reaches.
    */
  given dijkstraUtxow[F](using
      inject: InjectUtxowFailure[F, Dijkstra]
  ): InjectLedgerFailure[F, Dijkstra] with
    def injectFailure(failure: F): LedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraUtxowFailure(inject.injectFailure(failure))

  /** `Dijkstra/Rules/Ledger.hs:168-187`, cardano-ledger 9df9f98c and `:192-193`: ENTITIES' failure
    * and each failure below it, `DijkstraEntitiesFailure . injectFailure`, as one instance over
    * ENTITIES' injection ([[InjectEntitiesFailure]]): CERTS's, CERT's, DELEG's, Shelley's and
    * Dijkstra's POOL's, and Dijkstra's and Conway's GOVCERT's.
    */
  given dijkstraEntities[F](using
      inject: InjectEntitiesFailure[F, Dijkstra]
  ): InjectLedgerFailure[F, Dijkstra] with
    def injectFailure(failure: F): LedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraEntitiesFailure(inject.injectFailure(failure))

  /** `Dijkstra/Rules/Ledger.hs:189-190`, cardano-ledger 9df9f98c: `DijkstraGovFailure`, after GOV's
    * identity.
    */
  given dijkstraGov: InjectLedgerFailure[DijkstraGovPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraGovPredFailure[Dijkstra]): LedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraGovFailure(failure)

  /** `Dijkstra/Rules/Ledger.hs:195-196`, cardano-ledger 9df9f98c: `DijkstraGovFailure`, after GOV's
    * injection ([[InjectGov.dijkstra]]).
    */
  given dijkstraConwayGov: InjectLedgerFailure[ConwayGovPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ConwayGovPredFailure[Dijkstra]): LedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraGovFailure(InjectGov.dijkstra.injectFailure(failure))

  /** `Dijkstra/Rules/Ledger.hs:198-199`, cardano-ledger 9df9f98c: `DijkstraSubLedgersFailure`,
    * after SUBLEDGERS' identity.
    */
  given dijkstraSubLedgers: InjectLedgerFailure[DijkstraSubLedgersPredFailure[Dijkstra], Dijkstra]
  with
    def injectFailure(
        failure: DijkstraSubLedgersPredFailure[Dijkstra]
    ): LedgerPredFailure[Dijkstra] = DijkstraLedgerPredFailure.DijkstraSubLedgersFailure(
      InjectSubLedgersFailure.dijkstra.injectFailure(failure)
    )

  /** `Dijkstra/Rules/Ledger.hs:201-205`, cardano-ledger 9df9f98c: SUBENTITIES' failure,
    * `SubEntitiesFailure`, then `SubLedgerFailure`, then the injection of SUBLEDGERS' failure.
    */
  given dijkstraSubEntities: InjectLedgerFailure[SubEntitiesPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: SubEntitiesPredFailure[Dijkstra]): LedgerPredFailure[Dijkstra] =
      dijkstraSubLedgers.injectFailure(
        DijkstraSubLedgersPredFailure.SubLedgerFailure(
          DijkstraSubLedgerPredFailure.SubEntitiesFailure(failure)
        )
      )

/** `Embed (UTXOW era) (LEDGER era)`, `Embed (CERTS era) (LEDGER era)` and `Embed (GOV era) (LEDGER
  * era)` (`Conway/Rules/Ledger.hs:521-601`, cardano-ledger f649f975): how the failures and events
  * of the rules LEDGER runs sit in LEDGER's.
  */
trait EmbedInLedger[E <: EraTag]:
  def wrapUtxowFailed(failure: UtxowPredFailure[E]): LedgerPredFailure[E]
  def wrapUtxowEvent(event: UtxowEvent[E]): LedgerEvent[E]
  def wrapCertsFailed(failure: CertsPredFailure[E]): LedgerPredFailure[E]
  def wrapCertsEvent(event: CertsEvent[E]): LedgerEvent[E]
  def wrapGovFailed(failure: GovPredFailure[E]): LedgerPredFailure[E]
  def wrapGovEvent(event: GovEvent[E]): LedgerEvent[E]

object EmbedInLedger:
  /** Conway's: `ConwayUtxowFailure` with `UtxowEvent`, `ConwayCertsFailure` with `CertsEvent`, and
    * `ConwayGovFailure` with `GovEvent`.
    */
  given conway: EmbedInLedger[Conway] with
    def wrapUtxowFailed(failure: UtxowPredFailure[Conway]): LedgerPredFailure[Conway] =
      ConwayLedgerPredFailure.ConwayUtxowFailure(failure)
    def wrapUtxowEvent(event: UtxowEvent[Conway]): LedgerEvent[Conway] =
      ConwayLedgerEvent.UtxowEvent(event)
    def wrapCertsFailed(failure: CertsPredFailure[Conway]): LedgerPredFailure[Conway] =
      ConwayLedgerPredFailure.ConwayCertsFailure(failure)
    def wrapCertsEvent(event: CertsEvent[Conway]): LedgerEvent[Conway] =
      ConwayLedgerEvent.CertsEvent(event)
    def wrapGovFailed(failure: GovPredFailure[Conway]): LedgerPredFailure[Conway] =
      ConwayLedgerPredFailure.ConwayGovFailure(failure)
    def wrapGovEvent(event: GovEvent[Conway]): LedgerEvent[Conway] =
      ConwayLedgerEvent.GovEvent(event)

/** `Embed (UTXOW era) (LEDGER era)` and `Embed (DELEGS era) (LEDGER era)` of Shelley's LEDGER,
  * which Allegra and Mary run (`Shelley/Rules/Ledger.hs:361-380`, cardano-ledger f649f975), and of
  * Alonzo's and Babbage's (`Alonzo/Rules/Ledger.hs:174-194`, `Babbage/Rules/Ledger.hs:114-134`),
  * whose failure is Shelley's: how the failures and events of the rules LEDGER runs sit in
  * LEDGER's. DELEGS's are Shelley's types, its rule's at each of the five eras
  * ([[DelegsPredFailure]], [[DelegsEvent]]).
  */
trait EmbedInShelleyLedger[E <: EraTag]:
  def wrapUtxowFailed(failure: UtxowPredFailure[E]): LedgerPredFailure[E]
  def wrapUtxowEvent(event: UtxowEvent[E]): LedgerEvent[E]
  def wrapDelegsFailed(failure: ShelleyDelegsPredFailure[E]): LedgerPredFailure[E]
  def wrapDelegsEvent(event: ShelleyDelegsEvent[E]): LedgerEvent[E]

object EmbedInShelleyLedger:
  /** `Shelley/Rules/Ledger.hs:361-370, 372-380` (cardano-ledger f649f975): `DelegsFailure` with
    * `DelegsEvent`, and `UtxowFailure` with `UtxowEvent`.
    */
  given shelley: EmbedInShelleyLedger[Shelley] with
    def wrapUtxowFailed(failure: UtxowPredFailure[Shelley]): LedgerPredFailure[Shelley] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)
    def wrapUtxowEvent(event: UtxowEvent[Shelley]): LedgerEvent[Shelley] =
      ShelleyLedgerEvent.UtxowEvent(event)
    def wrapDelegsFailed(failure: ShelleyDelegsPredFailure[Shelley]): LedgerPredFailure[Shelley] =
      ShelleyLedgerPredFailure.DelegsFailure(failure)
    def wrapDelegsEvent(event: ShelleyDelegsEvent[Shelley]): LedgerEvent[Shelley] =
      ShelleyLedgerEvent.DelegsEvent(event)

  /** Shelley's embeddings at Allegra, whose LEDGER is Shelley's (`Allegra/Era.hs:55`,
    * cardano-ledger f649f975; `Shelley/Rules/Ledger.hs:361-370, 372-380`).
    */
  given allegra: EmbedInShelleyLedger[Allegra] with
    def wrapUtxowFailed(failure: UtxowPredFailure[Allegra]): LedgerPredFailure[Allegra] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)
    def wrapUtxowEvent(event: UtxowEvent[Allegra]): LedgerEvent[Allegra] =
      ShelleyLedgerEvent.UtxowEvent(event)
    def wrapDelegsFailed(failure: ShelleyDelegsPredFailure[Allegra]): LedgerPredFailure[Allegra] =
      ShelleyLedgerPredFailure.DelegsFailure(failure)
    def wrapDelegsEvent(event: ShelleyDelegsEvent[Allegra]): LedgerEvent[Allegra] =
      ShelleyLedgerEvent.DelegsEvent(event)

  /** Shelley's embeddings at Mary, whose LEDGER is Shelley's (`Mary/Era.hs:45`, cardano-ledger
    * f649f975; `Shelley/Rules/Ledger.hs:361-370, 372-380`).
    */
  given mary: EmbedInShelleyLedger[Mary] with
    def wrapUtxowFailed(failure: UtxowPredFailure[Mary]): LedgerPredFailure[Mary] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)
    def wrapUtxowEvent(event: UtxowEvent[Mary]): LedgerEvent[Mary] =
      ShelleyLedgerEvent.UtxowEvent(event)
    def wrapDelegsFailed(failure: ShelleyDelegsPredFailure[Mary]): LedgerPredFailure[Mary] =
      ShelleyLedgerPredFailure.DelegsFailure(failure)
    def wrapDelegsEvent(event: ShelleyDelegsEvent[Mary]): LedgerEvent[Mary] =
      ShelleyLedgerEvent.DelegsEvent(event)

  /** `Alonzo/Rules/Ledger.hs:174-183, 185-194` (cardano-ledger f649f975): `DelegsFailure` with
    * `DelegsEvent`, and `UtxowFailure` with `UtxowEvent`.
    */
  given alonzo: EmbedInShelleyLedger[Alonzo] with
    def wrapUtxowFailed(failure: UtxowPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)
    def wrapUtxowEvent(event: UtxowEvent[Alonzo]): LedgerEvent[Alonzo] =
      ShelleyLedgerEvent.UtxowEvent(event)
    def wrapDelegsFailed(failure: ShelleyDelegsPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
      ShelleyLedgerPredFailure.DelegsFailure(failure)
    def wrapDelegsEvent(event: ShelleyDelegsEvent[Alonzo]): LedgerEvent[Alonzo] =
      ShelleyLedgerEvent.DelegsEvent(event)

  /** `Babbage/Rules/Ledger.hs:114-123, 125-134` (cardano-ledger f649f975): `DelegsFailure` with
    * `DelegsEvent`, and `UtxowFailure` with `UtxowEvent`.
    */
  given babbage: EmbedInShelleyLedger[Babbage] with
    def wrapUtxowFailed(failure: UtxowPredFailure[Babbage]): LedgerPredFailure[Babbage] =
      ShelleyLedgerPredFailure.UtxowFailure(failure)
    def wrapUtxowEvent(event: UtxowEvent[Babbage]): LedgerEvent[Babbage] =
      ShelleyLedgerEvent.UtxowEvent(event)
    def wrapDelegsFailed(failure: ShelleyDelegsPredFailure[Babbage]): LedgerPredFailure[Babbage] =
      ShelleyLedgerPredFailure.DelegsFailure(failure)
    def wrapDelegsEvent(event: ShelleyDelegsEvent[Babbage]): LedgerEvent[Babbage] =
      ShelleyLedgerEvent.DelegsEvent(event)

/** `Embed (LEDGER era) (LEDGERS era)` (`Conway/Rules/Ledger.hs:562-587`, cardano-ledger f649f975):
  * Shelley's `LedgerFailure` and `LedgerEvent`.
  */
trait EmbedLedgerInLedgers[E <: EraTag]:
  def wrapFailed(failure: LedgerPredFailure[E]): LedgersPredFailure[E]
  def wrapEvent(event: LedgerEvent[E]): LedgersEvent[E]

object EmbedLedgerInLedgers:
  /** `Embed (LEDGER era) (LEDGERS era)` (`Shelley/Rules/Ledgers.hs:213-222`, cardano-ledger
    * f649f975): `LedgerFailure` and `LedgerEvent`.
    */
  given shelley: EmbedLedgerInLedgers[Shelley] with
    def wrapFailed(failure: LedgerPredFailure[Shelley]): LedgersPredFailure[Shelley] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)
    def wrapEvent(event: LedgerEvent[Shelley]): LedgersEvent[Shelley] =
      ShelleyLedgersEvent.LedgerEvent(event)

  /** Shelley's at Allegra, whose LEDGER and LEDGERS are Shelley's (`Allegra/Era.hs:55-57`,
    * cardano-ledger f649f975; `Shelley/Rules/Ledgers.hs:213-222`).
    */
  given allegra: EmbedLedgerInLedgers[Allegra] with
    def wrapFailed(failure: LedgerPredFailure[Allegra]): LedgersPredFailure[Allegra] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)
    def wrapEvent(event: LedgerEvent[Allegra]): LedgersEvent[Allegra] =
      ShelleyLedgersEvent.LedgerEvent(event)

  /** Shelley's at Mary, whose LEDGER and LEDGERS are Shelley's (`Mary/Era.hs:45-47`, cardano-ledger
    * f649f975; `Shelley/Rules/Ledgers.hs:213-222`).
    */
  given mary: EmbedLedgerInLedgers[Mary] with
    def wrapFailed(failure: LedgerPredFailure[Mary]): LedgersPredFailure[Mary] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)
    def wrapEvent(event: LedgerEvent[Mary]): LedgersEvent[Mary] =
      ShelleyLedgersEvent.LedgerEvent(event)

  /** `Embed (LEDGER era) (LEDGERS era)` (`Alonzo/Rules/Ledgers.hs:140-149`, cardano-ledger
    * f649f975): Shelley's `LedgerFailure` and `LedgerEvent`.
    */
  given alonzo: EmbedLedgerInLedgers[Alonzo] with
    def wrapFailed(failure: LedgerPredFailure[Alonzo]): LedgersPredFailure[Alonzo] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)
    def wrapEvent(event: LedgerEvent[Alonzo]): LedgersEvent[Alonzo] =
      ShelleyLedgersEvent.LedgerEvent(event)

  /** `Embed (LEDGER era) (LEDGERS era)` (`Babbage/Rules/Ledgers.hs:144-153`, cardano-ledger
    * f649f975): Shelley's `LedgerFailure` and `LedgerEvent`.
    */
  given babbage: EmbedLedgerInLedgers[Babbage] with
    def wrapFailed(failure: LedgerPredFailure[Babbage]): LedgersPredFailure[Babbage] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)
    def wrapEvent(event: LedgerEvent[Babbage]): LedgersEvent[Babbage] =
      ShelleyLedgersEvent.LedgerEvent(event)

  given conway: EmbedLedgerInLedgers[Conway] with
    def wrapFailed(failure: LedgerPredFailure[Conway]): LedgersPredFailure[Conway] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)
    def wrapEvent(event: LedgerEvent[Conway]): LedgersEvent[Conway] =
      ShelleyLedgersEvent.LedgerEvent(event)

  /** `Embed (LEDGER era) (LEDGERS era)` of Conway's own LEDGERS (`Conway/Rules/Ledgers.hs:236-244`,
    * cardano-ledger 89d02d31), which Conway runs in 12.0 ([[ConwayLedgers.ledgersTransition]]):
    * `LedgerFailureInLedgers` and Shelley's `LedgerEvent`.
    */
  val conwayOwn: EmbedLedgerInLedgers[Conway] = new EmbedLedgerInLedgers[Conway]:
    def wrapFailed(failure: LedgerPredFailure[Conway]): LedgersPredFailure[Conway] =
      ConwayLedgersPredFailure.LedgerFailureInLedgers(failure)
    def wrapEvent(event: LedgerEvent[Conway]): LedgersEvent[Conway] =
      ShelleyLedgersEvent.LedgerEvent(event)

  /** `Embed (LEDGER era) (Conway.LEDGERS era)` of Dijkstra's LEDGER in Conway's LEDGERS, which
    * Dijkstra runs (`Dijkstra/Rules/Ledger.hs:525-533`, cardano-ledger cf400247):
    * `LedgerFailureInLedgers` and Shelley's `LedgerEvent`.
    */
  given dijkstra: EmbedLedgerInLedgers[Dijkstra] with
    def wrapFailed(failure: LedgerPredFailure[Dijkstra]): LedgersPredFailure[Dijkstra] =
      ConwayLedgersPredFailure.LedgerFailureInLedgers(failure)
    def wrapEvent(event: LedgerEvent[Dijkstra]): LedgersEvent[Dijkstra] =
      ShelleyLedgersEvent.LedgerEvent(event)

/** `InjectRuleFailure "LEDGERS" f era` (`Conway/Rules/Ledgers.hs:28-82`, cardano-ledger f649f975):
  * how era `E` 's LEDGERS reports a failure `F` of its own or of a rule below it. One instance per
  * era and failure type, in the companion. Shelley's LEDGER failure has none, as in the reference.
  * Contravariant like LEDGER's ([[InjectLedgerFailure]]): an instance for a failure type, or for
  * the union of the constructors an era reaches, injects each of its constructors.
  */
trait InjectLedgersFailure[-F, E <: EraTag]:
  def injectFailure(failure: F): LedgersPredFailure[E]

object InjectLedgersFailure:
  /** `LedgerFailure . injectFailure` of LEDGER's injection of a failure `F`, at an era whose
    * LEDGERS is Shelley's: each instance one of the failure types the reference lists, so that no
    * other injection into LEDGER is lifted into LEDGERS: Shelley's `AccountAlreadyRegistered` and
    * Allegra's UTXO failure, which LEDGER injects under the later builds, have none here, as in the
    * reference.
    */
  private def shelleyStyleThrough[F, E <: EraTag](inject: InjectLedgerFailure[F, E])(using
      ledgers: LedgersPredFailure[E] =:= ShelleyLedgersPredFailure[E]
  ): InjectLedgersFailure[F, E] =
    new InjectLedgersFailure[F, E]:
      def injectFailure(failure: F): LedgersPredFailure[E] =
        ledgers.flip(ShelleyLedgersPredFailure.LedgerFailure(inject.injectFailure(failure)))

  /** `Shelley/Rules/Ledgers.hs:101` (cardano-ledger f649f975): the identity, the class's default.
    */
  given shelley: InjectLedgersFailure[ShelleyLedgersPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyLedgersPredFailure[Shelley]): LedgersPredFailure[Shelley] =
      failure

  /** `Shelley/Rules/Ledgers.hs:103-104` (cardano-ledger f649f975): `LedgerFailure`. */
  given shelleyLedger: InjectLedgersFailure[ShelleyLedgerPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelley)

  /** `Shelley/Rules/Ledgers.hs:106-107` (cardano-ledger f649f975). */
  given shelleyUtxow: InjectLedgersFailure[ShelleyUtxowPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyUtxow[ShelleyUtxowPredFailure[Shelley]])

  /** `Shelley/Rules/Ledgers.hs:109-110` (cardano-ledger f649f975). */
  given shelleyUtxo: InjectLedgersFailure[ShelleyUtxoPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyUtxow[ShelleyUtxoPredFailure[Shelley]])

  /** `Shelley/Rules/Ledgers.hs:112-113` (cardano-ledger f649f975). */
  given shelleyPpup: InjectLedgersFailure[ShelleyPpupPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyUtxow[ShelleyPpupPredFailure[Shelley]])

  /** `Shelley/Rules/Ledgers.hs:115-116` (cardano-ledger f649f975). */
  given shelleyDelegs: InjectLedgersFailure[ShelleyDelegsPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyDelegs[ShelleyDelegsPredFailure[Shelley]])

  /** `Shelley/Rules/Ledgers.hs:118-119` (cardano-ledger f649f975). */
  given shelleyDelpl: InjectLedgersFailure[ShelleyDelplPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyDelegs[ShelleyDelplPredFailure[Shelley]])

  /** `Shelley/Rules/Ledgers.hs:121-122` (cardano-ledger f649f975). */
  given shelleyPool: InjectLedgersFailure[ShelleyPoolPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyDelegs[ShelleyPoolPredFailure[Shelley]])

  /** `Shelley/Rules/Ledgers.hs:124-125` (cardano-ledger f649f975). */
  given shelleyDeleg: InjectLedgersFailure[ShelleyDelegPredFailure[Shelley], Shelley] =
    shelleyStyleThrough(InjectLedgerFailure.shelleyDelegs[ShelleyDelegPredFailure[Shelley]])

  /** `Allegra/Rules/Ledgers.hs:15` (cardano-ledger f649f975): the identity, the class's default. */
  given allegra: InjectLedgersFailure[ShelleyLedgersPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyLedgersPredFailure[Allegra]): LedgersPredFailure[Allegra] =
      failure

  /** `Allegra/Rules/Ledgers.hs:17-18` (cardano-ledger f649f975): `LedgerFailure`. */
  given allegraLedger: InjectLedgersFailure[ShelleyLedgerPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegra)

  /** `Allegra/Rules/Ledgers.hs:20-21` (cardano-ledger f649f975). */
  given allegraUtxow: InjectLedgersFailure[ShelleyUtxowPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraUtxow)

  /** `Allegra/Rules/Ledgers.hs:23-24` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectLedgerFailure.allegraShelleyUtxo]]), then wrapped.
    */
  def allegraShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Allegra]
  ): InjectLedgersFailure[ShelleyUtxoPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraShelleyUtxo(inject))

  /** `Allegra/Rules/Ledgers.hs:26-27` (cardano-ledger f649f975). */
  given allegraPpup: InjectLedgersFailure[ShelleyPpupPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraPpup)

  /** `Allegra/Rules/Ledgers.hs:29-30` (cardano-ledger f649f975). */
  given allegraDelegs: InjectLedgersFailure[ShelleyDelegsPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraDelegs[ShelleyDelegsPredFailure[Allegra]])

  /** `Allegra/Rules/Ledgers.hs:32-33` (cardano-ledger f649f975). */
  given allegraDelpl: InjectLedgersFailure[ShelleyDelplPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraDelegs[ShelleyDelplPredFailure[Allegra]])

  /** `Allegra/Rules/Ledgers.hs:35-36` (cardano-ledger f649f975). */
  given allegraPool: InjectLedgersFailure[ShelleyPoolPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraDelegs[ShelleyPoolPredFailure[Allegra]])

  /** `Allegra/Rules/Ledgers.hs:38-39` (cardano-ledger f649f975). */
  given allegraDeleg: InjectLedgersFailure[ShelleyDelegPredFailure[Allegra], Allegra] =
    shelleyStyleThrough(InjectLedgerFailure.allegraDelegs[ShelleyDelegPredFailure[Allegra]])

  /** `Mary/Rules/Ledgers.hs:15` (cardano-ledger f649f975): the identity, the class's default. */
  given mary: InjectLedgersFailure[ShelleyLedgersPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyLedgersPredFailure[Mary]): LedgersPredFailure[Mary] = failure

  /** `Mary/Rules/Ledgers.hs:17-18` (cardano-ledger f649f975): `LedgerFailure`. */
  given maryLedger: InjectLedgersFailure[ShelleyLedgerPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.mary)

  /** `Mary/Rules/Ledgers.hs:20-21` (cardano-ledger f649f975). */
  given maryUtxow: InjectLedgersFailure[ShelleyUtxowPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryUtxow)

  /** `Mary/Rules/Ledgers.hs:23-24` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectLedgerFailure.maryShelleyUtxo]]), then wrapped.
    */
  def maryShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Mary]
  ): InjectLedgersFailure[ShelleyUtxoPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryShelleyUtxo(inject))

  /** `Mary/Rules/Ledgers.hs:26-27` (cardano-ledger f649f975). */
  given maryPpup: InjectLedgersFailure[ShelleyPpupPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryPpup)

  /** `Mary/Rules/Ledgers.hs:29-30` (cardano-ledger f649f975). */
  given maryDelegs: InjectLedgersFailure[ShelleyDelegsPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryDelegs[ShelleyDelegsPredFailure[Mary]])

  /** `Mary/Rules/Ledgers.hs:32-33` (cardano-ledger f649f975). */
  given maryDelpl: InjectLedgersFailure[ShelleyDelplPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryDelegs[ShelleyDelplPredFailure[Mary]])

  /** `Mary/Rules/Ledgers.hs:35-36` (cardano-ledger f649f975). */
  given maryPool: InjectLedgersFailure[ShelleyPoolPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryDelegs[ShelleyPoolPredFailure[Mary]])

  /** `Mary/Rules/Ledgers.hs:38-39` (cardano-ledger f649f975). */
  given maryDeleg: InjectLedgersFailure[ShelleyDelegPredFailure[Mary], Mary] =
    shelleyStyleThrough(InjectLedgerFailure.maryDelegs[ShelleyDelegPredFailure[Mary]])

  /** `Alonzo/Rules/Ledgers.hs:48` (cardano-ledger f649f975): the identity, the class's default. */
  given alonzo: InjectLedgersFailure[ShelleyLedgersPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyLedgersPredFailure[Alonzo]): LedgersPredFailure[Alonzo] =
      failure

  /** `LedgerFailure . injectFailure` of LEDGER's injection of a failure `F`: the instances of
    * Alonzo's LEDGERS (`Alonzo/Rules/Ledgers.hs:50-84`, cardano-ledger f649f975), each one of the
    * failure types the reference lists, so that no other injection into LEDGER is lifted into
    * LEDGERS: Shelley's `AccountAlreadyRegistered`, which LEDGER injects under the later builds,
    * has none here, as in the reference.
    */
  private def alonzoThrough[F](
      inject: InjectLedgerFailure[F, Alonzo]
  ): InjectLedgersFailure[F, Alonzo] =
    new InjectLedgersFailure[F, Alonzo]:
      def injectFailure(failure: F): LedgersPredFailure[Alonzo] =
        ShelleyLedgersPredFailure.LedgerFailure(inject.injectFailure(failure))

  /** `Alonzo/Rules/Ledgers.hs:50-51` (cardano-ledger f649f975): `LedgerFailure`, Shelley's LEDGER
    * failure, which Conway's LEDGERS does not inject.
    */
  given alonzoLedger: InjectLedgersFailure[ShelleyLedgerPredFailure[Alonzo], Alonzo] =
    alonzoThrough(InjectLedgerFailure.alonzo)

  /** `Alonzo/Rules/Ledgers.hs:53-54` (cardano-ledger f649f975). */
  given alonzoUtxow: InjectLedgersFailure[AlonzoUtxowPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoUtxow[AlonzoUtxowPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:56-57` (cardano-ledger f649f975). */
  given alonzoShelleyUtxow: InjectLedgersFailure[ShelleyUtxowPredFailure[Alonzo], Alonzo] =
    alonzoThrough(InjectLedgerFailure.alonzoUtxow[ShelleyUtxowPredFailure[Alonzo]])

  /** `Alonzo/Rules/Ledgers.hs:59-60` (cardano-ledger f649f975). */
  given alonzoUtxo: InjectLedgersFailure[AlonzoUtxoPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoUtxow[AlonzoUtxoPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:62-63` (cardano-ledger f649f975). */
  given alonzoUtxos: InjectLedgersFailure[AlonzoUtxosPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoUtxow[AlonzoUtxosPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:65-66` (cardano-ledger f649f975). */
  given alonzoPpup: InjectLedgersFailure[ShelleyPpupPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoUtxow[ShelleyPpupPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:71-72` (cardano-ledger f649f975). */
  given alonzoAllegraUtxo: InjectLedgersFailure[AllegraUtxoPredFailure[Alonzo], Alonzo] =
    alonzoThrough(InjectLedgerFailure.alonzoUtxow[AllegraUtxoPredFailure[Alonzo]])

  /** `Alonzo/Rules/Ledgers.hs:74-75` (cardano-ledger f649f975). */
  given alonzoDelegs: InjectLedgersFailure[ShelleyDelegsPredFailure[Alonzo], Alonzo] =
    alonzoThrough(InjectLedgerFailure.alonzoDelegs[ShelleyDelegsPredFailure[Alonzo]])

  /** `Alonzo/Rules/Ledgers.hs:77-78` (cardano-ledger f649f975). */
  given alonzoDelpl: InjectLedgersFailure[ShelleyDelplPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoDelegs[ShelleyDelplPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:80-81` (cardano-ledger f649f975). */
  given alonzoPool: InjectLedgersFailure[ShelleyPoolPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoDelegs[ShelleyPoolPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:83-84` (cardano-ledger f649f975). */
  given alonzoDeleg: InjectLedgersFailure[ShelleyDelegPredFailure[Alonzo], Alonzo] = alonzoThrough(
    InjectLedgerFailure.alonzoDelegs[ShelleyDelegPredFailure[Alonzo]]
  )

  /** `Alonzo/Rules/Ledgers.hs:68-69` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectLedgerFailure.alonzoShelleyUtxo]]), then wrapped.
    */
  def alonzoShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Alonzo]
  ): InjectLedgersFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo] =
    new InjectLedgersFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Alonzo]): LedgersPredFailure[Alonzo] =
        ShelleyLedgersPredFailure.LedgerFailure(
          InjectLedgerFailure.alonzoShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Babbage/Rules/Ledgers.hs:46` (cardano-ledger f649f975): the identity, the class's default. */
  given babbage: InjectLedgersFailure[ShelleyLedgersPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyLedgersPredFailure[Babbage]): LedgersPredFailure[Babbage] =
      failure

  /** `LedgerFailure . injectFailure` of LEDGER's injection of a failure `F`: the instances of
    * Babbage's LEDGERS (`Babbage/Rules/Ledgers.hs:48-88`, cardano-ledger f649f975), each one of the
    * failure types the reference lists, so that no other injection into LEDGER is lifted into
    * LEDGERS: Shelley's `AccountAlreadyRegistered`, which LEDGER injects under the later builds,
    * has none here, as in the reference.
    */
  private def babbageThrough[F](
      inject: InjectLedgerFailure[F, Babbage]
  ): InjectLedgersFailure[F, Babbage] =
    new InjectLedgersFailure[F, Babbage]:
      def injectFailure(failure: F): LedgersPredFailure[Babbage] =
        ShelleyLedgersPredFailure.LedgerFailure(inject.injectFailure(failure))

  /** `Babbage/Rules/Ledgers.hs:48-49` (cardano-ledger f649f975): `LedgerFailure`, Shelley's LEDGER
    * failure, which Conway's LEDGERS does not inject.
    */
  given babbageLedger: InjectLedgersFailure[ShelleyLedgerPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbage)

  /** `Babbage/Rules/Ledgers.hs:51-52` (cardano-ledger f649f975). */
  given babbageUtxow: InjectLedgersFailure[BabbageUtxowPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[BabbageUtxowPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:54-55` (cardano-ledger f649f975). */
  given babbageAlonzoUtxow: InjectLedgersFailure[AlonzoUtxowPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[AlonzoUtxowPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:57-58` (cardano-ledger f649f975). */
  given babbageShelleyUtxow: InjectLedgersFailure[ShelleyUtxowPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[ShelleyUtxowPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:60-61` (cardano-ledger f649f975). */
  given babbageUtxo: InjectLedgersFailure[BabbageUtxoPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[BabbageUtxoPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:63-64` (cardano-ledger f649f975). */
  given babbageAlonzoUtxo: InjectLedgersFailure[AlonzoUtxoPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[AlonzoUtxoPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:66-67` (cardano-ledger f649f975). */
  given babbageAlonzoUtxos: InjectLedgersFailure[AlonzoUtxosPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[AlonzoUtxosPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:69-70` (cardano-ledger f649f975). */
  given babbagePpup: InjectLedgersFailure[ShelleyPpupPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[ShelleyPpupPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:75-76` (cardano-ledger f649f975). */
  given babbageAllegraUtxo: InjectLedgersFailure[AllegraUtxoPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageUtxow[AllegraUtxoPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:78-79` (cardano-ledger f649f975). */
  given babbageDelegs: InjectLedgersFailure[ShelleyDelegsPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageDelegs[ShelleyDelegsPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:81-82` (cardano-ledger f649f975). */
  given babbageDelpl: InjectLedgersFailure[ShelleyDelplPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageDelegs[ShelleyDelplPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:84-85` (cardano-ledger f649f975). */
  given babbagePool: InjectLedgersFailure[ShelleyPoolPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageDelegs[ShelleyPoolPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:87-88` (cardano-ledger f649f975). */
  given babbageDeleg: InjectLedgersFailure[ShelleyDelegPredFailure[Babbage], Babbage] =
    babbageThrough(InjectLedgerFailure.babbageDelegs[ShelleyDelegPredFailure[Babbage]])

  /** `Babbage/Rules/Ledgers.hs:72-73` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectLedgerFailure.babbageShelleyUtxo]]), then wrapped.
    */
  def babbageShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Babbage]
  ): InjectLedgersFailure[ShelleyUtxoPredFailure[Babbage], Babbage] =
    new InjectLedgersFailure[ShelleyUtxoPredFailure[Babbage], Babbage]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Babbage]): LedgersPredFailure[Babbage] =
        ShelleyLedgersPredFailure.LedgerFailure(
          InjectLedgerFailure.babbageShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Conway/Rules/Ledgers.hs:28` (cardano-ledger f649f975): the identity, the class's default. */
  given conway: InjectLedgersFailure[ShelleyLedgersPredFailure[Conway], Conway] with
    def injectFailure(failure: ShelleyLedgersPredFailure[Conway]): LedgersPredFailure[Conway] =
      failure

  /** `Conway/Rules/Ledgers.hs:30-31` (cardano-ledger f649f975): `LedgerFailure`. */
  given conwayLedger: InjectLedgersFailure[ConwayLedgerPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayLedgerPredFailure[Conway]): LedgersPredFailure[Conway] =
      ShelleyLedgersPredFailure.LedgerFailure(failure)

  /** `Conway/Rules/Ledgers.hs:33-58` and `:63-64` (cardano-ledger f649f975): UTXOW's failure and
    * each failure below it but Shelley's UTXO failure, `LedgerFailure . injectFailure`, as one
    * instance over UTXOW's injection ([[InjectUtxowFailure]]) through LEDGER's
    * ([[InjectLedgerFailure.conwayUtxow]]).
    */
  given conwayUtxow[F](using inject: InjectUtxowFailure[F, Conway]): InjectLedgersFailure[F, Conway]
  with
    def injectFailure(failure: F): LedgersPredFailure[Conway] =
      ShelleyLedgersPredFailure.LedgerFailure(
        InjectLedgerFailure.conwayUtxow[F].injectFailure(failure)
      )

  /** `Conway/Rules/Ledgers.hs:60-61` (cardano-ledger f649f975): Shelley's UTXO failures by the
    * build's injection into UTXO's ([[InjectLedgerFailure.conwayShelleyUtxo]]), then wrapped.
    */
  def conwayShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Conway]
  ): InjectLedgersFailure[ShelleyUtxoPredFailure[Conway], Conway] =
    new InjectLedgersFailure[ShelleyUtxoPredFailure[Conway], Conway]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Conway]): LedgersPredFailure[Conway] =
        ShelleyLedgersPredFailure.LedgerFailure(
          InjectLedgerFailure.conwayShelleyUtxo(inject).injectFailure(failure)
        )

  /** `Conway/Rules/Ledgers.hs:66-79` (cardano-ledger f649f975): CERTS's failure and each failure
    * below it, `LedgerFailure . injectFailure`, as one instance over CERTS's injection
    * ([[InjectCertsFailure]]) through LEDGER's ([[InjectLedgerFailure.conwayCerts]]).
    */
  given conwayCerts[F](using inject: InjectCertsFailure[F, Conway]): InjectLedgersFailure[F, Conway]
  with
    def injectFailure(failure: F): LedgersPredFailure[Conway] =
      ShelleyLedgersPredFailure.LedgerFailure(
        InjectLedgerFailure.conwayCerts[F].injectFailure(failure)
      )

  /** `Conway/Rules/Ledgers.hs:81-82` (cardano-ledger f649f975): `LedgerFailure . injectFailure`. */
  given conwayGov: InjectLedgersFailure[ConwayGovPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayGovPredFailure[Conway]): LedgersPredFailure[Conway] =
      ShelleyLedgersPredFailure.LedgerFailure(InjectLedgerFailure.conwayGov.injectFailure(failure))

  private def through[F](using
      inject: InjectLedgerFailure[F, Dijkstra]
  ): InjectLedgersFailure[F, Dijkstra] =
    new InjectLedgersFailure[F, Dijkstra]:
      def injectFailure(failure: F): LedgersPredFailure[Dijkstra] =
        ConwayLedgersPredFailure.LedgerFailureInLedgers(inject.injectFailure(failure))

  /** `Dijkstra/Rules/Ledgers.hs:25`, cardano-ledger cf400247: the identity on Conway's LEDGERS
    * failure.
    */
  given dijkstra: InjectLedgersFailure[ConwayLedgersPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ConwayLedgersPredFailure[Dijkstra]): LedgersPredFailure[Dijkstra] =
      failure

  /** `Dijkstra/Rules/Ledgers.hs:27-28`, cardano-ledger cf400247: `LedgerFailureInLedgers`. */
  given dijkstraLedger: InjectLedgersFailure[DijkstraLedgerPredFailure[Dijkstra], Dijkstra] =
    through(using InjectLedgerFailure.dijkstra)

  /** `Dijkstra/Rules/Ledgers.hs:30-31`, cardano-ledger cf400247. */
  given dijkstraUtxow: InjectLedgersFailure[DijkstraUtxowPredFailure[Dijkstra], Dijkstra] =
    through[DijkstraUtxowPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:33-34`, cardano-ledger cf400247. */
  given dijkstraBabbageUtxow: InjectLedgersFailure[BabbageUtxowPredFailure[Dijkstra], Dijkstra] =
    through[BabbageUtxowPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:36-37`, cardano-ledger cf400247. */
  given dijkstraAlonzoUtxow: InjectLedgersFailure[AlonzoUtxowPredFailure[Dijkstra], Dijkstra] =
    through[AlonzoUtxowPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:39-40`, cardano-ledger cf400247. */
  given dijkstraShelleyUtxow: InjectLedgersFailure[ShelleyUtxowPredFailure[Dijkstra], Dijkstra] =
    through[ShelleyUtxowPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:42-43`, cardano-ledger cf400247. */
  given dijkstraUtxo: InjectLedgersFailure[DijkstraUtxoPredFailure[Dijkstra], Dijkstra] =
    through[DijkstraUtxoPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:45-46`, cardano-ledger cf400247, on the constructors Dijkstra's
    * UTXO reaches.
    */
  given dijkstraBabbageUtxo: InjectLedgersFailure[DijkstraUtxo.BabbageFailure[Dijkstra], Dijkstra] =
    through[DijkstraUtxo.BabbageFailure[Dijkstra]](using
      InjectLedgerFailure.dijkstraUtxow[DijkstraUtxo.BabbageFailure[Dijkstra]](using
        InjectUtxowFailure.dijkstraUtxo[DijkstraUtxo.BabbageFailure[Dijkstra]](using
          InjectUtxoFailure.dijkstraBabbage
        )
      )
    )

  /** `Dijkstra/Rules/Ledgers.hs:48-49`, cardano-ledger cf400247, on the constructors Dijkstra's
    * UTXO reaches.
    */
  given dijkstraAlonzoUtxo: InjectLedgersFailure[DijkstraUtxo.AlonzoFailure[Dijkstra], Dijkstra] =
    through[DijkstraUtxo.AlonzoFailure[Dijkstra]](using
      InjectLedgerFailure.dijkstraUtxow[DijkstraUtxo.AlonzoFailure[Dijkstra]](using
        InjectUtxowFailure.dijkstraUtxo[DijkstraUtxo.AlonzoFailure[Dijkstra]](using
          InjectUtxoFailure.dijkstraAlonzo
        )
      )
    )

  /** `Dijkstra/Rules/Ledgers.hs:51-52`, cardano-ledger cf400247. */
  given dijkstraAlonzoUtxos: InjectLedgersFailure[AlonzoUtxosPredFailure[Dijkstra], Dijkstra] =
    through[AlonzoUtxosPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:54-55`, cardano-ledger cf400247. */
  given dijkstraUtxos: InjectLedgersFailure[ConwayUtxosPredFailure[Dijkstra], Dijkstra] =
    through[ConwayUtxosPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:57-58`, cardano-ledger cf400247, on the constructors Dijkstra's
    * UTXO reaches.
    */
  given dijkstraShelleyUtxo: InjectLedgersFailure[DijkstraUtxo.ShelleyFailure[Dijkstra], Dijkstra] =
    through[DijkstraUtxo.ShelleyFailure[Dijkstra]](using
      InjectLedgerFailure.dijkstraUtxow[DijkstraUtxo.ShelleyFailure[Dijkstra]](using
        InjectUtxowFailure.dijkstraUtxo[DijkstraUtxo.ShelleyFailure[Dijkstra]](using
          InjectUtxoFailure.dijkstraShelley
        )
      )
    )

  /** `Dijkstra/Rules/Ledgers.hs:60-61`, cardano-ledger cf400247, on the constructors Dijkstra's
    * UTXO reaches.
    */
  given dijkstraAllegraUtxo: InjectLedgersFailure[DijkstraUtxo.AllegraFailure[Dijkstra], Dijkstra] =
    through[DijkstraUtxo.AllegraFailure[Dijkstra]](using
      InjectLedgerFailure.dijkstraUtxow[DijkstraUtxo.AllegraFailure[Dijkstra]](using
        InjectUtxowFailure.dijkstraUtxo[DijkstraUtxo.AllegraFailure[Dijkstra]](using
          InjectUtxoFailure.dijkstraAllegra
        )
      )
    )

  /** `Dijkstra/Rules/Ledgers.hs:63-64`, cardano-ledger cf400247. */
  given dijkstraCerts: InjectLedgersFailure[ConwayCertsPredFailure[Dijkstra], Dijkstra] =
    through[ConwayCertsPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:66-67`, cardano-ledger cf400247. */
  given dijkstraCert: InjectLedgersFailure[ConwayCertPredFailure[Dijkstra], Dijkstra] =
    through[ConwayCertPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:69-70`, cardano-ledger cf400247. */
  given dijkstraDeleg: InjectLedgersFailure[ConwayDelegPredFailure[Dijkstra], Dijkstra] =
    through[ConwayDelegPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:72-73`, cardano-ledger cf400247. */
  given dijkstraShelleyPool
      : InjectLedgersFailure[DijkstraPoolPredFailure.ShelleyFailure[Dijkstra], Dijkstra] =
    through[DijkstraPoolPredFailure.ShelleyFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:75-76`, cardano-ledger cf400247. */
  given dijkstraGovCert: InjectLedgersFailure[DijkstraGovCertPredFailure[Dijkstra], Dijkstra] =
    through[DijkstraGovCertPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:78-79`, cardano-ledger cf400247. */
  given dijkstraConwayGov: InjectLedgersFailure[ConwayGovPredFailure[Dijkstra], Dijkstra] =
    through[ConwayGovPredFailure[Dijkstra]]

  /** `Dijkstra/Rules/Ledgers.hs:81-82`, cardano-ledger cf400247. */
  given dijkstraGov: InjectLedgersFailure[DijkstraGovPredFailure[Dijkstra], Dijkstra] =
    through[DijkstraGovPredFailure[Dijkstra]]

object ConwayLedgerPredFailure:
  given [E <: EraTag]: CanEqual[ConwayLedgerPredFailure[E], ConwayLedgerPredFailure[E]] =
    CanEqual.derived

object ShelleyLedgerPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyLedgerPredFailure[E], ShelleyLedgerPredFailure[E]] =
    CanEqual.derived

object ConwayLedgersPredFailure:
  given [E <: EraTag]: CanEqual[ConwayLedgersPredFailure[E], ConwayLedgersPredFailure[E]] =
    CanEqual.derived

object ShelleyLedgersPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyLedgersPredFailure[E], ShelleyLedgersPredFailure[E]] =
    CanEqual.derived
