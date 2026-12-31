// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, HardForkConfig}
import xyz.kd5ujc.scarab.consensus.HeaderRules.{ForecastReason, Outcome}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{EnvelopeError, Header, HeaderError, HeaderStructureProblem}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.ErasStates
import xyz.kd5ujc.scarab.protocol.Era

/** Headers judged from a ledger still in Byron. That ledger alone says how far it forecasts and in
  * which era a slot is (`oneForecast`, `HardFork/Combinator/Ledger.hs:499-562`); the range comes
  * first, then the envelope of every era, then the header's era, then the rules of that era
  * (`HeaderValidation.hs:364-376`, ouroboros-consensus 82ecba32).
  *
  * The anchor is the genesis of `fixtures/eras`: Byron epochs of 50 slots and k = 5, so its
  * forecast of Byron ends before slot 0 + 1 + 2k = 11, and Shelley's window is 75 slots. The slots
  * of the tables are worked out from those numbers by hand.
  */
class ByronAnchorHeaderRulesSuite extends FunSuite:
  private val setup = ErasStates.setup
  private val anchor = setup.mirrorStart
  private val parent = BlockRef(5, Bytes(Vector.fill(32)(7.toByte)), 3)

  /** The rules with Shelley from the epoch `shelley`, or learned from the ledger, which does not
    * know it at the genesis; `k` is of Byron's forecast only. With one k for both eras Shelley's
    * window, at least 3k slots, always ends after Byron's forecast of 2k: a greater `k` here only
    * holds the rule to the reference's source, where the two bounds are separate.
    */
  private def rules(shelley: Option[BigInt], k: BigInt): NodeHeaderRules[MirrorState] =
    val praos = setup.praos
    val span = praos.geometry.byron
    NodeHeaderRules[MirrorState](
      praos.copy(
        geometry = praos.geometry.copy(byron =
          span.copy(epochs = shelley.getOrElse(span.epochs), derived = shelley.isEmpty)
        ),
        forks = HardForkConfig.fromEpochs(shelley.map(Era.Shelley -> _).toMap)
      ),
      setup.globals,
      setup.byronRules.map(c =>
        c.copy(
          configuredShelleyEpoch = shelley,
          ledger = c.ledger.copy(genesis = c.ledger.genesis.copy(securityParam = k))
        )
      ),
      setup.handOver
    )

  private def captured(boundary: Boolean): Header.Byron =
    ErasStates.blocks
      .map(_.header)
      .collectFirst { case h: Header.Byron if h.boundary == boundary => h }
      .getOrElse(fail("no such Byron header"))

  private def main(slot: BigInt): Header =
    val h = captured(boundary = false)
    h.copy(
      epoch = slot / h.epochSlots,
      slotInEpoch = slot % h.epochSlots,
      blockNo = parent.blockNo + 1,
      prevHash = Some(parent.hash)
    )

  /** After a main block; `number` is the parent's there, and the next after a Shelley parent. Its
    * slot is put in an epoch other than 0, where a boundary header names the genesis and no block.
    */
  private def boundary(slot: BigInt, number: BigInt = parent.blockNo): Header =
    val h = captured(boundary = true)
    h.copy(
      epoch = slot,
      slotInEpoch = 0,
      epochSlots = 1,
      blockNo = number,
      prevHash = Some(parent.hash),
      genesisTag = false
    )

  private def shelley(slot: BigInt): Header =
    ErasStates.blocks.map(_.header).collectFirst { case h: Header.Shelley => h } match
      case Some(h) =>
        h.copy(slot = slot, blockNo = parent.blockNo + 1, prevHash = Some(parent.hash))
      case None => fail("no Shelley header")

  private def byronParent(r: NodeHeaderRules[MirrorState]): NodeHeaderState = r.at(anchor) match
    case b: NodeHeaderState.Byron => b.copy(previous = Some(parent))
    case other                    => fail(s"not a Byron header state: $other")

  private def shelleyParent(first: Option[BigInt], era: Era = Era.Shelley): NodeHeaderState =
    NodeHeaderState.Shelley(anchor.protocol, era, Some(parent), first)

  /** What decides a header. */
  private enum Decided derives CanEqual:
    /** No forecast reaches its slot. */
    case Range

    /** The view is of this era, not the header's. */
    case WrongEra(view: Era)

    /** The rules of its era, which the synthetic headers fail where they check a signature. */
    case OwnRules

    /** The anchor's view is Byron's and the parent is in Shelley. */
    case AnchorBehind

  private def decided(outcome: Outcome[NodeHeaderState]): Decided = outcome match
    case Outcome.Later(_: ForecastReason.Horizon)            => Decided.Range
    case Outcome.Later(_: ForecastReason.AnchorBehindParent) => Decided.AnchorBehind
    case Outcome.Invalid(HeaderError.Envelope(EnvelopeError.WrongEra(_, view, _, _))) =>
      Decided.WrongEra(view)
    case Outcome.Valid(_)                                              => Decided.OwnRules
    case Outcome.Invalid(HeaderError.Byron(_) | HeaderError.TPraos(_)) => Decided.OwnRules
    case Outcome.Invalid(
          HeaderError.Structure(_: HeaderStructureProblem.UnexpectedBoundarySlot)
        ) =>
      Decided.OwnRules
    case other => fail(s"unexpected outcome: $other")

  import Decided.{AnchorBehind, OwnRules, Range, WrongEra}
  private val inByron = WrongEra(Era.Byron)
  private val inShelley = WrongEra(Era.Shelley)

  /** Its name, the first Shelley epoch, k, and per slot what decides a Byron and a Shelley header.
    */
  private val tables: Vector[(String, Option[BigInt], BigInt, Vector[(Int, Decided, Decided)])] =
    Vector(
      (
        "its end not known",
        None,
        5,
        Vector((10, OwnRules, inByron), (11, Range, Range), (200, Range, Range))
      ),
      (
        "Shelley from slot 200, past Byron's forecast",
        Some(4),
        5,
        Vector(
          (10, OwnRules, inByron),
          (11, Range, Range),
          (199, Range, Range),
          (200, inShelley, OwnRules),
          (274, inShelley, OwnRules),
          (275, Range, Range)
        )
      ),
      (
        "Shelley from slot 50, its window ending within Byron's forecast of 201 slots",
        Some(1),
        100,
        Vector(
          (49, OwnRules, inByron),
          (50, inShelley, OwnRules),
          (124, inShelley, OwnRules),
          (125, Range, Range),
          (200, Range, Range),
          (201, Range, Range)
        )
      )
    )

  tables.foreach { (name, first, k, rows) =>
    val r = rules(first, k)
    def judged(previous: NodeHeaderState, h: Header) =
      decided(r.validate(anchor, None, previous, h))

    test(s"a Byron ledger, $name: the slot's era and the forecast's reach") {
      rows.foreach { (slot, byronHeader, shelleyHeader) =>
        val previous = byronParent(r)
        assertEquals(judged(previous, main(slot)), byronHeader, s"main, slot $slot")
        assertEquals(judged(previous, boundary(slot)), byronHeader, s"boundary, slot $slot")
        assertEquals(judged(previous, shelley(slot)), shelleyHeader, s"Shelley, slot $slot")
      }
    }

    test(s"a Byron ledger behind a Shelley parent, $name: the same view, and no PBFT state") {
      rows.foreach { (slot, byronHeader, shelleyHeader) =>
        val previous = shelleyParent(first)
        val expected = byronHeader match
          case OwnRules => AnchorBehind
          case other    => other
        assertEquals(judged(previous, main(slot)), expected, s"main, slot $slot")
        // none of the slots in Byron starts an epoch: Byron's envelope refuses the boundary block,
        // which takes no state of the parent
        assertEquals(
          judged(previous, boundary(slot, parent.blockNo + 1)),
          byronHeader,
          s"boundary, slot $slot"
        )
        assertEquals(judged(previous, shelley(slot)), shelleyHeader, s"Shelley, slot $slot")
      }
    }
  }

  test("a Shelley header after a parent of a later era waits for the ledger, once it is placed") {
    val r = rules(Some(4), 5)
    Vector(Era.Allegra, Era.Alonzo, Era.Babbage, Era.Conway).foreach { era =>
      def judged(h: Header) = r.validate(anchor, None, shelleyParent(Some(4), era), h)
      Vector(200, 274).foreach(slot =>
        assertEquals(decided(judged(shelley(slot))), AnchorBehind, s"$era, slot $slot")
      )
      assertEquals(decided(judged(shelley(10))), inByron)
      assertEquals(decided(judged(shelley(275))), Range)
      assertEquals(
        judged(shelley(200) match
          case h: Header.Shelley => h.copy(blockNo = 9)
          case other             => other),
        Outcome.Invalid(HeaderError.Structure(HeaderStructureProblem.BlockNumber(9, 4)))
      )
    }
  }

  test("the refusal for the era names the view's protocol version, Shelley's from its genesis") {
    val r = rules(Some(4), 5)
    def refused(h: Header) = r.validate(anchor, None, byronParent(r), h)
    assertEquals(
      refused(main(200)),
      Outcome.Invalid(HeaderError.Envelope(EnvelopeError.WrongEra(Era.Byron, Era.Shelley, 4, 2)))
    )
    assertEquals(
      refused(shelley(10)),
      Outcome.Invalid(HeaderError.Envelope(EnvelopeError.WrongEra(Era.Shelley, Era.Byron, 0, 0)))
    )
  }

  test("the range is judged before the envelope, and the envelope before the era") {
    val r = rules(Some(4), 5)
    def misnumbered(h: Header): Header = h match
      case b: Header.Byron   => b.copy(blockNo = 9)
      case s: Header.Shelley => s.copy(blockNo = 9)
    def number(expected: BigInt) = Outcome.Invalid(
      HeaderError.Structure(HeaderStructureProblem.BlockNumber(9, expected))
    )
    Vector(byronParent(r), shelleyParent(Some(4))).foreach { previous =>
      def judged(h: Header) = r.validate(anchor, None, previous, misnumbered(h))
      Vector(10, 200).foreach { slot =>
        assertEquals(judged(main(slot)), number(4))
        assertEquals(judged(shelley(slot)), number(4))
      }
      Vector(11, 199, 275).foreach { slot =>
        assertEquals(decided(judged(main(slot))), Range)
        assertEquals(decided(judged(shelley(slot))), Range)
      }
    }
    // a boundary block shares the number of a Byron main parent alone
    assertEquals(r.validate(anchor, None, byronParent(r), boundary(10, 9)), number(3))
    assertEquals(r.validate(anchor, None, shelleyParent(Some(4)), boundary(10, 9)), number(4))
  }

  test("a boundary block's slot is a rule of Byron: judged after the era") {
    val r = rules(Some(4), 5)
    def judged(slot: BigInt) = r.validate(anchor, None, byronParent(r), boundary(slot))
    assertEquals(
      judged(10),
      Outcome.Invalid(HeaderError.Structure(HeaderStructureProblem.UnexpectedBoundarySlot(10, 50)))
    )
    assertEquals(decided(judged(210)), inShelley)
    // it needs no state of the parent, so it is refused after a Shelley parent too
    assertEquals(
      r.validate(anchor, None, shelleyParent(Some(4)), boundary(10, parent.blockNo + 1)),
      judged(10)
    )
  }
