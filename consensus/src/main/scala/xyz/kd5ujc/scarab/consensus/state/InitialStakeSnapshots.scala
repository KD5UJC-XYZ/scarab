// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.state

import xyz.kd5ujc.scarab.consensus.ForkTrigger
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.ledger.state.SnapShots

/** `seedInitialStakeSnapshots` (ouroboros-consensus 88ae3dbc `Cardano/Node.hs:378-411`): the 11.2
  * build's consensus warms the stake snapshots of a chain that starts in a Shelley-based era, after
  * the ledger's injection of the genesis (`shelleyInjection`, `:929-947`), so that the genesis
  * stake is active from the first epochs. The mark holds the genesis stake already
  * ([[xyz.kd5ujc.scarab.ledger.rules.GenesisStart.resetStakeDistribution]]); by the start era's own
  * trigger (`perEraTriggers`, `:918-926`) it is rotated into the set position, and the set into the
  * go, as SNAP rotates them:
  *
  *   - an era entered at epoch 0 (`TriggerHardForkAtEpoch (EpochNo 0)`): go = set = mark;
  *   - at epoch 1: set = mark;
  *   - at any other epoch, or by version (`CardanoTriggerHardForkAtDefaultVersion`): unchanged.
  *
  * It runs once, on the state of the era the chain starts in (`mkInitExtLedgerStateCardano`,
  * `:883-886`), never at a later era's translation. Before Dijkstra the mark's committee size is
  * zero, so the set's committee is empty whatever the maximum key age (`mkSetSnapShot`,
  * cardano-ledger 29a7d656 `State/SnapShots.hs:499-516`), which the 11.2 layout holds by having no
  * place for it.
  *
  * Only the 11.2 build's consensus has the step: 11.1.3's (ouroboros-consensus 82ecba32) has none,
  * and the Leios build seeds its snapshots in the ledger's `resetStakeDistribution` instead.
  */
object InitialStakeSnapshots:

  /** The state `start` of the era a chain starts in, its snapshots seeded by that era's `trigger`
    * when they are in the 11.2 layout.
    */
  def seed(trigger: ForkTrigger, start: EraNes): EraNes = start match
    case i: EraNes.InEra[e] =>
      val snapshots = i.nes.es.snapshots
      val seeded = snapshots.layout match
        case SnapShots.Layout.Node11_2(_)                          => byTrigger(trigger, snapshots)
        case SnapShots.Layout.Node11_1 | _: SnapShots.Layout.Leios => snapshots
      EraNes.InEra(i.era, i.nes.copy(es = i.nes.es.copy(snapshots = seeded)))

  private def byTrigger(trigger: ForkTrigger, s: SnapShots): SnapShots = trigger match
    case ForkTrigger.AtEpoch(epoch) if epoch == 0          => seedGo(seedSet(s))
    case ForkTrigger.AtEpoch(epoch) if epoch == 1          => seedSet(s)
    case ForkTrigger.AtEpoch(_) | ForkTrigger.AtVersion(_) => s

  // `mkSetSnapShot (ss ^. ssStakeMarkL) maxKeyAge` and `mkGoSnapShot (ss ^. ssStakeSetL)`
  private def seedSet(s: SnapShots): SnapShots = s.copy(set = s.mark)
  private def seedGo(s: SnapShots): SnapShots = s.copy(go = s.set)
