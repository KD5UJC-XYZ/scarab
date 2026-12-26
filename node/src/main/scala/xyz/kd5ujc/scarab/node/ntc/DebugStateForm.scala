// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.ledger.state.{
  EpochState,
  EraTag,
  LedgerState,
  NewEpochState,
  PoolBlsKey,
  PoolParamsBlsKey,
  PulsingRewUpdate,
  RewardFreeVars,
  ShelleyBasedEra,
  SnapShot,
  SnapShots,
  StakePoolSnapShot
}
import xyz.kd5ujc.scarab.protocol.{NtcVersion, StateLayout}

/** The form `DebugNewEpochState` and `DebugEpochState` are answered in, by the state layout of the
  * reference build the node mirrors and the node-to-client version the connection negotiated.
  *
  * The 11.1 and Leios builds answer in their own layout at every version: the 11.1 build is the
  * reference that defines V16 to V22, and under the Leios build the two queries are written in its
  * layout at every version, V16 to V22 included (the #826 exception of 2026-11-22 in the decisions
  * register, `docs/decisions/networking-and-local-clients.md`). Under the 11.2 build, whose
  * reference defines V23 only, V23 is answered in the 11.2 layout as cardano-node 11.2.4 writes it
  * (`encodeShelleyResult`, ouroboros-consensus 88ae3dbc `Shelley/Ledger/Query.hs`), and V16 to V22,
  * which Scarab keeps offering, are answered as the cardano-node 11.1.3 server answers them, in the
  * 11.1 layout ([[Release11_1]]; the #1002 decisions of 2026-11-15 and 2026-12-19). The version is
  * the negotiated one, also inside `GetCBOR`, whose inner result is otherwise written at the latest
  * version.
  */
enum DebugStateForm:
  /** The state written in the layout it is held in. */
  case Own(layout: StateLayout)

  /** A state of the 11.2 layout written in the 11.1 layout ([[DebugStateForm.newEpochState11_1]]).
    */
  case Release11_1

  /** The layout the state is written in. */
  def written: StateLayout = this match
    case Own(layout) => layout
    case Release11_1 => StateLayout.Node11_1

object DebugStateForm:
  /** The form of the answers to a connection at `negotiated` of a node mirroring `layout`. */
  def of(layout: StateLayout, negotiated: NtcVersion): DebugStateForm = layout match
    case StateLayout.Node11_1 | StateLayout.Leios | StateLayout.Node12 => Own(layout)
    case StateLayout.Node11_2 =>
      if negotiated.number >= NtcVersion.V23.number then Own(layout) else Release11_1

  /** The queries whose answer is a ledger state. */
  enum Query:
    case DebugNewEpochState
    case DebugEpochState

  /** An answer to `query` at `version` written in the 11.1 layout from a state the node holds in
    * the 11.2 layout ([[Release11_1]]): what the node logs beside it, as the answer's bytes have no
    * place for it. The 11.1 layout leaves out the epoch at whose start the mark snapshot was taken,
    * which only the 11.2 layout records (`SnapShots.hs`, cardano-ledger 29a7d656); every other
    * place the 11.2 layout adds is empty before Dijkstra, which the 11.2 build refuses: the
    * committee's size and seats, and the pools' BLS keys.
    */
  final case class Rewritten(query: Query, version: NtcVersion)

  /** What to log beside the answer to `query`, a debug state query or not, written in `form` at the
    * negotiated `version`: something only for a debug state written in the 11.1 layout.
    */
  def rewritten(
      query: Option[Query],
      form: DebugStateForm,
      version: NtcVersion
  ): Option[Rewritten] =
    form match
      case Release11_1 => query.map(Rewritten(_, version))
      case Own(_)      => None

  /** The new-epoch state `nes` of the 11.2 layout as the 11.1 layout holds it ([[Rewritten]] says
    * what that leaves out). A part of another layout is kept as it is, so that the 11.1 codec
    * refuses it.
    */
  def newEpochState11_1[E <: EraTag](
      era: ShelleyBasedEra[E],
      nes: NewEpochState[E]
  ): NewEpochState[E] =
    val es = epochState11_1(era, nes.es)
    val layout = nes.layout match
      case NewEpochState.Layout.Node11_2(pd) => NewEpochState.Layout.Node11_1(pd)
      case other @ (NewEpochState.Layout.Node11_1(_) | NewEpochState.Layout.Leios(_) |
          NewEpochState.Layout.Node12(_)) =>
        other
    nes.copy(es = es, ru = nes.ru.map(pulsing), layout = layout)

  /** The epoch state `es` of the 11.2 layout as the 11.1 layout holds it. */
  def epochState11_1[E <: EraTag](era: ShelleyBasedEra[E], es: EpochState[E]): EpochState[E] =
    val snapshots = es.snapshots.layout match
      case SnapShots.Layout.Node11_2(_) => es.snapshots.copy(layout = SnapShots.Layout.Node11_1)
      case SnapShots.Layout.Node11_1 | _: SnapShots.CommitteeLayout => es.snapshots
    val ls = LedgerState
      .pState[E](using era)
      .modify(ps =>
        ps.copy(
          stakePools = ps.stakePools.transform((_, p) => p.copy(blsKey = key(p.blsKey))),
          future = ps.future.transform((_, p) => p.copy(blsKey = paramsKey(p.blsKey)))
        )
      )(es.ls)
    val written = snapshots.copy(
      mark = snapshot(snapshots.mark),
      set = snapshot(snapshots.set),
      go = snapshot(snapshots.go)
    )
    es.copy(ls = ls, snapshots = written)

  private def key(k: PoolBlsKey): PoolBlsKey = k match
    case PoolBlsKey.Node11_2 => PoolBlsKey.Node11_1
    case other @ (PoolBlsKey.Node11_1 | PoolBlsKey.Leios(_) | PoolBlsKey.Node12(_)) => other

  private def paramsKey(k: PoolParamsBlsKey): PoolParamsBlsKey = k match
    case PoolParamsBlsKey.Node11_2 => PoolParamsBlsKey.Node11_1
    case other @ (PoolParamsBlsKey.Node11_1 | PoolParamsBlsKey.Leios(_) |
        PoolParamsBlsKey.Node12(_)) =>
      other

  private def pool(p: StakePoolSnapShot): StakePoolSnapShot = p.copy(blsKey = key(p.blsKey))

  private def snapshot(s: SnapShot): SnapShot = s.copy(pools = s.pools.transform((_, p) => pool(p)))

  private def pulsing(ru: PulsingRewUpdate): PulsingRewUpdate = ru match
    case PulsingRewUpdate.Pulsing(snapshot, pulser) =>
      PulsingRewUpdate.Pulsing(snapshot, pulser.copy(free = free(pulser.free)))
    case complete @ PulsingRewUpdate.Complete(_) => complete

  private def free(f: RewardFreeVars): RewardFreeVars =
    val minimums = f.minimums match
      case RewardFreeVars.Minimums.Node11_2 => RewardFreeVars.Minimums.Node11_1
      case other @ (RewardFreeVars.Minimums.Node11_1 | RewardFreeVars.Minimums.Leios(_, _) |
          RewardFreeVars.Minimums.Node12(_, _)) =>
        other
    f.copy(
      minimums = minimums,
      pools = f.pools.transform((_, info) => info.copy(snapshot = pool(info.snapshot)))
    )
