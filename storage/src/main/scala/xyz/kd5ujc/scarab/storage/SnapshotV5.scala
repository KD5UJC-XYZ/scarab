// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.codec.DomainError
import cats.syntax.all.*
import java.nio.ByteBuffer
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras, Praos2}
import xyz.kd5ujc.scarab.consensus.state.{
  ByronMirror,
  ChainDepState,
  ConsensusMirrorEnv,
  EraLedgerState,
  ExtLedgerState,
  MirrorExtras,
  MirrorProvenance,
  MirrorState,
  MirrorStep,
  RestoredParams,
  ShelleyLedgerState,
  StateMirror,
  StateMirrorError,
  Telescope
}
import xyz.kd5ujc.scarab.ledger.{FileKind, FormatVersion, ProtocolParams, StorageError, Utxo}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.{
  EpochState,
  EraTag,
  GovState,
  LedgerState,
  NewEpochState,
  ShelleyBasedEra,
  UTxOState,
  UtxoTables
}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellLedgerFile, HaskellState, ReferenceLayout}

/** The snapshot of format version 5, the Haskell ledger state with a sidecar, and the body of the
  * versions after it ([[SnapshotV7]], [[SnapshotV8]], [[SnapshotV9]] and the current
  * [[SnapshotV10]]), which put a checkpoint binding (and from V10 the reference build) in front of
  * it:
  *
  * {{{
  * "SCRBSNP5" | sidecar length u32 | sidecar | Haskell state bytes
  * sidecar = schema fingerprint[8] | Codec of SnapshotSidecar
  * }}}
  *
  * The Haskell state bytes are the `state` file of the reference (`[1, ExtLedgerState]`, written by
  * [[HaskellLedgerFile]]) of the chain's [[MirrorState]], less the UTxO, whose entries stay in the
  * RocksDB store (the file has `map(0)` there, as the reference's `state` file does). The chain
  * still in Byron has no Haskell section: the sidecar holds the Byron state and what Shelley will
  * start from. The checksum that closes the file is the store's ([[FileLedgerSnapshots]]).
  *
  * The state is written as it is held and read back as it is: no conversion of any kind. What the
  * Haskell section has no place for is the sidecar's: the UTxO set's handle, the node's bookkeeping
  * (the extras), and the parameters in force and the previous ones, which the sidecar holds as the
  * node's full set (a Shelley-based era's `PParams` in the Haskell section has only its own
  * fields).
  *
  * Version 4 differed in the sidecar only: its extras held the old rules' bookkeeping (the reward
  * draft, the attributed amounts, the pool details of the snapshots, the parameter fields of other
  * eras) and, in Byron, the flat ledger state, none of which the era-indexed rules keep. Files of
  * versions 1 to 4 are recognized as retired by [[SnapshotMigration]] before stores open.
  *
  * A V5 file is read only to be migrated ([[SnapshotV7.fromV5]]): the body after its magic becomes
  * the body of the V7 file byte for byte, so the sidecar and Haskell readers here are those of all
  * versions. V5 and V7 sidecars have the frozen schema [[SnapshotSidecarV7]], V8 sidecars the
  * frozen [[SnapshotSidecarV8]] and V9 sidecars the frozen [[SnapshotSidecarV9]], all three read
  * into the frozen types of [[FrozenSidecar]], and V10 sidecars the current one
  * ([[SnapshotSidecar]]): which frozen one a previous body is read with is its [[Schema]], and the
  * fingerprint goldens of all four (`CodecSuite`) keep guarding them. The Haskell section is read
  * and written with the codec of the configured reference build ([[ReferenceLayout]]); the bodies
  * before V10 hold 11.1-layout bytes only.
  */
object SnapshotV5:
  val Magic: Array[Byte] = "SCRBSNP5".getBytes("US-ASCII")

  /** The frozen sidecar schema the body of a previous version is read with. */
  private[storage] enum Schema:
    /** [[SnapshotSidecarV7]], of a file of version `found` (V5 or V7). */
    case V7(found: FormatVersion)

    /** [[SnapshotSidecarV8]]. */
    case V8

    /** [[SnapshotSidecarV9]], of a V9 file. */
    case V9

  /** Magic and the length of the sidecar. */
  private val HeaderSize = Magic.length + 4

  /** The sidecar and the Haskell section of a snapshot (the body the V5 to V10 files share), the
    * Haskell section in the layout of `layout`, or the refusal of the state.
    */
  private[storage] def parts(
      snapshot: StateSnapshot[MirrorState],
      layout: ReferenceLayout
  ): Either[SnapshotRefusal, (SnapshotSidecar, Bytes)] =
    val m = snapshot.state
    def sidecar(chain: SnapshotSidecar.Chain) =
      SnapshotSidecar(
        snapshot.anchor,
        m.provenance.observed,
        m.provenance.gaps,
        chain
      )
    (m.extras, m.ext.ledgerState.state) match
      case (
            MirrorExtras.InByron(pending, follow, protocol),
            EraLedgerState.ByronCurrent(b)
          ) =>
        Right(
          sidecar(SnapshotSidecar.Chain.InByron(pending, ConsensusExtras(follow, b, protocol))) ->
            Bytes.empty
        )
      case (shelley: MirrorExtras.InShelley, i: EraLedgerState.InShelleyEra[e]) =>
        // a Dijkstra state's records are its parameters over those of the sidecar it was restored
        // from ([[RestoredParams]])
        def sidecarParams[E <: EraTag](
            era: ShelleyBasedEra[E],
            gov: GovState[E]
        ): (ProtocolParams, Option[ProtocolParams]) =
          given ShelleyBasedEra[E] = era
          era match
            case ShelleyBasedEra.SDijkstra => RestoredParams.written(gov, m.restored)
            case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
                ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
              (EraLedger.curPParams(gov), Some(EraLedger.prevPParams(gov)))
        val (params, prevParams) = sidecarParams(i.era, i.state.nes.es.ls.utxo.gov)
        for
          file <- HaskellLedgerFile
            .of(m.ext)
            .leftMap(e => SnapshotRefusal.Mirror(StateMirrorError.Telescope(e)))
          haskell <- layout.encode(file).leftMap(SnapshotRefusal.NotWritable(_))
        yield sidecar(
          SnapshotSidecar.Chain.InShelley(
            i.state.nes.es.ls.utxo.utxo.utxo,
            params,
            prevParams,
            shelley,
            SnapshotSidecar.lastOpCertsOf(m.ext)
          )
        ) -> haskell
      case (_, state) =>
        Left(SnapshotRefusal.Mirror(StateMirrorError.ExtrasMismatch(state.era)))

  /** The encoded sidecar with its fingerprint: what follows the sidecar length in the body. */
  private[storage] def sidecarBytes(sidecar: SnapshotSidecar): Array[Byte] =
    SnapshotSidecar.fingerprint ++ Codec.encode(sidecar)(using SnapshotSidecar.codec)

  /** The encoded sidecar with its fingerprint as a V5 or V7 file holds it ([[SnapshotSidecarV7]]):
    * what the previous-version tests and fixture recipes write.
    */
  private[storage] def previousSidecarBytes(sidecar: FrozenSidecar.SnapshotSidecar): Array[Byte] =
    SnapshotSidecarV7.fingerprint ++ Codec.encode(sidecar)(using SnapshotSidecarV7.codec)

  /** The encoded sidecar with its fingerprint as a V8 file holds it ([[SnapshotSidecarV8]]): what
    * the migration from V7 and the previous-version tests write.
    */
  private[storage] def v8SidecarBytes(sidecar: FrozenSidecar.SnapshotSidecar): Array[Byte] =
    SnapshotSidecarV8.fingerprint ++ Codec.encode(sidecar)(using SnapshotSidecarV8.codec)

  /** The encoded sidecar with its fingerprint as a V9 file holds it ([[SnapshotSidecarV9]]): what
    * the migration from V8 and the previous-version tests write.
    */
  private[storage] def v9SidecarBytes(sidecar: FrozenSidecar.SnapshotSidecar): Array[Byte] =
    SnapshotSidecarV9.fingerprint ++ Codec.encode(sidecar)(using SnapshotSidecarV9.codec)

  /** Write the body (`sidecar length u32 | sidecar | Haskell bytes`) into `out` at `at`. */
  private[storage] def writeBody(
      out: Array[Byte],
      at: Int,
      sidecar: Array[Byte],
      haskell: Bytes
  ): Unit =
    ByteBuffer.wrap(out, at, 4).putInt(sidecar.length)
    System.arraycopy(sidecar, 0, out, at + 4, sidecar.length)
    haskell.copyTo(out, at + 4 + sidecar.length)

  /** A V5 file's content, in one array of its exact size (the previous-version tests and fixture
    * recipes write it; the node writes [[SnapshotV10]]).
    */
  private[storage] def framed(sidecar: FrozenSidecar.SnapshotSidecar, haskell: Bytes): Array[Byte] =
    val side = previousSidecarBytes(sidecar)
    val out = new Array[Byte](HeaderSize + side.length + haskell.size)
    System.arraycopy(Magic, 0, out, 0, Magic.length)
    writeBody(out, Magic.length, side, haskell)
    out

  // ---- read

  private def corrupt[E <: DomainError](reason: E): StorageError =
    StorageError.Corrupt("snapshot", reason)

  /** The state of a body that starts at `at`, its Haskell section in the layout of `layout`: the
    * anchor and the mirror.
    */
  private[storage] def decodeBody(
      env: ConsensusMirrorEnv,
      layout: ReferenceLayout,
      content: Array[Byte],
      at: Int
  ): Either[StorageError, (Option[BlockRef], MirrorState)] =
    body(content, at).flatMap { (sidecar, haskell) =>
      val state: Either[StorageError, MirrorState] = sidecar.chain match
        case SnapshotSidecar.Chain.InByron(pending, extras) =>
          Either
            .cond(haskell.size == 0, (), corrupt(SnapshotReadError.ByronWithLedgerState))
            .flatMap { _ =>
              val seen = env.copy(observed = env.observed ++ sidecar.observed)
              ByronMirror
                .of(
                  seen,
                  sidecar.anchor,
                  pending,
                  extras,
                  MirrorProvenance.recorded(sidecar.gaps, sidecar.observed)
                )
                .leftMap(e => corrupt(e))
            }
        case shelley: SnapshotSidecar.Chain.InShelley =>
          shelleyState(
            layout,
            sidecar.anchor,
            haskell,
            shelley.utxo,
            shelley.params,
            shelley.prevParams,
            shelley.extras,
            shelley.lastOpCerts,
            MirrorProvenance.recorded(sidecar.gaps, sidecar.observed)
          )
      state.map(sidecar.anchor -> _)
    }

  /** The sidecar of a body that starts at `at` decodes and its Haskell section (empty in Byron) is
    * one CBOR item under the limits the state is read with: the index of its items is made and
    * dropped.
    */
  private[storage] def bodyWellFormed(content: Array[Byte], at: Int): Either[StorageError, Unit] =
    body(content, at).flatMap { (_, haskell) =>
      if haskell.size == 0 then Right(())
      else Cbor.decode(haskell, HaskellState.limits).bimap(corrupt, _ => ())
    }

  /** The state with each pool's last operational certificate put back beside its counter
    * ([[SnapshotSidecar.Chain.InShelley]]).
    */
  private def withLastOpCerts(
      ext: ExtLedgerState,
      lastOpCerts: Praos2.LastOpCerts
  ): Either[StorageError, ExtLedgerState] =
    ext.headerState.chainDep.state match
      case ChainDepState.Praos2(s) =>
        Right(
          ExtLedgerState.headerState.modify(h =>
            h.copy(chainDep =
              h.chainDep.withState(ChainDepState.Praos2(s.copy(lastOpCerts = lastOpCerts)))
            )
          )(ext)
        )
      case ChainDepState.PBft(_) | ChainDepState.TPraos(_) | ChainDepState.Praos(_) =>
        Either.cond(
          lastOpCerts.isEmpty,
          ext,
          corrupt(SnapshotReadError.LastOpCertsWithoutPraos2)
        )

  /** The mirror of a Shelley-based snapshot: the Haskell section decoded, the UTxO handle and the
    * parameters put back from the sidecar.
    */
  private def shelleyState(
      layout: ReferenceLayout,
      anchor: Option[BlockRef],
      haskell: Bytes,
      utxo: Utxo,
      params: ProtocolParams,
      prevParams: Option[ProtocolParams],
      extras: MirrorExtras.InShelley,
      lastOpCerts: Praos2.LastOpCerts,
      provenance: MirrorProvenance
  ): Either[StorageError, MirrorState] =
    for
      file <- layout.decodeNative(haskell).leftMap(DecodeFailure.native("snapshot", _))
      decoded <- file.ext.toRight(corrupt(SnapshotReadError.ByronLedgerInShelley))
      certified <- withLastOpCerts(decoded, lastOpCerts)
      ext <- withUtxo(certified, utxo)
      _ <- Either.cond(
        StateMirror.anchorOf(ext.headerState.tip) == anchor,
        (),
        corrupt(SnapshotReadError.AnchorMismatch)
      )
    yield MirrorStep.withParams(MirrorState(ext, extras, provenance, None), params, prevParams)

  /** The sidecar of the content of a V5 file, read into the current types (a V5 file whose Byron
    * update state lost its installer metadata is refused, [[SnapshotSidecarV7]]).
    */
  def sidecarOf(content: Array[Byte]): Either[StorageError, SnapshotSidecar] =
    sections(content).map(s => FrozenSidecar.live(s._1))

  /** The sidecar and the Haskell bytes of a V5 file, after the magic, the length and the
    * fingerprint have been checked.
    */
  private[storage] def sections(
      content: Array[Byte]
  ): Either[StorageError, (FrozenSidecar.SnapshotSidecar, Bytes)] =
    if content.length < HeaderSize || !content.startsWith(Magic) then
      SnapshotMigration
        .versionOf("snapshot format", content)
        .flatMap(version => FileKind.SnapshotFile.readable("snapshot format", version))
        .flatMap(_ => Left(corrupt(SnapshotReadError.BadMagic)))
    else previousBody(content, Magic.length, Schema.V7(FormatVersion.V5))

  /** The sidecar and the Haskell bytes of the current body that starts at `at`, after its length
    * and fingerprint have been checked.
    */
  private[storage] def body(
      content: Array[Byte],
      at: Int
  ): Either[StorageError, (SnapshotSidecar, Bytes)] =
    framedBody(content, at, SnapshotSidecar.fingerprint)(bytes =>
      Codec
        .decode[SnapshotSidecar](bytes)(using SnapshotSidecar.codec)
        .leftMap(DecodeFailure.binary("snapshot sidecar", _))
    )

  /** The sidecar and the Haskell bytes of the body of a previous version that starts at `at`, after
    * its length and fingerprint (that of `schema`) have been checked.
    */
  private[storage] def previousBody(
      content: Array[Byte],
      at: Int,
      schema: Schema
  ): Either[StorageError, (FrozenSidecar.SnapshotSidecar, Bytes)] =
    schema match
      case Schema.V7(found) =>
        framedBody(content, at, SnapshotSidecarV7.fingerprint)(SnapshotSidecarV7.decode(_, found))
      case Schema.V8 =>
        framedBody(content, at, SnapshotSidecarV8.fingerprint)(SnapshotSidecarV8.decode)
      case Schema.V9 =>
        framedBody(content, at, SnapshotSidecarV9.fingerprint)(SnapshotSidecarV9.decode)

  /** The sidecar (read by `decode`) and the Haskell bytes of the body that starts at `at`, after
    * its length and its `fingerprint` have been checked.
    */
  private def framedBody[A](
      content: Array[Byte],
      at: Int,
      fingerprint: Array[Byte]
  )(decode: Array[Byte] => Either[StorageError, A]): Either[StorageError, (A, Bytes)] =
    if content.length < at + 4 then
      Left(corrupt(SnapshotReadError.SidecarLength(0, content.length)))
    else
      val length = ByteBuffer.wrap(content, at, 4).getInt
      val start = at + 4
      val end = start.toLong + length
      if length < fingerprint.length || end > content.length then
        Left(corrupt(SnapshotReadError.SidecarLength(length, content.length)))
      else
        val found = content.slice(start, start + fingerprint.length)
        if !java.util.Arrays.equals(found, fingerprint) then
          Left(
            StorageError.VersionMismatch(
              "snapshot sidecar schema",
              found.map(b => f"${b & 0xff}%02x").mkString,
              fingerprint.map(b => f"${b & 0xff}%02x").mkString
            )
          )
        else
          decode(content.slice(start + fingerprint.length, end.toInt))
            .map(_ -> Bytes.wrap(content).drop(end.toInt))

  /** The ledger state with the node's UTxO set put back where the Haskell section has `map(0)`. */
  private def withUtxo(ext: ExtLedgerState, utxo: Utxo): Either[StorageError, ExtLedgerState] =
    ext.ledgerState.state match
      case _: EraLedgerState.ByronCurrent => Left(corrupt(SnapshotReadError.ByronLedgerInShelley))
      case i: EraLedgerState.InShelleyEra[e] =>
        val tables = ShelleyLedgerState
          .nes[e]
          .andThen(NewEpochState.es[e])
          .andThen(EpochState.ls[e])
          .andThen(LedgerState.utxo[e])
          .andThen(UTxOState.utxo[e])
        val state = EraLedgerState.InShelleyEra(i.era, tables.replace(UtxoTables(utxo))(i.state))
        Telescope
          .make(ext.ledgerState.past, ext.ledgerState.current.copy(state = state))
          .leftMap(e => corrupt(e))
          .map(telescope => ext.copy(ledgerState = telescope))
