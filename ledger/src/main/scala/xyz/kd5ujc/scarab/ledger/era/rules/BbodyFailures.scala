// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import xyz.kd5ujc.scarab.ledger.{Nonce, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{Mismatch, PerasCert, Version}
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  Dijkstra,
  EraTag,
  Hash32,
  Mary,
  Shelley
}
import xyz.kd5ujc.scarab.plutus.ExUnits

// The failures and events of BBODY as the reference declares them (cardano-ledger 9df9f98c, the
// `Rules/Bbody.hs` of Shelley, Alonzo, Conway and Dijkstra; Conway's at f649f975, the same but for
// derived `Ord` instances and the units' `OrdExUnits`), with the injections of every rule below
// BBODY into Conway's and Dijkstra's and the embedding of LEDGERS in BBODY. A size is the reference's
// `Int` (a `Long` here), a header's version word a `Word32` (`Unsigned[W32]`), each mismatch at the
// reference's relation, and a block's units (`OrdExUnits`) the node's, as UTXO's failures hold them.

/** `data ShelleyBbodyPredFailure era` (`Shelley/Rules/Bbody.hs:99-107`, cardano-ledger 9df9f98c).
  */
enum ShelleyBbodyPredFailure[E <: EraTag]:
  /** The body's size (supplied) and the size its header declares (expected). */
  case WrongBlockBodySizeBBODY(mismatch: Mismatch[RelEQ, Long])

  /** The body's hash (supplied) and the hash its header declares (expected). */
  case InvalidBodyHashBBODY(mismatch: Mismatch[RelEQ, Hash32])
  case LedgersFailure(failure: LedgersPredFailure[E])

/** `data AlonzoBbodyPredFailure era` (`Alonzo/Rules/Bbody.hs:65-68`, cardano-ledger 9df9f98c). */
enum AlonzoBbodyPredFailure[E <: EraTag]:
  case ShelleyInAlonzoBbodyPredFailure(failure: ShelleyBbodyPredFailure[E])

  /** The units of the block's transactions (supplied) and the parameters' limit (expected). */
  case TooManyExUnits(mismatch: Mismatch[RelLTEQ, ExUnits])

/** `data ConwayBbodyPredFailure era` (`Conway/Rules/Bbody.hs:97-105`, cardano-ledger f649f975;
  * `:106-114` at 9df9f98c, whose units are `OrdExUnits`, the same units with an order), its
  * constructors in the order of their tags (0 to 5, `:125-132` at f649f975). 12.0's has neither
  * `TooManyExUnits` nor `BodyRefScriptsSizeTooBig`, tags 3 and 4 (`:88-93`, `:120-123`,
  * cardano-ledger 89d02d31), which its LEDGERS makes ([[ConwayLedgersPredFailure]]), and its rule
  * makes none.
  */
enum ConwayBbodyPredFailure[E <: EraTag]:
  case WrongBlockBodySizeBBODY(mismatch: Mismatch[RelEQ, Long])
  case InvalidBodyHashBBODY(mismatch: Mismatch[RelEQ, Hash32])
  case LedgersFailure(failure: LedgersPredFailure[E])
  case TooManyExUnits(mismatch: Mismatch[RelLTEQ, ExUnits])

  /** The reference scripts of the block (supplied) and the parameters' limit (expected). */
  case BodyRefScriptsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

  /** The header's protocol version (supplied) and the highest the node supports (expected). */
  case HeaderProtVerTooHigh(mismatch: Mismatch[RelLTEQ, Version])

/** `data DijkstraBbodyPredFailure era` (`Dijkstra/Rules/Bbody.hs:109-121`, cardano-ledger
  * df9c5805), its constructors in the order of their tags (0 to 9, `:159-169`): the block's
  * execution units and reference scripts are LEDGERS's failures since 24a556573b
  * ([[ConwayLedgersPredFailure]]); the five Leios certificate failures, 5 to 9, are cardano-ledger
  * 835d2863b's and f332c8262's, 5 `LeiosCertBlockHeaderFlagMismatch` since ledger #6336 (at
  * 7e72138b it was `LeiosCertMissing`, without a field).
  */
enum DijkstraBbodyPredFailure[E <: EraTag]:
  case WrongBlockBodySizeBBODY(mismatch: Mismatch[RelEQ, Long])
  case InvalidBodyHashBBODY(mismatch: Mismatch[RelEQ, Hash32])
  case LedgersFailure(failure: LedgersPredFailure[E])

  /** The body's Peras certificate and the header's previous nonce. */
  case PerasCertValidationFailed(cert: PerasCert, nonce: Nonce)

  /** The header's highest supported major version (supplied) and the parameters' major (expected).
    */
  case HeaderProtVerTooLow(mismatch: Mismatch[RelGTEQ, Unsigned[W32]])

  /** The header's flag says whether the body holds a Leios certificate, and the body disagrees:
    * whether it holds one (supplied) and the header's flag (expected), either way.
    */
  case LeiosCertBlockHeaderFlagMismatch(mismatch: Mismatch[RelEQ, Boolean])

  /** The body holds a Leios certificate and transactions. */
  case LeiosCertBlockBodyHasTxs()

  /** LEIOSCERT's failure. */
  case LeiosCertFailure(failure: DijkstraLeiosCertPredFailure[E])

  /** The body holds a Leios certificate, and the ledger state holds no announcement. */
  case LeiosCertWithoutEbAnnouncement()

  /** The body holds a Leios certificate of an endorser block that was not applied. */
  case LeiosCertEbNotApplied()

/** `EraRuleFailure "BBODY" era`: Shelley's (`Shelley/Rules/Bbody.hs:107`, cardano-ledger f649f975),
  * which Allegra and Mary take (`Allegra/Rules/Bbody.hs:13`, `Mary/Rules/Bbody.hs:13`), Alonzo's
  * (`Alonzo/Rules/Bbody.hs:76`, cardano-ledger f649f975), Babbage's Alonzo's
  * (`Babbage/Rules/Bbody.hs:22`), Conway's (`Conway/Rules/Bbody.hs:149`, cardano-ledger f649f975)
  * and Dijkstra's (`Dijkstra/Rules/Bbody.hs:146`, cardano-ledger 9df9f98c), the last two each its
  * own.
  */
type BbodyPredFailure[E <: EraTag] = E match
  case Shelley  => ShelleyBbodyPredFailure[Shelley]
  case Allegra  => ShelleyBbodyPredFailure[Allegra]
  case Mary     => ShelleyBbodyPredFailure[Mary]
  case Alonzo   => AlonzoBbodyPredFailure[Alonzo]
  case Babbage  => AlonzoBbodyPredFailure[Babbage]
  case Conway   => ConwayBbodyPredFailure[Conway]
  case Dijkstra => DijkstraBbodyPredFailure[Dijkstra]

/** `newtype ShelleyBbodyEvent era` (`Shelley/Rules/Bbody.hs:166-167`, cardano-ledger 9df9f98c). */
enum ShelleyBbodyEvent[E <: EraTag]:
  case LedgersEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.LedgersEvent[E])

/** `data AlonzoBbodyEvent era` (`Alonzo/Rules/Bbody.hs:72-73`, cardano-ledger 9df9f98c). */
enum AlonzoBbodyEvent[E <: EraTag]:
  case ShelleyInAlonzoEvent(event: ShelleyBbodyEvent[E])

/** `EraRuleEvent "BBODY" era`: Alonzo's at Conway (`Conway/Rules/Bbody.hs:151`, cardano-ledger
  * f649f975) and at Dijkstra (`Dijkstra/Rules/Bbody.hs:148`, cardano-ledger 9df9f98c). Alonzo's and
  * Babbage's BBODY have no such instance at f649f975; their event is Alonzo's all the same, the
  * `Event` of their rule (`type Event (BBODY era) = AlonzoBbodyEvent era`,
  * `Alonzo/Rules/Bbody.hs:240`, which Babbage runs, `Babbage/Era.hs:84`). Nor have Shelley's,
  * Allegra's and Mary's, whose event is Shelley's, the `Event` of Shelley's BBODY
  * (`Shelley/Rules/Bbody.hs:202`, cardano-ledger f649f975), which the three run
  * (`Shelley/Era.hs:191`, `Allegra/Era.hs:45`, `Mary/Era.hs:35`).
  */
type BbodyEvent[E <: EraTag] = E match
  case Shelley  => ShelleyBbodyEvent[Shelley]
  case Allegra  => ShelleyBbodyEvent[Allegra]
  case Mary     => ShelleyBbodyEvent[Mary]
  case Alonzo   => AlonzoBbodyEvent[Alonzo]
  case Babbage  => AlonzoBbodyEvent[Babbage]
  case Conway   => AlonzoBbodyEvent[Conway]
  case Dijkstra => AlonzoBbodyEvent[Dijkstra]

object ShelleyBbodyPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyBbodyPredFailure[E], ShelleyBbodyPredFailure[E]] =
    CanEqual.derived

object AlonzoBbodyPredFailure:
  given [E <: EraTag]: CanEqual[AlonzoBbodyPredFailure[E], AlonzoBbodyPredFailure[E]] =
    CanEqual.derived

object ConwayBbodyPredFailure:
  given [E <: EraTag]: CanEqual[ConwayBbodyPredFailure[E], ConwayBbodyPredFailure[E]] =
    CanEqual.derived

  /** `shelleyToConwayBbodyPredFailure` (`Conway/Rules/Bbody.hs:218-228`, cardano-ledger f649f975;
    * `:231-241` at 9df9f98c).
    */
  def shelleyToConwayBbodyPredFailure[E <: EraTag](
      failure: ShelleyBbodyPredFailure[E]
  ): ConwayBbodyPredFailure[E] = failure match
    case ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(m) => WrongBlockBodySizeBBODY(m)
    case ShelleyBbodyPredFailure.InvalidBodyHashBBODY(m)    => InvalidBodyHashBBODY(m)
    case ShelleyBbodyPredFailure.LedgersFailure(x)          => LedgersFailure(x)

  /** `alonzoToConwayBbodyPredFailure` (`Conway/Rules/Bbody.hs:230-235`, cardano-ledger f649f975;
    * `:243-248` at 9df9f98c).
    */
  def alonzoToConwayBbodyPredFailure[E <: EraTag](
      failure: AlonzoBbodyPredFailure[E]
  ): ConwayBbodyPredFailure[E] = failure match
    case AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(x) =>
      shelleyToConwayBbodyPredFailure(x)
    case AlonzoBbodyPredFailure.TooManyExUnits(m) => TooManyExUnits(m)

object DijkstraBbodyPredFailure:
  given [E <: EraTag]: CanEqual[DijkstraBbodyPredFailure[E], DijkstraBbodyPredFailure[E]] =
    CanEqual.derived

object ShelleyBbodyEvent:
  given [E <: EraTag]: CanEqual[ShelleyBbodyEvent[E], ShelleyBbodyEvent[E]] = CanEqual.derived

object AlonzoBbodyEvent:
  given [E <: EraTag]: CanEqual[AlonzoBbodyEvent[E], AlonzoBbodyEvent[E]] = CanEqual.derived

/** The constructors of Conway's BBODY failure that `conwayToDijkstraBbodyPredFailure` maps
  * (`Dijkstra/Rules/Bbody.hs:486-492`, cardano-ledger cf400247): `HeaderProtVerTooHigh`, which it
  * calls impossible, left out, by D7a's decision on the reference's partial injections (2026-11-20,
  * #85), and the units and the reference scripts, which Conway's BBODY no longer has at cf400247
  * (`Conway/Rules/Bbody.hs:88-93`, 24a556573b). Each payload is taken whole.
  */
type ConwayBbodyFailureInDijkstra[E <: EraTag] = ConwayBbodyPredFailure.WrongBlockBodySizeBBODY[E] |
  ConwayBbodyPredFailure.InvalidBodyHashBBODY[E] | ConwayBbodyPredFailure.LedgersFailure[E]

/** `conwayToDijkstraBbodyPredFailure` (`Dijkstra/Rules/Bbody.hs:486-492`, cardano-ledger cf400247),
  * on [[ConwayBbodyFailureInDijkstra]].
  */
def conwayToDijkstraBbodyPredFailure[E <: EraTag](
    failure: ConwayBbodyFailureInDijkstra[E]
): DijkstraBbodyPredFailure[E] = failure match
  case ConwayBbodyPredFailure.WrongBlockBodySizeBBODY(m) =>
    DijkstraBbodyPredFailure.WrongBlockBodySizeBBODY(m)
  case ConwayBbodyPredFailure.InvalidBodyHashBBODY(m) =>
    DijkstraBbodyPredFailure.InvalidBodyHashBBODY(m)
  case ConwayBbodyPredFailure.LedgersFailure(f) => DijkstraBbodyPredFailure.LedgersFailure(f)

/** `InjectRuleFailure "BBODY" f era` (`Conway/Rules/Bbody.hs:153-216`, cardano-ledger f649f975;
  * `Dijkstra/Rules/Bbody.hs:150-296`, cardano-ledger 9df9f98c): how era `E` 's BBODY reports a
  * failure `F` of its own or of a rule below it. Contravariant in `F`, as [[InjectLedgerFailure]]
  * is, so that an instance over a whole type or a union of constructors serves a predicate
  * declaring one of them.
  */
trait InjectBbodyFailure[-F, E <: EraTag]:
  def injectFailure(failure: F): BbodyPredFailure[E]

object InjectBbodyFailure:
  /** `LedgersFailure . injectFailure` of LEDGERS's injection of a failure `F`, at an era whose
    * BBODY is Shelley's: the reference lists here the failure types LEDGERS's injection lists at
    * the era, so one instance over LEDGERS's ([[InjectLedgersFailure]]) gives each of them and no
    * other.
    */
  private def shelleyStyleLedgers[F, E <: EraTag](inject: InjectLedgersFailure[F, E])(using
      bbody: BbodyPredFailure[E] =:= ShelleyBbodyPredFailure[E]
  ): InjectBbodyFailure[F, E] =
    new InjectBbodyFailure[F, E]:
      def injectFailure(failure: F): BbodyPredFailure[E] =
        bbody.flip(ShelleyBbodyPredFailure.LedgersFailure(inject.injectFailure(failure)))

  /** `Shelley/Rules/Bbody.hs:109`, cardano-ledger f649f975: the identity, the class's default. */
  given shelley: InjectBbodyFailure[ShelleyBbodyPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Shelley]): BbodyPredFailure[Shelley] =
      failure

  /** `Shelley/Rules/Bbody.hs:111-136`, cardano-ledger f649f975: LEDGERS's failure and each failure
    * below it, `LedgersFailure . injectFailure` (LEDGERS's own without the last, its identity): one
    * instance over Shelley's LEDGERS's ([[InjectLedgersFailure]]), whose instances are the failure
    * types the reference lists here.
    */
  given shelleyLedgers[F](using
      inject: InjectLedgersFailure[F, Shelley]
  ): InjectBbodyFailure[F, Shelley] = shelleyStyleLedgers(inject)

  /** `Allegra/Rules/Bbody.hs:15`, cardano-ledger f649f975: the identity, the class's default. */
  given allegra: InjectBbodyFailure[ShelleyBbodyPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Allegra]): BbodyPredFailure[Allegra] =
      failure

  /** `Allegra/Rules/Bbody.hs:17-42`, cardano-ledger f649f975: as Shelley's ([[shelleyLedgers]]),
    * over Allegra's LEDGERS's injection, whose instances are the failure types listed here,
    * Shelley's UTXO failures by the build's injection.
    */
  given allegraLedgers[F](using
      inject: InjectLedgersFailure[F, Allegra]
  ): InjectBbodyFailure[F, Allegra] = shelleyStyleLedgers(inject)

  /** `Mary/Rules/Bbody.hs:15`, cardano-ledger f649f975: the identity, the class's default. */
  given mary: InjectBbodyFailure[ShelleyBbodyPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Mary]): BbodyPredFailure[Mary] = failure

  /** `Mary/Rules/Bbody.hs:17-42`, cardano-ledger f649f975: as Shelley's ([[shelleyLedgers]]), over
    * Mary's LEDGERS's injection, whose instances are the failure types listed here, Shelley's UTXO
    * failures by the build's injection.
    */
  given maryLedgers[F](using
      inject: InjectLedgersFailure[F, Mary]
  ): InjectBbodyFailure[F, Mary] = shelleyStyleLedgers(inject)

  /** `Alonzo/Rules/Bbody.hs:78`, cardano-ledger f649f975: the identity, the class's default. */
  given alonzo: InjectBbodyFailure[AlonzoBbodyPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: AlonzoBbodyPredFailure[Alonzo]): BbodyPredFailure[Alonzo] = failure

  /** `Alonzo/Rules/Bbody.hs:80-81`, cardano-ledger f649f975: `ShelleyInAlonzoBbodyPredFailure`. */
  given alonzoShelley: InjectBbodyFailure[ShelleyBbodyPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Alonzo]): BbodyPredFailure[Alonzo] =
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(failure)

  /** `Alonzo/Rules/Bbody.hs:83-120`, cardano-ledger f649f975: LEDGERS's failure and each failure
    * below it, `ShelleyInAlonzoBbodyPredFailure . Shelley.LedgersFailure . injectFailure`
    * (LEDGERS's own without the last, its identity): one instance over Alonzo's LEDGERS's
    * ([[InjectLedgersFailure]]), whose instances are the failure types the reference lists here,
    * Shelley's UTXO failures by the build's injection.
    */
  given alonzoLedgers[F](using
      inject: InjectLedgersFailure[F, Alonzo]
  ): InjectBbodyFailure[F, Alonzo] with
    def injectFailure(failure: F): BbodyPredFailure[Alonzo] =
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
        ShelleyBbodyPredFailure.LedgersFailure(inject.injectFailure(failure))
      )

  /** `Babbage/Rules/Bbody.hs:24`, cardano-ledger f649f975: the identity, the class's default. */
  given babbage: InjectBbodyFailure[AlonzoBbodyPredFailure[Babbage], Babbage] with
    def injectFailure(failure: AlonzoBbodyPredFailure[Babbage]): BbodyPredFailure[Babbage] =
      failure

  /** `Babbage/Rules/Bbody.hs:26-27`, cardano-ledger f649f975: `ShelleyInAlonzoBbodyPredFailure`. */
  given babbageShelley: InjectBbodyFailure[ShelleyBbodyPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Babbage]): BbodyPredFailure[Babbage] =
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(failure)

  /** `Babbage/Rules/Bbody.hs:29-72`, cardano-ledger f649f975: as Alonzo's ([[alonzoLedgers]]), over
    * Babbage's LEDGERS's injection, whose instances are the failure types listed here.
    */
  given babbageLedgers[F](using
      inject: InjectLedgersFailure[F, Babbage]
  ): InjectBbodyFailure[F, Babbage] with
    def injectFailure(failure: F): BbodyPredFailure[Babbage] =
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
        ShelleyBbodyPredFailure.LedgersFailure(inject.injectFailure(failure))
      )

  /** `Conway/Rules/Bbody.hs:153`, cardano-ledger f649f975: the identity, the class's default. */
  given conway: InjectBbodyFailure[ConwayBbodyPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayBbodyPredFailure[Conway]): BbodyPredFailure[Conway] = failure

  /** `Conway/Rules/Bbody.hs:155-156`, cardano-ledger f649f975: `alonzoToConwayBbodyPredFailure`. */
  given conwayAlonzo: InjectBbodyFailure[AlonzoBbodyPredFailure[Conway], Conway] with
    def injectFailure(failure: AlonzoBbodyPredFailure[Conway]): BbodyPredFailure[Conway] =
      ConwayBbodyPredFailure.alonzoToConwayBbodyPredFailure(failure)

  /** `Conway/Rules/Bbody.hs:158-159`, cardano-ledger f649f975: `shelleyToConwayBbodyPredFailure`.
    */
  given conwayShelley: InjectBbodyFailure[ShelleyBbodyPredFailure[Conway], Conway] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Conway]): BbodyPredFailure[Conway] =
      ConwayBbodyPredFailure.shelleyToConwayBbodyPredFailure(failure)

  /** `Conway/Rules/Bbody.hs:161-216`, cardano-ledger f649f975: LEDGERS's failure and each failure
    * below it, `shelleyToConwayBbodyPredFailure . Shelley.LedgersFailure . injectFailure`, which is
    * Conway's `LedgersFailure` of LEDGERS's injection: one instance over LEDGERS's
    * ([[InjectLedgersFailure]]), the ones the reference lists here.
    */
  given conwayLedgers[F](using
      inject: InjectLedgersFailure[F, Conway]
  ): InjectBbodyFailure[F, Conway] with
    def injectFailure(failure: F): BbodyPredFailure[Conway] =
      ConwayBbodyPredFailure.LedgersFailure(inject.injectFailure(failure))

  /** `Dijkstra/Rules/Bbody.hs:150`, cardano-ledger 9df9f98c: the identity, the class's default. */
  given dijkstra: InjectBbodyFailure[DijkstraBbodyPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraBbodyPredFailure[Dijkstra]): BbodyPredFailure[Dijkstra] =
      failure

  /** `Dijkstra/Rules/Bbody.hs:203-204`, cardano-ledger 2db03976: LEIOSCERT's failure,
    * `LeiosCertFailure`.
    */
  given dijkstraLeiosCert: InjectBbodyFailure[DijkstraLeiosCertPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraLeiosCertPredFailure[Dijkstra]): BbodyPredFailure[Dijkstra] =
      DijkstraBbodyPredFailure.LeiosCertFailure(failure)

  /** `Dijkstra/Rules/Bbody.hs:152-153`, cardano-ledger 9df9f98c:
    * `conwayToDijkstraBbodyPredFailure`, on the constructors it maps
    * ([[ConwayBbodyFailureInDijkstra]]).
    */
  given dijkstraConway: InjectBbodyFailure[ConwayBbodyFailureInDijkstra[Dijkstra], Dijkstra] with
    def injectFailure(failure: ConwayBbodyFailureInDijkstra[Dijkstra]): BbodyPredFailure[Dijkstra] =
      conwayToDijkstraBbodyPredFailure(failure)

  /** `Dijkstra/Rules/Bbody.hs:158-159`, cardano-ledger 9df9f98c: `conwayToDijkstraBbodyPredFailure
    * . shelleyToConwayBbodyPredFailure`, which reaches only the three constructors that keep their
    * names, so it is written as their map.
    */
  given dijkstraShelley: InjectBbodyFailure[ShelleyBbodyPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ShelleyBbodyPredFailure[Dijkstra]): BbodyPredFailure[Dijkstra] =
      failure match
        case ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(m) =>
          DijkstraBbodyPredFailure.WrongBlockBodySizeBBODY(m)
        case ShelleyBbodyPredFailure.InvalidBodyHashBBODY(m) =>
          DijkstraBbodyPredFailure.InvalidBodyHashBBODY(m)
        case ShelleyBbodyPredFailure.LedgersFailure(x) =>
          DijkstraBbodyPredFailure.LedgersFailure(x)

  /** `Dijkstra/Rules/Bbody.hs:201-202`, cardano-ledger cf400247: `conwayToDijkstraBbodyPredFailure
    * . alonzoToConwayBbodyPredFailure`, which reaches no `HeaderProtVerTooHigh`: Shelley's through
    * [[dijkstraShelley]], the units as LEDGERS's `TooManyExUnits` (`LedgersFailure $ injectFailure
    * (TooManyExUnits m)`, `Conway/Rules/Bbody.hs:224-225`).
    */
  given dijkstraAlonzo: InjectBbodyFailure[AlonzoBbodyPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: AlonzoBbodyPredFailure[Dijkstra]): BbodyPredFailure[Dijkstra] =
      failure match
        case AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(x) =>
          dijkstraShelley.injectFailure(x)
        case AlonzoBbodyPredFailure.TooManyExUnits(m) =>
          DijkstraBbodyPredFailure.LedgersFailure(ConwayLedgersPredFailure.TooManyExUnits(m))

  /** `Dijkstra/Rules/Bbody.hs:161-296`, cardano-ledger 9df9f98c: LEDGERS's failure and each failure
    * below it, `conwayToDijkstraBbodyPredFailure . shelleyToConwayBbodyPredFailure . LedgersFailure
    * . injectFailure`, which is Dijkstra's `LedgersFailure` of LEDGERS's injection: one instance
    * over LEDGERS's twenty ([[InjectLedgersFailure]]), the ones the reference lists here.
    */
  given dijkstraLedgers[F](using
      inject: InjectLedgersFailure[F, Dijkstra]
  ): InjectBbodyFailure[F, Dijkstra] with
    def injectFailure(failure: F): BbodyPredFailure[Dijkstra] =
      DijkstraBbodyPredFailure.LedgersFailure(inject.injectFailure(failure))

/** `Embed ledgers (BBODY era)` (`Dijkstra/Rules/Bbody.hs:415-423`, cardano-ledger 9df9f98c): the
  * failures of LEDGERS in `LedgersFailure` and its events in `ShelleyInAlonzoEvent . LedgersEvent`.
  */
trait EmbedLedgersInBbody[E <: EraTag]:
  def wrapFailed(failure: LedgersPredFailure[E]): BbodyPredFailure[E]
  def wrapEvent(event: LedgersEvent[E]): BbodyEvent[E]

object EmbedLedgersInBbody:
  /** `Embed ledgers (BBODY era)` (`Shelley/Rules/Bbody.hs:287-298`, cardano-ledger f649f975):
    * `LedgersFailure` and `LedgersEvent`, at Shelley, Allegra and Mary, which run Shelley's BBODY.
    */
  given shelley: EmbedLedgersInBbody[Shelley] with
    def wrapFailed(failure: LedgersPredFailure[Shelley]): BbodyPredFailure[Shelley] =
      ShelleyBbodyPredFailure.LedgersFailure(failure)
    def wrapEvent(event: LedgersEvent[Shelley]): BbodyEvent[Shelley] =
      ShelleyBbodyEvent.LedgersEvent(event)

  given allegra: EmbedLedgersInBbody[Allegra] with
    def wrapFailed(failure: LedgersPredFailure[Allegra]): BbodyPredFailure[Allegra] =
      ShelleyBbodyPredFailure.LedgersFailure(failure)
    def wrapEvent(event: LedgersEvent[Allegra]): BbodyEvent[Allegra] =
      ShelleyBbodyEvent.LedgersEvent(event)

  given mary: EmbedLedgersInBbody[Mary] with
    def wrapFailed(failure: LedgersPredFailure[Mary]): BbodyPredFailure[Mary] =
      ShelleyBbodyPredFailure.LedgersFailure(failure)
    def wrapEvent(event: LedgersEvent[Mary]): BbodyEvent[Mary] =
      ShelleyBbodyEvent.LedgersEvent(event)

  /** `Embed ledgers (BBODY era)` (`Alonzo/Rules/Bbody.hs:245-255`, cardano-ledger f649f975):
    * `ShelleyInAlonzoBbodyPredFailure . Shelley.LedgersFailure` and `ShelleyInAlonzoEvent .
    * Shelley.LedgersEvent`, at Alonzo and at Babbage, which runs Alonzo's BBODY.
    */
  given alonzo: EmbedLedgersInBbody[Alonzo] with
    def wrapFailed(failure: LedgersPredFailure[Alonzo]): BbodyPredFailure[Alonzo] =
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
        ShelleyBbodyPredFailure.LedgersFailure(failure)
      )
    def wrapEvent(event: LedgersEvent[Alonzo]): BbodyEvent[Alonzo] =
      AlonzoBbodyEvent.ShelleyInAlonzoEvent(ShelleyBbodyEvent.LedgersEvent(event))

  given babbage: EmbedLedgersInBbody[Babbage] with
    def wrapFailed(failure: LedgersPredFailure[Babbage]): BbodyPredFailure[Babbage] =
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
        ShelleyBbodyPredFailure.LedgersFailure(failure)
      )
    def wrapEvent(event: LedgersEvent[Babbage]): BbodyEvent[Babbage] =
      AlonzoBbodyEvent.ShelleyInAlonzoEvent(ShelleyBbodyEvent.LedgersEvent(event))

  /** `Embed ledgers (BBODY era)` (`Conway/Rules/Bbody.hs:318-327`, cardano-ledger f649f975). */
  given conway: EmbedLedgersInBbody[Conway] with
    def wrapFailed(failure: LedgersPredFailure[Conway]): BbodyPredFailure[Conway] =
      ConwayBbodyPredFailure.LedgersFailure(failure)
    def wrapEvent(event: LedgersEvent[Conway]): BbodyEvent[Conway] =
      AlonzoBbodyEvent.ShelleyInAlonzoEvent(ShelleyBbodyEvent.LedgersEvent(event))

  given dijkstra: EmbedLedgersInBbody[Dijkstra] with
    def wrapFailed(failure: LedgersPredFailure[Dijkstra]): BbodyPredFailure[Dijkstra] =
      DijkstraBbodyPredFailure.LedgersFailure(failure)
    def wrapEvent(event: LedgersEvent[Dijkstra]): BbodyEvent[Dijkstra] =
      AlonzoBbodyEvent.ShelleyInAlonzoEvent(ShelleyBbodyEvent.LedgersEvent(event))
