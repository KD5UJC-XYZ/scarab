// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.DomainError

/** A part of the Dijkstra era ([[Era.Dijkstra]]) that this build names but does not implement yet,
  * and so refuses (#54). The node does not enter Dijkstra: these are refusals of data of that era
  * from a peer, a client or a file, never a verdict on it. Each part is removed by the stage of #54
  * that implements it.
  */
enum DijkstraNotYet extends DomainError:
  /** A Dijkstra ledger state in the Haskell `state` file layout of the cardano-node 11.1 line,
    * whose Dijkstra parameters (35, cardano-ledger f649f975) and state this build does not read or
    * write, or of the 11.2 line, which Scarab's 11.2 build does not follow into Dijkstra either;
    * the Leios build's layout reads and writes Dijkstra's state. Persisted formats.
    */
  case LedgerState

  /** A ledger rule of Dijkstra whose reference differs from Conway's: EPOCH, SNAP, POOL and
    * POOLREAP seat the Leios committee, and BBODY, LEDGER and UTXOW read Dijkstra's block body and
    * transactions (cardano-ledger 9df9f98c `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules`).
    * A decoded Dijkstra block or transaction reaches no rule. Ledger rules.
    */
  case Rules

  /** A pool's BLS key in a `StakePoolParams` in the Leios build's layout, the third of its ten
    * items from version 12 (cardano-ledger 9df9f98c `State/StakePool.hs:716-771`), read as the
    * node's pool parameters (`PoolParams`), which have no place for it; ten items whose third is
    * `null` are no key, and read. The state's parameters read and write it. Persisted formats.
    */
  case PoolParamsBlsKey

  /** A parameter update of a governance proposal in a Dijkstra state that sets a parameter Dijkstra
    * adds, update keys 34 to 56 (cardano-ledger 9df9f98c
    * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:798-1123`): a proposal's update
    * holds Conway's parameters only. Persisted formats.
    */
  case ParameterUpdate

  /** A Peras epoch context in the Peras state of the Leios build's layout that holds Dijkstra's
    * voting committee (`BoundedPerasEpochContext`, ouroboros-consensus 2416493b
    * `Peras/Context.hs:170-203`; Dijkstra's committee scheme `V1.PerasVotingCommitteeScheme`,
    * `Shelley/Node/Peras.hs:226-234`, which is `WFALS`, `Peras/Voting/V1.hs:39`): Peras is off in
    * the build, whose states hold no epoch context. Persisted formats.
    */
  case PerasEpochContext

  /** A pool's BLS key in a state of the 11.2 build's layout: `spsBlsKey` of a pool, `spssBlsKey` of
    * a stake snapshot's pool, or the fourth item of an `IndividualPoolStake` (cardano-ledger
    * 29a7d656 `State/StakePool.hs:220-262`, `State/SnapShots.hs:197`, `State/PoolDistr.hs:84-117`).
    * A key reaches the state only from a registration read at protocol 12
    * (`decodeStakePoolParamsFlat`, `State/StakePool.hs:686-765`), which the 11.2 build does not
    * reach: the build refuses Dijkstra, and holds these places only empty. Persisted formats.
    */
  case BlsKey

  /** A Leios voting committee in the stake snapshots of a state of the 11.2 build's layout: a mark
    * snapshot's committee size other than zero, or a seat in the set snapshot's committee
    * (cardano-ledger 29a7d656 `State/SnapShots.hs:378-470`). The size is a Dijkstra parameter, zero
    * before it, so the committee is empty in every state the 11.2 build reads. Persisted formats.
    */
  case LeiosCommittee

  def message: String = this match
    case LedgerState =>
      "a Dijkstra ledger state of the 11.1 or 11.2 layout is not read or written by this build"
    case Rules => "the ledger rules of Dijkstra are not implemented"
    case PoolParamsBlsKey =>
      "a pool's BLS key is not read into the node's pool parameters, which have no place for it"
    case ParameterUpdate =>
      "a Dijkstra parameter update in a governance proposal of the state is not read by this build"
    case PerasEpochContext =>
      "a Peras epoch context with Dijkstra's voting committee is not read by this build"
    case BlsKey =>
      "a pool's BLS key in a state of the 11.2 layout is not read by this build, which refuses Dijkstra"
    case LeiosCommittee =>
      "a Leios voting committee in a state of the 11.2 layout is not read by this build, which refuses Dijkstra"
