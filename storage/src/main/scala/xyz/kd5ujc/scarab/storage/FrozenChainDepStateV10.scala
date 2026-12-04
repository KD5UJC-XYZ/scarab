// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.codec.BinaryError
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.state.{PBftState, PraosState, TPraosState}
import xyz.kd5ujc.scarab.consensus.state.ChainDepState as LiveChainDepState

/** The chain-dependent state as the V10 sidecar names it, frozen. The re-pin of the Leios build to
  * rc-2026w48 and rc-2026w49 (#1573) made Praos2's state keep why nothing is certifiable
  * ([[Praos2.Certifiable]]) where it kept only the announcement; the live type's derived codec
  * changed with it, and so would the schema fingerprint of every V10 sidecar, of every build, had
  * the sidecar kept deriving its codec from the live type. The sidecar takes this codec instead,
  * whose shape and bytes are those V10 files are written with (the `CodecSuite` golden of the V10
  * sidecar schema guards it), as [[FrozenChainDepState]] does for the versions before.
  *
  * A V10 sidecar holds a chain-dependent state only as the state a chain still in Byron will start
  * Shelley from ([[SnapshotSidecar.Chain.InByron]]), and Byron hands over to TPraos, so no file
  * holds a Praos2 state there: written in this schema a Praos2 state keeps its announcement and
  * reads back through [[Praos2.State.apply]], which takes none as nothing announced.
  */
private[storage] object FrozenChainDepStateV10:
  import NodeCodecs.given

  /** Praos2's state as V10 named it, so the derived shape is
    * `State(praos:PraosState(...),announcement:Option[AnnouncedBy(...)])`.
    */
  final case class State(praos: PraosState, announcement: Option[Praos2.AnnouncedBy])

  /** Named as the live type was, so the derived shape is
    * `ChainDepState{PBft(...)|TPraos(...)|Praos(...)|Praos2(...)}`.
    */
  enum ChainDepState:
    case PBft(state: PBftState)
    case TPraos(state: TPraosState)
    case Praos(state: PraosState)
    case Praos2(state: State)

  private given Codec[State] = Codec.auto
  private val frozen: Codec[ChainDepState] = Codec.auto

  def live(state: ChainDepState): LiveChainDepState = state match
    case ChainDepState.PBft(s)   => LiveChainDepState.PBft(s)
    case ChainDepState.TPraos(s) => LiveChainDepState.TPraos(s)
    case ChainDepState.Praos(s)  => LiveChainDepState.Praos(s)
    case ChainDepState.Praos2(s) => LiveChainDepState.Praos2(Praos2.State(s.praos, s.announcement))

  def of(state: LiveChainDepState): ChainDepState = state match
    case LiveChainDepState.PBft(s)   => ChainDepState.PBft(s)
    case LiveChainDepState.TPraos(s) => ChainDepState.TPraos(s)
    case LiveChainDepState.Praos(s)  => ChainDepState.Praos(s)
    case LiveChainDepState.Praos2(s) => ChainDepState.Praos2(State(s.praos, s.announcement))

  val codec: Codec[LiveChainDepState] = new Codec[LiveChainDepState]:
    def write(out: Out, a: LiveChainDepState): Unit = frozen.write(out, of(a))
    def read(in: In): Either[BinaryError, LiveChainDepState] = frozen.read(in).map(live)
    def shape: String = frozen.shape
