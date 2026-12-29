// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{PlutusStats, Utxo}
import xyz.kd5ujc.scarab.ledger.state.{
  BlocksMade,
  EraTag,
  LedgerState,
  PoolBlsKey,
  PoolParamsBlsKey,
  ProtVer,
  ShelleyBasedEra,
  Word64
}
import xyz.kd5ujc.scarab.node.ntc.{FlatRecordings, ReferenceRefusalSuite}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.UtxoCodecs

/** The judgments the flat block path (`EraBlock.body`, the flat `ShelleyBbody`) gave on the blocks
  * of `PreAlonzoBbodySuite` and `PreConwayBbodySuite`, recorded before it was deleted, for the
  * suites that hold the era runs of Shelley to Babbage to them (`fixtures/pre-conway-flat-blocks`,
  * #85). The recording was made by these suites, each judgment recorded once the flat side gave the
  * same as the era side; the flat side is gone, so it cannot be made again.
  */
object FlatBlockRecordings:
  val Dir: Path = Path.of("fixtures/pre-conway-flat-blocks")

  /** The digest of a ledger state as the recordings hold it: the Haskell state's encoding of `ls`
    * in the 11.1 layout at protocol version 9 (which writes the UTxO set as an empty map), then the
    * node's UTxO set whole ([[utxoText]]), then the state's canonical text ([[canonical]]: every
    * field the state's equality compares, the pools' BLS keys, which the 11.1 encoding drops, and
    * the stored parameters whole, the fields out of the era among them, which the era's encoding
    * omits), the first 16 hex digits of the SHA-256 of the three. The place of a voting key that
    * the 11.2 layout has and leaves empty is taken as the 11.1 layout's absent one
    * ([[in11_1Layout]]), so a state judged under 11.2 is held to what the flat path gave under
    * 11.1.
    */
  def state[E <: EraTag](ls: LedgerState[E])(using sbe: ShelleyBasedEra[E]): String =
    stateBy(in11_1Layout(ls), canonical)

  /** `ls` with each pool's empty voting-key place of the 11.2 layout as the 11.1 layout's absent
    * one, every other field and a Leios layout's key as it is.
    */
  private def in11_1Layout[E <: EraTag: ShelleyBasedEra](ls: LedgerState[E]): LedgerState[E] =
    LedgerState
      .pState[E]
      .modify(p =>
        p.copy(
          stakePools = p.stakePools.transform((_, s) =>
            s.blsKey match
              case PoolBlsKey.Node11_2 => s.copy(blsKey = PoolBlsKey.Node11_1)
              case PoolBlsKey.Node11_1 | PoolBlsKey.Leios(_) | PoolBlsKey.Node12(_) => s
          ),
          future = p.future.transform((_, f) =>
            f.blsKey match
              case PoolParamsBlsKey.Node11_2 => f.copy(blsKey = PoolParamsBlsKey.Node11_1)
              case PoolParamsBlsKey.Node11_1 | PoolParamsBlsKey.Leios(_) |
                  PoolParamsBlsKey.Node12(_) =>
                f
          )
        )
      )(ls)

  /** [[state]] with the canonical text `canon`: [[canonical]] for the flat block recordings,
    * [[xyz.kd5ujc.scarab.ledger.FlatRecording.canonical]] for the flat rules' (`FlatRuleCells`).
    */
  def stateBy[E <: EraTag](ls: LedgerState[E], canon: Any => String)(using
      sbe: ShelleyBasedEra[E]
  ): String =
    given ProtVer = ProtVer(Word64.fromUnsigned(9), Word64.zero)
    val codecs = ReferenceRefusalSuite
      .stateCodecs(ReferenceBuild.Release11_1)
    FlatRecordings.digest(
      codecs.ledgerState[E].encodeUnchecked(ls) ++
        Bytes.fromArray(utxoText(ls.utxo.utxo.utxo, canon).getBytes(StandardCharsets.UTF_8)) ++
        Bytes.fromArray(canon(ls).getBytes(StandardCharsets.UTF_8))
    )

  /** `a` as text that two equal values share however their maps and sets were built
    * ([[xyz.kd5ujc.scarab.ledger.FlatRecording.canonical]]).
    */
  def canonical(a: Any): String = xyz.kd5ujc.scarab.ledger.FlatRecording.canonicalOfBlocks(a)

  /** The node's UTxO set (`Utxo`) as text, every field its equality compares: each change of the
    * diff with its stamp, each resident entry, the stake and pointer stake, the coin, count, stamp
    * and flushed stamp; inputs in the Haskell state's encoding, outputs in it and as the bytes they
    * were read from, with their value's size, reference script and address as read, every
    * collection sorted.
    */
  private def utxoText(u: Utxo, canon: Any => String): String =
    def in(i: xyz.kd5ujc.scarab.ledger.TxIn): String = UtxoCodecs.txIn.encodeUnchecked(i).hex
    // the output as the reference writes it, then the bytes it was read from, its value's size, the
    // reference script it holds (which the encoding reads again from the bytes) and its address as
    // read (its kind and credentials, which the encoding writes as the address's bytes alone)
    def out(o: xyz.kd5ujc.scarab.ledger.TxOut): String =
      s"${UtxoCodecs.txOut.encodeUnchecked(o).hex}/${o.raw.hex}/${o.valueSize}/" +
        s"${canon(o.scriptRef)}/${canon(o.address)}"
    val diff = u.diff.toVector
      .map((i, c) => s"${in(i)} ${c.stamp} ${c.out.fold("-")(out)}")
      .sorted
    val resident = u.resident.toVector.map((i, o) => s"${in(i)} ${out(o)}").sorted
    val stake = u.stake.toVector.map((c, v) => s"$c $v").sorted
    val ptr = u.ptrStake.toVector.map((p, v) => s"$p $v").sorted
    (Vector(s"coin ${u.coin} count ${u.count} stamp ${u.stamp} flushed ${u.flushed}") ++
      diff.map("d " + _) ++ resident.map("r " + _) ++ stake.map("s " + _) ++ ptr.map("p " + _))
      .mkString("\n")

  /** The blocks made, each pool's key hash and count, in the map's order. */
  def made(m: BlocksMade): String =
    FlatRecordings.digest(
      Bytes.fromArray(
        BlocksMade.iso
          .get(m)
          .iterator
          .map((k, n) => s"$k $n")
          .mkString("\n")
          .getBytes(StandardCharsets.UTF_8)
      )
    )

  /** The phase-2 counters, field by field. */
  def plutus(p: PlutusStats): String =
    s"${p.succeeded}/${p.failed}/${p.scripts}/${p.integrityChecked}"

  /** The rows of the recording `name`: each case's cells, failing the test where a case occurs
    * twice.
    */
  def recorded(name: String): Map[String, Vector[String]] =
    xyz.kd5ujc.scarab.ledger.FlatRecording.recorded(Dir, name)

/** A suite whose block judgments are held to a recording of the flat block path's
  * ([[FlatBlockRecordings]]), as [[xyz.kd5ujc.scarab.ledger.FlatRecorded]] holds them.
  */
trait FlatBlockRecorded extends xyz.kd5ujc.scarab.ledger.FlatRecorded:
  protected def recordingDir: Path = FlatBlockRecordings.Dir
