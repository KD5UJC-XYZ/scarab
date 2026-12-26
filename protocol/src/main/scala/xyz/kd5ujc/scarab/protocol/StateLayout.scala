// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.{Eq, Show}

/** The layout of the reference's `state` file that a reference build writes (#826). Several builds
  * can share one ([[StateLayout.of]]): a build names what the operator runs, a layout what the
  * bytes are.
  */
enum StateLayout derives CanEqual:
  /** The cardano-node 11.1 line (cardano-ledger f649f975, ouroboros-consensus 82ecba32): an
    * `ExtLedgerState` of two parts (`Ledger/Extended.hs:233-248`). Its Dijkstra state is not read
    * or written ([[DijkstraNotYet.LedgerState]]).
    */
  case Node11_1

  /** The Leios build at rc-2026w49 (cardano-ledger fa5547e6, ouroboros-consensus 34a515b8): an
    * `ExtLedgerState` of three parts, the third the Peras state (`Ledger/Extended.hs:410-433`), and
    * era states that differ from 11.1's in every Shelley-based era. Its Dijkstra state is read and
    * written. It is not the layout of rc-2026w47 and earlier (cardano-ledger 9df9f98c), which no
    * build reads since the re-pin (#1573).
    */
  case Leios

  /** The cardano-node 11.2 line, 11.2.4 (cardano-ledger 29a7d656 for the state's records,
    * ouroboros-consensus 88ae3dbc): the 11.1 envelope and versions, the Leios layout's three-part
    * `ExtLedgerState`, four-item bounds and Peras state, and stake pools and snapshots with the
    * places of a pool's BLS key and of the Leios committee, which before Dijkstra are empty.
    */
  case Node11_2

  /** The cardano-node 12.0 line, 12.0.0 (cardano-ledger 89d02d31 and, for core, api, mary and
    * allegra, 48bf9494; ouroboros-consensus ea09ca5b): the records of the Leios layout, under
    * version 3 of the file (`Storage/LedgerDB/Snapshots.hs:463-478`, which reads no other), and in
    * the tables beside it a packed form of its own for an output's assets (`Mary/Value.hs:509-545,
    * 800-925`). A state of it is never read as the Leios build's, nor the other way round: the two
    * builds follow other rules (#1979).
    */
  case Node12

object StateLayout:
  /** The layout `build` writes: every build's is read and written. The rules that follow a build
    * build their records in it; this node follows those of every build but 12.0, whose rules it
    * does not have yet and which it refuses to run (#1979).
    */
  def of(build: ReferenceBuild): StateLayout = build match
    case ReferenceBuild.Release11_1 => Node11_1
    case ReferenceBuild.Release11_2 => Node11_2
    case ReferenceBuild.Leios       => Leios
    case ReferenceBuild.Release12_0 => Node12

  given Eq[StateLayout] = Eq.fromUniversalEquals
  given Show[StateLayout] = Show.fromToString

/** A part of a record of the ledger or consensus state that the layout decides: a closed enum with
  * a case per layout that holds that layout's fields. A value says which layout it is in, and a
  * codec writes only parts of its own layout: there is no conversion between layouts.
  */
trait LayoutPart:
  def stateLayout: StateLayout
