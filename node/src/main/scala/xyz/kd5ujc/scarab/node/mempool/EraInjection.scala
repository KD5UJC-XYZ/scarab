// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.{Block, DetachedRecords, Tx}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** A transaction of the ledger's era: its parts, each as the bytes it was read from, with its flag,
  * and the transaction they make in that era.
  */
final case class EraTx(parts: Block.Transaction, tx: Tx)

/** A transaction in an era whose transactions the pool takes: one of an era from Shelley to Conway
  * as the flat decoders read it, with the era it is of, before it is read in the types of the
  * pool's ledger ([[Flat]]); one of an era from Shelley to Babbage read into its era's types
  * ([[InEarlier]]); one of Conway read into the era's types too, in the layout of a Conway ledger
  * ([[InConway]]); or one of Dijkstra in the era's types ([[InDijkstra]]). The pool judges and
  * holds the last three only ([[EraInjection.into]]).
  */
enum InEra:
  case Flat(of: Era, transaction: EraTx)
  case InEarlier(transaction: EarlierRead[?])
  case InConway(transaction: ConwayRead)
  case InDijkstra(transaction: DijkstraRead)

  /** The era it is of. */
  def era: Era = this match
    case Flat(era, _)    => era
    case InEarlier(read) => read.protocolEra
    case InConway(_)     => Era.Conway
    case InDijkstra(_)   => Era.Dijkstra

  /** The id, the hash of the body. */
  def id: Bytes = this match
    case Flat(_, t)       => t.parts.id
    case InEarlier(read)  => read.id
    case InConway(read)   => read.id
    case InDijkstra(read) => read.id

  /** The transaction as the reference writes it in its era, to relay, to list and to read again in
    * another ([[EraInjection.envelope]]; Dijkstra's mempool form, [[DijkstraRead.raw]]).
    */
  def raw: Bytes = this match
    case Flat(era, t)     => EraInjection.envelope(t.parts, era)
    case InEarlier(read)  => read.raw
    case InConway(read)   => read.raw
    case InDijkstra(read) => read.raw

/** How the mempool takes a transaction of another era than its ledger's, a submitted one or one it
  * holds when the ledger enters a new era. The two reference builds differ here, and the selected
  * build governs (REF-3, [[of]]):
  *
  *   - [[Translate]], cardano-node 11.1.3: the hard-fork combinator injects a transaction of an
  *     earlier era into each later era in turn (`matchPolyTx'`, `HardFork/Combinator/InjectTxs.hs:
  *     60-102`, ouroboros-consensus 82ecba32) with the era's `translateEra` (`hardForkInjectTxs`,
  *     `Cardano/CanHardFork.hs:182-224`), the same for a held transaction
  *     (`translateValidatedTx…Wrapper`, which keeps it validated). Byron cannot be injected
  *     (`cannotInjectTx`), and a later-era transaction is not injected at all.
  *   - [[Redecode]], cardano-node 11.2.1 and the Leios build: a transaction of any other era,
  *     earlier or later, is serialised in its era and decoded in the ledger's (`matchTx`,
  *     `HardFork/Combinator/InjectTxs.hs:215-247`, ouroboros-consensus 808e4005; the same file at
  *     2416493b); a held one is so too, and loses its validation (`rematchValidatedTxs`, lines
  *     75-193 at 808e4005).
  *
  * A transaction that does not reach the ledger's era is refused with the combinator's era
  * mismatch, which names the transaction's era: under [[Translate]] the era it was last translated
  * into (`ML x (Telescope.tip f)` after the steps that succeeded, `InjectTxs.hs:79-82`), under
  * [[Redecode]] the era it came in (`reject txEraNS`, `InjectTxs.hs:105-111` at 808e4005).
  */
enum EraInjection:
  case Translate
  case Redecode

  /** `t` in the era of the pool's ledger `ledger`, read in its types and its layout; or the
    * refusal: the era mismatch, naming the era the combinator names ([[EraInjection]]), or no
    * verdict where the node's two readings of a transaction of the ledger's era disagree. Only
    * [[Redecode]] reaches Dijkstra, or leaves it: [[Translate]] is cardano-node 11.1.3's, whose
    * node never enters it.
    */
  def into(t: InEra, ledger: PoolLedger): Either[Rejection, InEra] =
    def mismatch(era: Era): Rejection = Rejection.WrongEra(era.index, ledger.era)
    if t.era == ledger.era then EraInjection.projected(ledger, t)
    else
      this match
        case Translate =>
          ledger match
            case _: DijkstraLedger => Left(mismatch(t.era))
            // a transaction whose era the ledger's does not come after is not injected, and is
            // refused with its own era before it is read in its era's types
            case _ if !EraInjection.reaches(t.era, ledger.era) => Left(mismatch(t.era))
            case e: EarlierPoolLedger[?] =>
              EraInjection
                .own(t, e.layout)
                .flatMap(EraInjection.translate(_, ledger, e.layout).leftMap(mismatch))
            case c: ConwayPoolLedger =>
              EraInjection
                .own(t, c.layout)
                .flatMap(EraInjection.translate(_, ledger, c.layout).leftMap(mismatch))
        case Redecode => EraInjection.redecode(t, ledger)

  /** How a held transaction brought into a new era is validated there: under [[Translate]] it stays
    * validated and is applied again without the static checks (`InjectValidatedTx`,
    * `HardFork/Combinator/Mempool.hs:182-192`, ouroboros-consensus 82ecba32); under [[Redecode]] it
    * was decoded afresh and is applied with every check, as from a peer (`ApplyTxs`, `applyTx …
    * DoNotIntervene`, `HardFork/Combinator/Mempool.hs:198-222`, ouroboros-consensus 808e4005).
    */
  def revalidation: EraInjection.Revalidation = this match
    case Translate => EraInjection.Revalidation.Reapply
    case Redecode  => EraInjection.Revalidation.Apply

object EraInjection:
  /** How a held transaction that changed era is validated again. */
  enum Revalidation:
    case Reapply
    case Apply

  /** Where the mempool refuses a submitted transaction that does not reach the ledger's era. */
  enum Mismatch:
    /** In its first measure, before any wait: `txMeasurePhase1` throws the mismatch
      * (`HardFork/Combinator/Mempool.hs` 357-362, ouroboros-consensus 808e4005; 390 at 2416493b).
      */
    case InMeasure

    /** By the rules, in the timed step: both measures are nothing (`Measure.zero`,
      * `HardFork/Combinator/Mempool.hs` 371-376 and 416-421, ouroboros-consensus 82ecba32), so the
      * transaction waits for room and for time as any other, and `applyTx` refuses it (501-506).
      */
    case InRules

  object Mismatch:
    /** The place of the selected build (REF-3). */
    def of(build: ReferenceBuild): Mismatch = build match
      case ReferenceBuild.Release11_1 => InRules
      case ReferenceBuild.Release11_2 => InMeasure
      case ReferenceBuild.Leios       => InMeasure

  /** The injection of the selected build (REF-3): 11.1 is cardano-node 11.1.3's; 11.2 is
    * cardano-node 11.2.1's, and the Leios build's is the same code (`InjectTxs.hs` is the same file
    * at ouroboros-consensus 808e4005 and 2416493b).
    */
  def of(build: ReferenceBuild): EraInjection = build match
    case ReferenceBuild.Release11_1 => Translate
    case ReferenceBuild.Release11_2 => Redecode
    case ReferenceBuild.Leios       => Redecode

  /** The whole transaction of `era` as the reference writes it, to relay and to list: before Alonzo
    * the record `[body, witnesses, auxiliary data or null]` (`EncCBOR (ShelleyTx l era)`,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:247-262`, cardano-ledger f649f975), from
    * Alonzo the four items with the flag ([[Tx.envelope]]). Each part keeps the bytes it was read
    * from, as the ledger's memoized parts do.
    */
  def envelope(parts: Block.Transaction, era: Era): Bytes = era match
    case Era.Alonzo | Era.Babbage | Era.Conway | Era.Dijkstra => Tx.envelope(parts)
    case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary =>
      Bytes.fromArray(Array(0x83.toByte)) ++ parts.body ++ parts.witnesses ++
        parts.auxiliaryData.getOrElse(Bytes.fromArray(Array(0xf6.toByte)))

  /** The era of the witness, among those from Shelley to Babbage, after `era`: the next one before
    * Conway, none from Babbage, whose next is Conway.
    */
  private def successor[E <: EraTag](era: LedgerMempoolEra[E]): Option[LedgerMempoolEra[?]] =
    era match
      case LedgerMempoolEra.SShelley => Some(LedgerMempoolEra.SAllegra)
      case LedgerMempoolEra.SAllegra => Some(LedgerMempoolEra.SMary)
      case LedgerMempoolEra.SMary    => Some(LedgerMempoolEra.SAlonzo)
      case LedgerMempoolEra.SAlonzo  => Some(LedgerMempoolEra.SBabbage)
      case LedgerMempoolEra.SBabbage => None

  /** Whether the era `to` comes after `from`: an era from Shelley to Babbage after it, or Conway.
    */
  private def after[E <: EraTag](from: LedgerMempoolEra[E], to: Era): Boolean =
    to == Era.Conway || successor(from).exists(next =>
      EarlierEras.protocolEra(next) == to || after(next, to)
    )

  /** Whether 11.1's injection carries a transaction of `from` into `to`: `from` is an era from
    * Shelley to Babbage that `to` comes after.
    */
  private def reaches(from: Era, to: Era): Boolean =
    LedgerMempoolEra.of(from).exists(after(_, to))

  /** `t` read in the types of its own era, a pool's parameters in `layout`: a transaction of an era
    * from Shelley to Babbage as the flat decoders read it, by its era's decoders (no verdict where
    * they refuse what the flat ones read, [[EarlierUnjudged.Projection]]), and one of Conway by
    * Conway's ([[ConwayUnjudged.Projection]]); one in its era's types already as it is.
    */
  private def own(t: InEra, layout: StateLayout): Either[Rejection, InEra] = t match
    case InEra.Flat(era, flat) =>
      LedgerMempoolEra.of(era) match
        case Some(e) =>
          EarlierRead
            .of(e, flat.parts, layout)
            .bimap(
              c => Rejection.EarlierUnjudged(Some(flat.parts.id), EarlierUnjudged.Projection(c)),
              InEra.InEarlier(_)
            )
        case None =>
          era match
            case Era.Conway =>
              ConwayRead
                .of(flat, layout)
                .bimap(
                  c => Rejection.ConwayUnjudged(Some(flat.parts.id), ConwayUnjudged.Projection(c)),
                  InEra.InConway(_)
                )
            case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
                Era.Dijkstra =>
              Left(Rejection.WrongEra(era.index, era))
    case InEra.InEarlier(_) | InEra.InConway(_) | InEra.InDijkstra(_) => Right(t)

  /** `t`, of the ledger's era, read in the ledger's types and layout ([[EarlierPoolLedger.read]],
    * [[ConwayPoolLedger.read]]); one in its era's types already as it is.
    */
  private[mempool] def projected(ledger: PoolLedger, t: InEra): Either[Rejection, InEra] =
    def wrong: Rejection = Rejection.WrongEra(t.era.index, ledger.era)
    (ledger, t) match
      case (e: EarlierPoolLedger[?], InEra.Flat(_, flat)) => e.read(flat).map(InEra.InEarlier(_))
      case (e: EarlierPoolLedger[?], InEra.InEarlier(read)) =>
        e.ofEra(read).map(InEra.InEarlier(_)).toRight(wrong)
      case (c: ConwayPoolLedger, InEra.Flat(_, flat)) => c.read(flat).map(InEra.InConway(_))
      case (_: ConwayPoolLedger, InEra.InConway(_)) | (_: DijkstraLedger, InEra.InDijkstra(_)) =>
        Right(t)
      case (_: EarlierPoolLedger[?], InEra.InConway(_) | InEra.InDijkstra(_)) |
          (_: ConwayPoolLedger, InEra.InEarlier(_) | InEra.InDijkstra(_)) |
          (_: DijkstraLedger, InEra.Flat(_, _) | InEra.InEarlier(_) | InEra.InConway(_)) =>
        Left(wrong)

  /** `translateEra` of a transaction into each era after its own up to the ledger's
    * (`hardForkInjectTxs`, `Cardano/CanHardFork.hs:182-224`, ouroboros-consensus 82ecba32), each
    * step the era's translation through CBOR on the era's types ([[EarlierEras.next]]; the
    * instances of `Allegra/Translation.hs:74-76`, `Mary/Translation.hs:63-65`,
    * `Alonzo/Translation.hs:73-88`, `Babbage/Translation.hs:61-78`, `Conway/Translation.hs:89-103`,
    * cardano-ledger f649f975), a pool's parameters in `layout`. The id is the hash of the body,
    * whose bytes do not change (`mkShelleyTx`, `ShelleyHFC.hs:401-406`, ouroboros-consensus
    * 82ecba32). The era the mismatch names: the transaction's own, where the ledger's era does not
    * come after it, or the era it was last translated into, where a step is refused
    * (`InjectTxs.hs:79-82`).
    */
  private def translate(t: InEra, ledger: PoolLedger, layout: StateLayout): Either[Era, InEra] =
    t match
      case InEra.InEarlier(read) if after(read.era, ledger.era) => step(read, ledger, layout)
      case InEra.Flat(_, _) | InEra.InEarlier(_) | InEra.InConway(_) | InEra.InDijkstra(_) =>
        Left(t.era)

  private def step[E <: EraTag](
      read: EarlierRead[E],
      ledger: PoolLedger,
      layout: StateLayout
  ): Either[Era, InEra] =
    EarlierEras.next(read, layout) match
      case None => Left(read.protocolEra)
      case Some(EarlierEras.Translated.InConway(conway)) =>
        Either.cond(ledger.era == Era.Conway, InEra.InConway(conway), Era.Conway)
      case Some(EarlierEras.Translated.Earlier(next)) =>
        if next.protocolEra == ledger.era then Right(InEra.InEarlier(next))
        else step(next, ledger, layout)

  /** [[redecode]] into a Dijkstra ledger: Dijkstra's mempool decoder of the transaction serialised
    * in its era; the era the mismatch names is the transaction's.
    */
  private[mempool] def intoDijkstra(t: InEra): Either[Era, InEra] =
    DijkstraRead.submitted(t.raw).bimap(_ => t.era, InEra.InDijkstra(_))

  /** The transaction serialised in its era ([[InEra.raw]]) and decoded whole in the ledger's era,
    * with nothing left over (`deserialiseFromBytes fromCBOR`, `InjectTxs.hs:239-247` at
    * ouroboros-consensus 808e4005; the same file at 2416493b): by the era's decoders before Conway
    * ([[EarlierRead.of]]), Conway's as Conway's pool reads a submission
    * ([[ConwayPoolLedger.read]]), Dijkstra's by its mempool decoder (`decodeDijkstraTopTx`,
    * [[DijkstraRead.submitted]]). The era the mismatch names is the transaction's.
    */
  private def redecode(t: InEra, ledger: PoolLedger): Either[Rejection, InEra] =
    val from = t.era
    val mismatch: Rejection = Rejection.WrongEra(from.index, ledger.era)
    def parts(to: Era): Either[Rejection, Block.Transaction] =
      DetachedRecords.read(
        t.raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.transaction(to)
      )(_ => mismatch)(root => Tx.envelopeParts(root, to).leftMap(_ => mismatch))
    ledger match
      case _: DijkstraLedger => intoDijkstra(t).leftMap(_ => mismatch)
      case e: EarlierPoolLedger[?] =>
        parts(e.era).flatMap(p =>
          EarlierRead.of(e.eraOf, p, e.layout).bimap(_ => mismatch, InEra.InEarlier(_))
        )
      // Conway's as its pool reads a submission: the flat decoders first, whose refusal is the
      // mismatch, then Conway's, whose disagreement is no verdict ([[ConwayPoolLedger.read]])
      case c: ConwayPoolLedger =>
        parts(Era.Conway).flatMap(p =>
          Tx.fromBlock(p, Era.Conway)
            .leftMap(_ => mismatch)
            .flatMap(flat => c.read(EraTx(p, flat)).map(InEra.InConway(_)))
        )
