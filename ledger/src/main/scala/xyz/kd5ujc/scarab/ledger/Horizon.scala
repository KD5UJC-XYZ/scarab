// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.NonEmptyVector
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The hard-fork combinator's summary of the era history at a ledger tip (`Summary xs`,
  * `HardFork/History/Summary.hs`): the eras up to the one the tip is in, each with its start and
  * its end, and the parameters of each. The ledger translates a slot of a transaction's validity
  * interval to time through the `EpochInfo` that consensus builds from it (`summaryToEpochInfo`,
  * `HardFork/History/EpochInfo.hs`), so a slot the summary does not cover is a failure of the
  * translation (`TimeTranslationPastHorizon`, cardano-ledger `Alonzo/Plutus/TxInfo.hs`
  * `transValidityInterval`, `slotToPOSIXTime` in `libs/cardano-ledger-core/.../Plutus/TxInfo.hs`)
  * and not a time.
  *
  * Sources: ouroboros-consensus `82ecba329d7d054340bf707d44fe6e9ac27cec40` (4.2.1.0),
  * cardano-ledger `f649f9751074d2ab3de033fc3912f29c9862c1f5`.
  *
  * @param layout
  *   the state layout of the build whose history this is: it decides only how the summary is shown
  *   ([[pastHorizonText]]), never what the summary covers
  * @param eras
  *   the eras in order; every era but the last ends where the next begins, and the last is open
  *   only where the reference's is (`EraUnbounded`, never for a Cardano era)
  */
final case class Horizon(layout: StateLayout, eras: NonEmptyVector[Horizon.Era]):

  /** The time of the start of `slot` since the system start, in picoseconds, or none where the
    * summary does not cover it. This is the query that `epochInfoSlotToRelativeTime` runs,
    * `slotToWallclock` (`Qry.hs:628-632`, ouroboros-consensus 82ecba32): the slot must lie in an
    * era that has not ended (`ESlotLength` guards the upper bound as exclusive, so the slot at
    * which the last era ends is past the horizon).
    */
  def timePs(slot: BigInt): Option[BigInt] =
    eras.toVector.collectFirst {
      case era if era.covers(slot) =>
        era.start.timePs + (slot - era.start.slot) * era.params.slotLengthPs
    }

  /** The length of the slot `slot` in picoseconds where the summary covers it (`ESlotLength`). */
  def slotLengthPs(slot: BigInt): Option[BigInt] =
    eras.toVector.collectFirst { case era if era.covers(slot) => era.params.slotLengthPs }

  /** The text of the reference's `PastHorizonException` for `slot`: `show` of it, which the ledger
    * keeps as the `Text` of `TimeTranslationPastHorizon` (consensus `Shelley/Ledger/Ledger.hs`
    * `completeLedgerConfig`: `hoistEpochInfo (… T.pack . show …)`). It names the call stack of the
    * query, the expression and the summary, each as the build of [[layout]] has them.
    */
  def pastHorizonText(slot: BigInt): String =
    val expression =
      s"Some (EPair (ERelToAbsTime (ERelSlotToTime (EAbsToRelSlot (ELit (SlotNo $slot))))) " +
        s"(ESlotLength (ELit (SlotNo $slot))))"
    s"PastHorizon {pastHorizonCallStack = ${Horizon.callStack(layout)}, " +
      s"pastHorizonExpression = $expression, " +
      s"pastHorizonSummary = [${eras.toVector.map(_.show(layout)).mkString(",")}]}"

object Horizon:

  /** A point on the era history (`Bound`, `Summary.hs:82-88`, ouroboros-consensus 82ecba32): the
    * time since the system start in picoseconds, the slot, the epoch and the number of the next
    * Peras round, 0 while no era had any. The rounds are of Dijkstra alone, and only in
    * [[pastHorizonText]].
    */
  final case class Edge(
      timePs: BigInt,
      slot: BigInt,
      epoch: BigInt,
      nextPerasRound: BigInt = BigInt(0)
  ):

    /** `show` of the bound as the build of `layout` has it. 11.1.3's last field is the Peras round
      * of an era with rounds (`boundPerasRound`), none in every era up to Conway; 11.2.4's
      * (`Summary.hs:90-100`, ouroboros-consensus 88ae3dbc) and the Leios build's
      * (`Summary.hs:90-100`, ouroboros-consensus ee9649b0) is the number of the next round
      * (`boundNextPerasRound`), which an era without rounds leaves as it was.
      */
    def show(layout: StateLayout): String =
      val peras = layout match
        case StateLayout.Node11_1 => "boundPerasRound = MkPerasEnabled Nothing"
        case StateLayout.Node11_2 | StateLayout.Leios | StateLayout.Node12 =>
          s"boundNextPerasRound = PerasRoundNo $nextPerasRound"
      s"Bound {boundTime = RelativeTime ${showSeconds(timePs)}, boundSlot = SlotNo $slot, " +
        s"boundEpoch = EpochNo $epoch, $peras}"

  /** `EraParams` (`EraParams.hs`) of an era.
    *
    * @param epochSize
    *   slots in an epoch
    * @param slotLengthMillis
    *   length of a slot
    * @param safeZone
    *   `StandardSafeZone`: the slots after the tip up to which the era is certain to last
    * @param genesisWindow
    *   `GenesisWindow`
    * @param perasRoundLength
    *   `eraPerasRoundLength`: the slots of a Peras round, in an era that has them
    */
  final case class Params(
      epochSize: BigInt,
      slotLengthMillis: BigInt,
      safeZone: BigInt,
      genesisWindow: BigInt,
      perasRoundLength: Option[BigInt] = None
  ):
    def slotLengthPs: BigInt = slotLengthMillis * PsPerMilli

    /** `mkUpperBound` (`Summary.hs:125-141`, ouroboros-consensus 82ecba32): the bound at the start
      * of `epoch` of an era that starts at `start`, exactly. The reference multiplies the epochs by
      * the epoch length as a `Word64`, which wraps for a fork epoch configured near 2^64; the
      * horizon the ledger's rules read does not reproduce that wrap (#1233), though the answers to
      * the node's clients give the wrapped bounds: an approved deviation, recorded in
      * https://github.com/KD5UJC-XYZ/scarab/issues/1233#issuecomment-8073253124.
      */
    def boundAt(start: Edge, epoch: BigInt): Edge =
      val epochs = epoch - start.epoch
      val slots = epochs * epochSize
      Edge(
        start.timePs + slots * slotLengthPs,
        start.slot + slots,
        epoch,
        start.nextPerasRound + perasRoundLength.fold(BigInt(0))(slots / _)
      )

    /** `applySafeZone` of a standard safe zone: the bound of the first epoch boundary at or after
      * `from` plus the safe zone (`slotToEpochBound`: the slot rounded up to an epoch).
      */
    def safeEnd(start: Edge, from: BigInt): Edge =
      val slots = from + safeZone - start.slot
      boundAt(start, start.epoch + ceilDiv(slots, epochSize))

    def show: String =
      val rounds = perasRoundLength.fold("Nothing")(n => s"(Just (PerasRoundLength $n))")
      s"EraParams {eraEpochSize = EpochSize $epochSize, " +
        s"eraSlotLength = SlotLength ${showSeconds(slotLengthPs)}, " +
        s"eraSafeZone = StandardSafeZone $safeZone, " +
        s"eraGenesisWin = GenesisWindow {unGenesisWindow = $genesisWindow}, " +
        s"eraPerasRoundLength = MkPerasEnabled $rounds}"

  /** An era of the summary (`EraSummary`, `Summary.hs:198-205`, ouroboros-consensus 82ecba32); no
    * end is `EraUnbounded`.
    */
  final case class Era(start: Edge, end: Option[Edge], params: Params):

    /** Whether the translation of `slot` can be answered in this era. */
    def covers(slot: BigInt): Boolean = slot >= start.slot && end.forall(slot < _.slot)

    def show(layout: StateLayout): String =
      val ending = end.fold("EraUnbounded")(e => s"EraEnd (${e.show(layout)})")
      s"EraSummary {eraStart = ${start.show(layout)}, eraEnd = $ending, eraParams = ${params.show}}"

  /** What the ledger tip tells of the end of the era it is in (`TransitionInfo`,
    * `HardFork/Combinator/State/Infra.hs`).
    */
  enum Transition:
    /** The next era's start is not known: the tip's slot (none at Origin) fixes the safe zone. */
    case Unknown(tip: Option[BigInt])

    /** The next era starts at the epoch. */
    case Known(epoch: BigInt)

  /** The eras of the chain up to the tip's, without what the tip tells (`reconstructSummary` takes
    * the rest, [[Transition]], separately).
    *
    * @param layout
    *   the state layout of the build whose history this is ([[Horizon.layout]])
    * @param past
    *   the eras before the current one, each with its end
    * @param start
    *   where the current era starts
    * @param current
    *   the parameters of the current era
    * @param next
    *   the parameters of the era after the current one, where the code of the node has one
    */
  final case class History(
      layout: StateLayout,
      past: Vector[Era],
      start: Edge,
      current: Params,
      next: Option[Params]
  ):

    /** `reconstructSummary` (`State/Infra.hs:194-262`, ouroboros-consensus 82ecba32): the summary
      * at a tip whose era's end is `transition`.
      */
    def at(transition: Transition): Horizon =
      val tail: Vector[Era] = transition match
        case Transition.Known(epoch) =>
          val end = current.boundAt(start, epoch)
          // the safe zone of the next era applies from its start; without a next era in the
          // code only the current one is known (`ExactlyNil`)
          Era(start, Some(end), current) +: next.toVector.map(params =>
            Era(end, Some(params.safeEnd(end, end.slot)), params)
          )
        case Transition.Unknown(tip) =>
          // even a safe zone of zero starts at the slot after the tip
          val after = tip.fold(BigInt(0))(_ + 1)
          Vector(Era(start, Some(current.safeEnd(start, after)), current))
      Horizon(layout, NonEmptyVector.fromVectorUnsafe(past ++ tail))

  /** A history of one open-ended era from the start of time, with the parameters `params`. */
  def single(layout: StateLayout, params: Params): History =
    History(layout, Vector.empty, Edge(0, 0, 0), params, None)

  private val PsPerMilli = BigInt(1000000000)

  private def ceilDiv(a: BigInt, b: BigInt): BigInt = (a + (b - 1 - (a + b - 1).mod(b))) / b

  /** `show` of a `NominalDiffTime` of `ps` picoseconds, as Haskell prints it: the seconds with the
    * trailing zeros of the fraction dropped, then `s`.
    */
  private[ledger] def showSeconds(ps: BigInt): String =
    val whole = ps / BigInt("1000000000000")
    val fraction = (ps % BigInt("1000000000000")).toString.reverse.padTo(12, '0').reverse
    val trimmed = fraction.reverse.dropWhile(_ == '0').reverse
    if trimmed.isEmpty then s"${whole}s" else s"$whole.${trimmed}s"

  /** The `CallStack` of the reference's query, as `show` renders it: the frames from the query
    * through the epoch info of the hard-fork combinator and the `EpochInfo` API of cardano-slotting
    * to `slotToPOSIXTime` of the ledger. The source locations are those of the reference node's
    * build, the package names with the unit hashes of that build; each constant is what that
    * reference's refusal contains, byte for byte. It is the same on every path that translates a
    * transaction's time, the block rules and the mempool alike: the stack ends at the call in
    * `slotToPOSIXTime` (`Cardano/Ledger/Plutus/TxInfo.hs:164-171` at cardano-ledger f649f975,
    * `:165-172` at 29a7d656), which has no `HasCallStack`, so no frame of its callers is recorded.
    *
    *   - 11.1.3: ouroboros-consensus 4.2.1.0, cardano-slotting 0.2.2.0, cardano-ledger-core
    *     1.21.0.0; the stack starts at `runQuery`.
    *   - 11.2.4: ouroboros-consensus 5.5.0.0, cardano-slotting 0.2.2.0, cardano-ledger-core
    *     1.23.0.0; `runQuery` asks through two functions that record frames of their own, `tryEra`
    *     and `runQueryEraIndexed` (`Qry.hs:495-573`, ouroboros-consensus 88ae3dbc).
    *   - Leios (`rc-2026w51`): ouroboros-consensus 5.5.0.0 (`Qry.hs:495-573`, `EpochInfo.hs:30-41`,
    *     ouroboros-consensus ee9649b0), cardano-slotting 0.2.2.0, cardano-ledger-core 1.24.0.0
    *     (`Plutus/TxInfo.hs:165-172`, cardano-ledger 8261c3ff); the same call stack and lines as
    *     11.2.4 with the package unit hashes of the `rc-2026w51` `cardano-node` binary.
    *   - 12.0.0: ouroboros-consensus 6.1.0.0 (ea09ca5b), cardano-slotting 0.2.2.0,
    *     cardano-ledger-core 1.25.1.0 (48bf9494); the lines of the Leios build, whose `Qry.hs` and
    *     call in `TxInfo.hs` are the same, with the unit hashes read from the release's
    *     `cardano-node` binary. No refusal of a 12.0 node has been compared with it yet (#1979).
    */
  private def callStack(layout: StateLayout): String = layout match
    case StateLayout.Node11_1 => CallStack11_1
    case StateLayout.Node11_2 => CallStack11_2
    case StateLayout.Leios    => CallStackLeios
    case StateLayout.Node12   => CallStack12_0

  private lazy val CallStack11_1: String =
    stack(
      consensus = "ouroboros-consensus-4.2.1.0-FyOKMtU9KSI3k5ajYD0kou",
      slotting = "cardano-slotting-0.2.2.0-7HLAaDHPOB6J12nDlytzL1",
      ledger = "cardano-ledger-core-1.21.0.0-8OWkWokxAiZ2JD113WfJdK",
      queries = List(("runQuery", 487, 44, 52)),
      toUtcTime = 171
    )

  private lazy val CallStack11_2: String =
    stack(
      consensus = "ouroboros-consensus-5.5.0.0-Jjg3WwwE0176jH9IEZARBD",
      slotting = "cardano-slotting-0.2.2.0-1wtUZTqshiVLjB21eTdczq",
      ledger = "cardano-ledger-core-1.23.0.0-33DG9NEtJJ82oZYuLI5Znd",
      queries = List(
        ("tryEra", 505, 36, 42),
        ("runQueryEraIndexed", 539, 22, 40),
        ("runQuery", 571, 44, 52)
      ),
      toUtcTime = 172
    )

  private lazy val CallStackLeios: String =
    stack(
      consensus = "ouroboros-consensus-5.5.0.0-KbTGTUwyQLT7WgjfQ3yhCn",
      slotting = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ",
      ledger = "cardano-ledger-core-1.24.0.0-A3rJPweZE7YHoaUtsq0PCO",
      queries = List(
        ("tryEra", 505, 36, 42),
        ("runQueryEraIndexed", 539, 22, 40),
        ("runQuery", 571, 44, 52)
      ),
      toUtcTime = 172
    )

  private lazy val CallStack12_0: String =
    stack(
      consensus = "ouroboros-consensus-6.1.0.0-Y9r1WKO52VKv7WUkjpnab",
      slotting = "cardano-slotting-0.2.2.0-LFEebULID5i4Fey0BXHVOz",
      ledger = "cardano-ledger-core-1.25.1.0-9hyvysxFyJb4eBBbCuxUFt",
      queries = List(
        ("tryEra", 505, 36, 42),
        ("runQueryEraIndexed", 539, 22, 40),
        ("runQuery", 571, 44, 52)
      ),
      toUtcTime = 172
    )

  /** The frames of a build: its three packages, the functions of `Qry.hs` with the line and the
    * columns of each call, and the line of `slotToPOSIXTime` 's call in the ledger's `TxInfo.hs`.
    */
  private def stack(
      consensus: String,
      slotting: String,
      ledger: String,
      queries: List[(String, Int, Int, Int)],
      toUtcTime: Int
  ): String =
    def frame(
        name: String,
        pkg: String,
        module: String,
        file: String,
        line: Int,
        col: Int,
        end: Int
    ): String =
      s"""("$name",SrcLoc {srcLocPackage = "$pkg", srcLocModule = "$module", """ +
        s"""srcLocFile = "$file", srcLocStartLine = $line, srcLocStartCol = $col, """ +
        s"srcLocEndLine = $line, srcLocEndCol = $end})"
    val qry = "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History"
    val api = "src/Cardano/Slotting/EpochInfo/API.hs"
    val apiModule = "Cardano.Slotting.EpochInfo.API"
    val infoModule = "Ouroboros.Consensus.HardFork.History.EpochInfo"
    val inner = frame("epochInfoSlotToRelativeTime_", slotting, apiModule, api, 55, 5, 33)
    val use =
      frame("a use of `epochInfoSlotToRelativeTime_'", slotting, apiModule, api, 114, 31, 59)
    val asked = queries.map((name, line, col, end) =>
      frame(
        name,
        consensus,
        "Ouroboros.Consensus.HardFork.History.Qry",
        s"$qry/Qry.hs",
        line,
        col,
        end
      )
    )
    (asked ++ List(
      frame("interpretQuery", consensus, infoModule, s"$qry/EpochInfo.hs", 40, 48, 62),
      frame("interpretQuery'", consensus, infoModule, s"$qry/EpochInfo.hs", 35, 9, 24),
      inner,
      use,
      frame("epochInfoSlotToRelativeTime", slotting, apiModule, api, 130, 42, 69),
      inner,
      use,
      frame("epochInfoSlotToRelativeTime", slotting, apiModule, api, 95, 30, 57),
      frame(
        "epochInfoSlotToUTCTime",
        ledger,
        "Cardano.Ledger.Plutus.TxInfo",
        "src/Cardano/Ledger/Plutus/TxInfo.hs",
        toUtcTime,
        9,
        31
      )
    )).mkString("[", ",", "]")
