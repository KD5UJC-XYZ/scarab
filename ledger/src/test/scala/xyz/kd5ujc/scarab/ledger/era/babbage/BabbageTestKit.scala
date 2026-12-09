// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BootstrapWitness,
  Metadatum,
  NativeScript,
  PoolParams,
  Redeemer,
  TestLedger,
  TranslationError,
  TxIn,
  TxOut,
  Update as FlatUpdate
}
import xyz.kd5ujc.scarab.ledger.era.{AlonzoContextError, BabbageContextError, WitVKey}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.state.Babbage
import xyz.kd5ujc.scarab.plutus.{ExUnits, PlutusData, PlutusLanguage}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** Builders for Babbage transactions whose bytes are true: a body and its witnesses are written in
  * the forms of Babbage's CDDL (the body's keys, the tags of its certificates, an update proposal,
  * plain lists, as Babbage's decoder version reads no set tag), then read by Babbage's decoder
  * ([[BabbageTx.decode]]) at every layout.
  */
object BabbageTestKit extends munit.Assertions:
  import ConwayTestKit.Cb.*
  import ConwayTestKit.{credential, multiasset, output, rewardAccount, txIn, unitInterval}

  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  // ---- the parts --------------------------------------------------------------------------------

  /** A pool's parameters, the owners a plain list. */
  def poolParams(p: PoolParams): Seq[Bytes] =
    Seq(
      bytes(p.operator),
      bytes(p.vrfKeyHash),
      uint(p.pledge),
      uint(p.cost),
      unitInterval(p.margin),
      bytes(rewardAccount(p.rewardAccount)),
      arr(p.owners.toVector.sorted.map(bytes)*),
      if p.relays.isEmpty then arr() else p.relays,
      p.metadata.getOrElse(`null`)
    )

  /** `certificate` of Babbage's CDDL, tags 0 to 6. */
  def certificate(c: TestLedger.Cert): Bytes = c match
    case TestLedger.Cert.Register(cred, None)   => arr(uint(0), credential(cred))
    case TestLedger.Cert.Unregister(cred, None) => arr(uint(1), credential(cred))
    case TestLedger.Cert.Delegate(cred, Some(pool), None, None) =>
      arr(uint(2), credential(cred), bytes(pool))
    case TestLedger.Cert.RegisterPool(p)         => arr((uint(3) +: poolParams(p))*)
    case TestLedger.Cert.RetirePool(pool, epoch) => arr(uint(4), bytes(pool), uint(epoch))
    case TestLedger.Cert.GenesisDelegate(genesis, delegate, vrf) =>
      arr(uint(5), bytes(genesis), bytes(delegate), bytes(vrf))
    case TestLedger.Cert.MoveRewards(pot, transfer) =>
      val target = transfer.fold(
        uint,
        m => map(m.toVector.map((cred, amount) => credential(cred) -> int(amount))*)
      )
      arr(uint(6), arr(uint(if pot == TestLedger.Pot.Reserves then 0 else 1), target))
    case other => fail(s"no Babbage certificate: $other")

  /** An update proposal: the delegates' proposals, each field the bytes it keeps, and the epoch. */
  def update(u: FlatUpdate): Bytes =
    arr(
      map(u.proposals.toVector.sortBy(_._1).map { (delegate, fields) =>
        bytes(delegate) -> map(fields.fields.toVector.sortBy(_._1).map((k, v) => uint(k) -> v)*)
      }*),
      uint(u.epoch)
    )

  /** `transaction_body` of the flat body `b`, an empty optional field left out, its keys in the
    * order `order` gives them (ascending by default), its outputs in the array form of the eras
    * before Babbage when `legacy` ([[legacyOutput]]).
    */
  def body(
      b: TestLedger.Body,
      order: Vector[Int] => Vector[Int] = identity,
      legacy: Boolean = false
  ): Bytes =
    def ins(xs: Vector[TxIn]): Bytes = arr(xs.map(txIn)*)
    val out: TxOut => Bytes = if legacy then legacyOutput else output
    val fields = Vector(
      Some(0 -> ins(b.inputs)),
      Some(1 -> arr(b.outputs.map(out)*)),
      Some(2 -> uint(b.fee)),
      b.ttl.map(t => 3 -> uint(t)),
      Option.when(b.certificates.nonEmpty)(4 -> arr(b.certificates.map(certificate)*)),
      Option.when(b.withdrawals.nonEmpty)(
        5 -> map(
          b.withdrawals.toVector
            .sortBy(_._1)
            .map((ra, c) => bytes(rewardAccount(ra)) -> uint(c.value))*
        )
      ),
      b.update.map(u => 6 -> update(u)),
      b.auxDataHash.map(h => 7 -> bytes(h)),
      b.validityStart.map(t => 8 -> uint(t)),
      Option.when(b.mint.nonEmpty)(9 -> multiasset(b.mint, signed = true)),
      b.scriptDataHash.map(h => 11 -> bytes(h)),
      Option.when(b.collateral.nonEmpty)(13 -> ins(b.collateral)),
      Option.when(b.requiredSigners.nonEmpty)(14 -> arr(b.requiredSigners.map(bytes)*)),
      b.networkId.map(n => 15 -> uint(n)),
      b.collateralReturn.map(o => 16 -> out(o)),
      b.totalCollateral.map(c => 17 -> uint(c)),
      Option.when(b.referenceInputs.nonEmpty)(18 -> ins(b.referenceInputs))
    ).flatten.toMap
    map(order(fields.keys.toVector.sorted).map(k => uint(k) -> fields(k))*)

  /** An output in the array form of the eras before Babbage: `[address, value]`, or `[address,
    * value, datum hash]` from Alonzo; one with an inline datum or a reference script has none.
    */
  def legacyOutput(o: TxOut): Bytes =
    if o.scriptRef.nonEmpty then fail("a reference script has no form before Babbage")
    o.datum match
      case xyz.kd5ujc.scarab.ledger.Datum.NoDatum =>
        arr(bytes(o.address.raw), ConwayTestKit.value(o.value))
      case xyz.kd5ujc.scarab.ledger.Datum.Hash(h) =>
        arr(bytes(o.address.raw), ConwayTestKit.value(o.value), bytes(h))
      case xyz.kd5ujc.scarab.ledger.Datum.Inline(_) =>
        fail("an inline datum has no form before Babbage")

  /** `transaction_witness_set` with the key witnesses `vkeys`, the native scripts' bytes `native`,
    * the bootstrap witnesses `bootstrap` (`[public_key, signature, chain_code, attributes]`), the
    * datums' bytes, the redeemers in the list form and the Plutus V1 and V2 scripts' bytes, each
    * field present only where it holds something.
    */
  def witnessSet(
      vkeys: Vector[(Bytes, Bytes)],
      native: Vector[Bytes] = Vector.empty,
      datums: Vector[Bytes] = Vector.empty,
      redeemers: Vector[Redeemer] = Vector.empty,
      plutusV1: Vector[Bytes] = Vector.empty,
      plutusV2: Vector[Bytes] = Vector.empty,
      bootstrap: Vector[BootstrapWitness] = Vector.empty
  ): Bytes =
    val fields = Vector(
      Option.when(vkeys.nonEmpty)(0 -> arr(vkeys.map((vk, sig) => arr(bytes(vk), bytes(sig)))*)),
      Option.when(native.nonEmpty)(1 -> arr(native*)),
      Option.when(bootstrap.nonEmpty)(
        2 -> arr(
          bootstrap.map(w =>
            arr(bytes(w.vkey), bytes(w.signature), bytes(w.chainCode), bytes(w.attributes))
          )*
        )
      ),
      Option.when(plutusV1.nonEmpty)(3 -> arr(plutusV1.map(bytes)*)),
      Option.when(datums.nonEmpty)(4 -> arr(datums*)),
      Option.when(redeemers.nonEmpty)(
        5 -> arr(
          redeemers.map(r =>
            arr(uint(r.tag), uint(r.index), r.data, arr(uint(r.exUnits.mem), uint(r.exUnits.steps)))
          )*
        )
      ),
      Option.when(plutusV2.nonEmpty)(6 -> arr(plutusV2.map(bytes)*))
    ).flatten
    map(fields.map((k, v) => uint(k) -> v)*)

  /** A transaction's parts read by Babbage's decoder at every layout. */
  final case class Built(parts: Block.Transaction, babbage: Map[StateLayout, BabbageTx]):
    /** The transaction Babbage's decoder read at the 11.1 build's layout. */
    def tx: BabbageTx = babbage(StateLayout.Node11_1)

  def read(parts: Block.Transaction): Built =
    val babbage = layouts.map { l =>
      val tx = BabbageTx.decode(parts, l).fold(e => fail(s"Babbage's decoder at $l: $e"), identity)
      l -> tx
    }.toMap
    Built(parts, babbage)

  /** The transaction of the body `b`, its keys in the order `order` gives them, and the witness set
    * `wits`, valid, without auxiliary data.
    */
  def encode(
      b: TestLedger.Body,
      wits: Bytes = witnessSet(Vector.empty),
      order: Vector[Int] => Vector[Int] = identity
  ): Built =
    read(Block.Transaction(body(b, order), wits, None, isValid = true))

  /** A test body of the given inputs, outputs and fee, the other fields empty. */
  def flatBody(inputs: Vector[TxIn], outputs: Vector[TxOut], fee: BigInt): TestLedger.Body =
    TestLedger.Body(
      Bytes.empty,
      inputs,
      outputs,
      fee
    )

  // ---- the projection onto the flat values

  /** The flat failure a typed context failure of Babbage is, case by case. */
  def flatContextError(e: BabbageContextError[Babbage]): TranslationError = e match
    case BabbageContextError.AlonzoContextError(a) =>
      a match
        case AlonzoContextError.TranslationLogicMissingInput(in) =>
          TranslationError.UnresolvedInput(in)
        case AlonzoContextError.TimeTranslationPastHorizon(cause) => cause
        case AlonzoContextError.Undecodable(site, _) => TranslationError.Undecodable(site)
        case AlonzoContextError.CertificateNotSupported(_) |
            AlonzoContextError.PlutusPurposeNotSupported(_) |
            AlonzoContextError.ImpossibleContextError(_) =>
          munit.Assertions.fail(s"no Babbage translation fails with $a")
    case BabbageContextError.ByronTxOutInContext(source) =>
      TranslationError.ByronTxOutInContext(source)
    case BabbageContextError.RedeemerPointerPointsToNothing(ptr) =>
      TranslationError.RedeemerPointerPointsToNothing(ptr.tag, ptr.ix.value)
    case BabbageContextError.InlineDatumsNotSupported(source) =>
      TranslationError.InlineDatumsNotSupported(source)
    case BabbageContextError.ReferenceScriptsNotSupported(source) =>
      TranslationError.ReferenceScriptsNotSupported(source)
    case BabbageContextError.ReferenceInputsNotSupported(ins) =>
      TranslationError.ReferenceInputsNotSupported(ins)

  final case class WitsView(
      raw: Option[Bytes],
      vkeys: SortedSet[WitVKey],
      bootstrap: Vector[BootstrapWitness],
      scripts: Vector[(Bytes, Option[Bytes], Option[NativeScript])],
      arrival: Vector[Bytes],
      datumsRaw: Option[Bytes],
      datums: Map[Bytes, (Bytes, PlutusData)],
      redeemersRaw: Option[Bytes],
      redeemers: Vector[(Int, BigInt, Bytes, ExUnits)]
  )

  def witsView(era: BabbageTxWits): WitsView =
    val s = BabbageScript.instance
    WitsView(
      Some(era.raw),
      era.vkeys,
      era.bootstrap,
      era.scripts.toVector.map((h, x) =>
        (h, Some(s.originalBytes(x)), s.getNativeScript(x).map(_.rep.script))
      ),
      era.scriptArrival,
      era.datums.raw,
      era.datums.datums.map((h, d) => h -> (d.originalBytes, d.getPlutusData)),
      era.redeemers.raw,
      era.redeemers.entries.toVector.map((p, v) => (p.tag, p.ix.value, v._1.originalBytes, v._2))
    )

  final case class AuxView(
      raw: Bytes,
      metadata: Map[BigInt, Metadatum],
      native: Vector[(Bytes, NativeScript)],
      plutus: Map[PlutusLanguage, Vector[Bytes]],
      arrival: Vector[(PlutusLanguage, Bytes)]
  )

  def auxView(era: BabbageTxAuxData): AuxView =
    AuxView(
      era.raw,
      era.metadata.map((k, v) => k.value -> v),
      era.nativeScripts.map(t => t.rep.raw -> t.rep.script),
      era.plutusScripts.toMap.map((l, ss) => l -> ss.toVector),
      era.plutusArrival
    )
