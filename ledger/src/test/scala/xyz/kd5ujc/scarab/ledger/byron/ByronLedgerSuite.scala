// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import scala.annotation.unused
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{ProviderDefect, TxIn}
import munit.ScalaCheckSuite
import org.scalacheck.Prop.forAll
import org.scalacheck.Gen

import ByronTestKit.*

/** The Byron UTxO rules over synthetic transactions with real Ed25519 signatures: value
  * conservation, the linear fee, witness signatures and address roots, redeem inputs, network magic
  * and the genesis UTxO of both balance kinds.
  */
class ByronLedgerSuite extends ScalaCheckSuite:
  private val gKeys = Vector(key(), key(), key())
  private val dKeys = Vector(key(), key(), key())
  private val alice = key(1)
  private val bob = key(2)
  private val redeemer = key(3)

  private val aliceAddr = address(alice, Some(Magic))
  private val bobAddr = address(bob, Some(Magic))
  private val redeemAddr = redeemAddress(redeemer, Some(Magic))

  private val genesis =
    ByronTestKit.genesis(
      gKeys,
      dKeys,
      avvm = Vector(redeemer.pub -> BigInt(5000000)),
      nonAvvm = Vector(aliceAddr -> BigInt(100000000), bobAddr -> BigInt(30000000))
    )
  private val config = ByronLedger.Config(genesis, requiresNetworkMagic = true)

  private def addrIn(address: Bytes) =
    TxIn(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(address), 0)
  private val utxo0: Map[TxIn, ByronOut] =
    ByronLedger.genesisUtxo(genesis, config.addressMagic).fold(e => fail(e.toString), identity)

  test("the genesis UTxO holds the AVVM balance at its redeem address and the ordinary balances") {
    assertEquals(utxo0.size, 3)
    assertEquals(utxo0(addrIn(redeemAddr)), ByronOut(redeemAddr, 5000000))
    assertEquals(utxo0(addrIn(aliceAddr)).value, BigInt(100000000))
    assertEquals(utxo0(addrIn(bobAddr)), ByronOut(bobAddr, 30000000))
  }

  test("a redeem address on a network without magic carries no network attribute") {
    val plain = ByronAddress.redeem(redeemer.pub, None)
    assertEquals(ByronAddress.decode(plain).map(_.networkMagic), Right(None))
    assertEquals(ByronAddress.decode(redeemAddr).map(_.networkMagic), Right(Some(Magic)))
    assertNotEquals(plain, redeemAddr)
  }

  test("an address checks only the key it was made from") {
    val a = ByronAddress.decode(aliceAddr).toOption.get
    assert(a.checks(alice.extended))
    assert(!a.checks(bob.extended))
    assert(!a.checks(alice.pub))
    val r = ByronAddress.decode(redeemAddr).toOption.get
    assert(r.isRedeem && r.checks(redeemer.pub) && !r.checks(alice.pub))
  }

  test("the initial ledger activates the genesis delegation") {
    val ledger = ByronLedger.initial(config).fold(e => fail(e.toString), identity)
    assertEquals(
      ledger.delegation.delegationMap,
      gKeys.zip(dKeys).map((g, d) => g.keyHash -> d.keyHash).toMap
    )
    assertEquals(ledger.utxo, utxo0)
    assertEquals(ledger.update.adoptedVersion, ByronVersion.zero)
  }

  private def spendAlice(out: Seq[(Bytes, Long)], @unused fee: Option[Long] = None) =
    aux(config, Seq((addrIn(aliceAddr), alice, false)), out)

  private def apply(a: ByronTxAux, u: Map[TxIn, ByronOut] = utxo0) =
    ByronLedger.applyTx(config, params, u, a)

  private def minFee(a: ByronTxAux): Long =
    params.txFeePolicy.minimumFee(a.raw.size).fold(e => fail(e.toString), _.toLong)

  /** A payment from Alice that pays exactly the minimum fee (the size depends on the fee, so the
    * amount is found by iterating once).
    */
  @unused private def payment(change: Long): ByronTxAux =
    val first = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> change))
    first

  test("a transaction paying at least the minimum fee is accepted and replaces the UTxO") {
    val probe = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val fee = 100000000L - 1000000L - 50000000L
    assert(fee >= minFee(probe))
    val next = apply(probe).fold(e => fail(e.toString), identity)
    assert(!next.contains(addrIn(aliceAddr)))
    assertEquals(next(TxIn(probe.tx.id, 0)).value, BigInt(1000000))
    assertEquals(next(TxIn(probe.tx.id, 1)).value, BigInt(50000000))
    assertEquals(next.size, 4)
  }

  test("the fee is exactly the linear policy, so one lovelace less is refused") {
    // size is independent of the amounts' low bytes only up to CBOR integer widths: keep the
    // widths fixed (all values need four bytes) and bisect the change output
    val total = 100000000L
    val template = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val min = minFee(template)
    val change = total - 1000000 - min
    val exact = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> change))
    assertEquals(minFee(exact), min)
    assert(apply(exact).isRight)
    val short = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> (change + 1)))
    assertEquals(
      apply(short).map(_ => ()),
      Left(ByronError.FeeTooSmall(BigInt(min), BigInt(min - 1)))
    )
  }

  test("outputs larger than the inputs are refused") {
    val greedy = spendAlice(Seq(bobAddr -> 99999999, aliceAddr -> 2))
    assertEquals(
      apply(greedy),
      Left(ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.Fee))
    )
  }

  test("lovelace balance failures distinguish the input and output totals") {
    val good = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val excessiveInput = utxo0.updated(
      addrIn(aliceAddr),
      ByronOut(aliceAddr, ByronLedger.MaxLovelace + 1)
    )
    assertEquals(
      apply(good, excessiveInput),
      Left(ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.InputBalance))
    )
    val excessiveOutput = good.copy(tx =
      good.tx.copy(outputs =
        Vector(
          ByronOut(bobAddr, ByronLedger.MaxLovelace),
          ByronOut(aliceAddr, 1)
        )
      )
    )
    assertEquals(
      apply(excessiveOutput),
      Left(ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.OutputBalance))
    )
  }

  test("a signed transaction of 65,537 outputs pays for its full size and indexes 65,536") {
    // `txOutputUTxO` zips the outputs with `[0 ..] :: [Word16]` (cardano-ledger f649f975,
    // `Cardano/Chain/UTxO/UTxO.hs:176-185`) and `validateTxAux` takes the output balance of that
    // UTxO (`Cardano/Chain/UTxO/Validation.hs:202-204`); its size and its fee are those of the
    // whole `TxAux` as encoded (`Validation.hs:191-199,212-217,224-225`), and `validateTx` checks
    // the network magic of every output (`Validation.hs:255`). The transactions are encoded,
    // signed and decoded whole, every value below 2^32 (the widest head `Cb.uint` writes).
    val funds = BigInt(1000000000)
    val spent = addrIn(aliceAddr)
    val utxo = utxo0.updated(spent, ByronOut(aliceAddr, funds))
    val indexed = Seq.fill(65536)(bobAddr -> 1L)
    def spend(outs: Seq[(Bytes, Long)]) = aux(config, Seq((spent, alice, false)), outs)
    def fitting(a: ByronTxAux) = params.copy(maxTxSize = a.raw.size)
    def applied(p: ByronParams, u: Map[TxIn, ByronOut], a: ByronTxAux) =
      ByronLedger.applyTx(config, p, u, a)
    def created(u: Map[TxIn, ByronOut], a: ByronTxAux) = u.keySet.filter(_.id == a.tx.id)
    // an output past the first 65,536 that alone exceeds the input is neither spent nor kept
    val beyond = spend(indexed :+ (bobAddr -> 2000000000L))
    assertEquals(beyond.tx.outputs.size, 65537)
    val size = beyond.raw.size
    assert(size > 65537 * (bobAddr.size + 2), s"$size bytes")
    val minFee = params.txFeePolicy.minimumFee(size).fold(e => fail(e.toString), identity)
    val next = applied(fitting(beyond), utxo, beyond).fold(e => fail(e.toString), identity)
    assertEquals(created(next, beyond).size, 65536)
    assertEquals(created(next, beyond).map(_.index).max, BigInt(65535))
    assertEquals(next.size, utxo.size - 1 + 65536)
    // the size is the whole encoding's, and so is the fee: one byte or one lovelace short refuses it
    assertEquals(
      applied(params.copy(maxTxSize = size - 1), utxo, beyond).map(_ => ()),
      Left(ByronError.TxTooLarge(size - 1, size))
    )
    val short = utxo.updated(spent, ByronOut(aliceAddr, 65536 + minFee - 1))
    assertEquals(
      applied(fitting(beyond), short, beyond).map(_ => ()),
      Left(ByronError.FeeTooSmall(minFee, minFee - 1))
    )
    // exactly 65,536 outputs: all kept
    val exact = spend(indexed)
    val all = applied(fitting(exact), utxo, exact).fold(e => fail(e.toString), identity)
    assertEquals(created(all, exact).size, 65536)
    // the network of the 65,537th output is still checked
    val foreign = spend(indexed :+ (address(bob, Some(Magic + 1)) -> 1L))
    assertEquals(
      applied(fitting(foreign), utxo, foreign).map(_ => ()),
      Left(ByronError.NetworkMagicMismatch(Some(Magic), Some(Magic + 1)))
    )
  }

  test("unknown attribute refusals distinguish transaction and address payloads") {
    val good = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    assertEquals(
      apply(
        good.copy(tx =
          good.tx.copy(attributes = Vector(BigInt(0) -> Bytes.fromArray(new Array[Byte](128))))
        )
      ),
      Left(ByronError.UnknownAttributes(ByronError.AttributeOwner.Transaction))
    )
    val attrs = Cb.map(Cb.uint(3) -> Cb.bytes(Bytes.fromArray(Array.fill(128)(0.toByte))))
    val payload = Cb.arr(
      Cb.bytes(ByronAddress.rootOf(ByronAddress.VerKey, bob.extended, attrs)),
      attrs,
      Cb.uint(0)
    )
    val address = Cb.arr(Cb.tag24(payload), ByronCbor.uint(ByronCbor.crc32(payload)))
    val excessiveAddress = good.tx.copy(outputs = Vector(ByronOut(address, 1)))
    assertEquals(
      ByronLedger.outputs(config, excessiveAddress),
      Left(ByronError.UnknownAttributes(ByronError.AttributeOwner.Address))
    )
  }

  test("closed Byron discriminators retain the existing diagnostic text") {
    val diagnostics = Vector(
      ByronError.ProofMismatch(ByronError.Proof.Delegation) ->
        "delegation payload does not match the header's proof",
      ByronError.ProofMismatch(ByronError.Proof.Transaction) ->
        "transaction payload does not match the header's proof",
      ByronError.ProofMismatch(ByronError.Proof.Update) ->
        "update payload does not match the header's proof",
      ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.InputBalance) ->
        "lovelace out of range (input balance)",
      ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.OutputBalance) ->
        "lovelace out of range (output balance)",
      ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.Fee) ->
        "lovelace out of range (fee)",
      ByronError.UnknownAttributes(ByronError.AttributeOwner.Address) ->
        "too many unknown attribute bytes in address",
      ByronError.UnknownAttributes(ByronError.AttributeOwner.Transaction) ->
        "too many unknown attribute bytes in transaction"
    )
    diagnostics.foreach((error, expected) => assertEquals(error.message, expected))
  }

  test("an unknown input is refused") {
    val ghost = aux(
      config,
      Seq((TxIn(Bytes.fromArray(Array.fill(32)(9.toByte)), 0), alice, false)),
      Seq(bobAddr -> 1)
    )
    assert(apply(ghost).left.exists(_.isInstanceOf[ByronError.MissingInput]))
  }

  test("the wrong key signing is refused: a valid signature that does not hash to the address") {
    val forged = aux(config, Seq((addrIn(aliceAddr), bob, false)), Seq(bobAddr -> 99000000))
    assert(apply(forged).left.exists(_.isInstanceOf[ByronError.WrongKey]))
  }

  test("the address root covers the attributes encoded again, not as written") {
    // `checkAddrSpendingData` hashes `Address' (addrType, spendingData, addrAttributes addr)`
    // (cardano-ledger f649f975, `Cardano/Chain/Common/Address.hs:306-313`, `AddressHash.hs:16-25`):
    // the decoded attributes encoded again by `encCBORAttributes` (`Attributes.hs:192-196`,
    // `AddrAttributes.hs:96-119`) at `byronProtVer`, a map with a minimal head
    // (`exactMapLenEncoding`, cardano-ledger-binary 048b78d2, `Encoding/Encoder.hs:397-430`) and
    // minimal keys and lengths. The written maps are those of two addresses the reference decodes
    // in `fixtures/reference/conway-decoding` ("attribute map with a wide key and length",
    // "unknown attribute kept with a wide length").
    val carol = key(4)
    val maps = Vector(
      ByronCbor.of(0xb8, 0x01, 0x18, 0x01, 0x42, 0x41, 0x01) -> ByronCbor.of(0xa1, 0x01, 0x42, 0x41,
        0x01),
      ByronCbor.of(0xa1, 0x05, 0x58, 0x02, 0x01, 0x02) -> ByronCbor.of(0xa1, 0x05, 0x42, 0x01, 0x02)
    )
    def rootOver(attributes: Bytes) =
      ByronCbor.addressHash(
        Cb.arr(Cb.uint(0), Cb.arr(Cb.uint(0), Cb.bytes(carol.extended)), attributes)
      )
    def address(root: Bytes, attributes: Bytes) =
      val body = Cb.arr(Cb.bytes(root), attributes, Cb.uint(0))
      Cb.arr(Cb.tag24(body), Cb.uint(ByronCbor.crc32(body)))
    def spend(addr: Bytes) =
      val in = addrIn(addr)
      val a = aux(config, Seq((in, carol, false)), Seq(bobAddr -> 1000000))
      (in, apply(a, utxo0.updated(in, ByronOut(addr, 10000000))).map(_ => ()))
    maps.foreach { (written, canonical) =>
      val canonicalRoot = address(rootOver(canonical), written)
      assertEquals(ByronAddress.decode(canonicalRoot).map(_.attributes), Right(written))
      assertEquals(spend(canonicalRoot)._2, Right(()), written.hex)
      val (in, verdict) = spend(address(rootOver(written), written))
      assertEquals(verdict, Left(ByronError.WrongKey(in)), written.hex)
    }
  }

  test("a signature over other content is refused") {
    val good = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val witness = good.witnesses.head match
      case ByronWitness.VerKey(k, s) =>
        ByronWitness.VerKey(k, Bytes(s.value.updated(5, (s.value(5) ^ 1).toByte)))
      case other => other
    val bad = good.copy(witnesses = Vector(witness))
    assert(apply(bad).left.exists(_.isInstanceOf[ByronError.WrongSignature]))
  }

  test("a signature made for another network is refused") {
    val other =
      ByronLedger.Config(genesis.copy(protocolMagic = Magic + 1), requiresNetworkMagic = true)
    val a = aux(
      other,
      Seq((addrIn(aliceAddr), alice, false)),
      Seq(bobAddr -> 1000000, aliceAddr -> 50000000)
    )
    assert(apply(a).left.exists(_.isInstanceOf[ByronError.WrongSignature]))
  }

  test("a redeem input needs a redeem witness and pays no fee") {
    val redeem = aux(config, Seq((addrIn(redeemAddr), redeemer, true)), Seq(aliceAddr -> 5000000))
    val next = apply(redeem).fold(e => fail(e.toString), identity)
    assert(!next.contains(addrIn(redeemAddr)))
    assertEquals(next(TxIn(redeem.tx.id, 0)).value, BigInt(5000000))
    // a verification-key witness cannot spend a redeem address
    val wrong = aux(config, Seq((addrIn(redeemAddr), redeemer, false)), Seq(aliceAddr -> 5000000))
    assert(apply(wrong) match {
      case Left(ByronError.WrongKey(_)) => true
      case _                            => false
    })
  }

  test("outputs on an address of another network are refused") {
    val foreign = address(bob, Some(Magic + 1))
    val a = spendAlice(Seq(foreign -> 1000000, aliceAddr -> 50000000))
    assert(apply(a).left.exists(_.isInstanceOf[ByronError.NetworkMagicMismatch]))
    val noMagic = address(bob, None)
    assert(apply(spendAlice(Seq(noMagic -> 1000000, aliceAddr -> 50000000))) match {
      case Left(ByronError.NetworkMagicMismatch(Some(_), None)) => true
      case _                                                    => false
    })
  }

  test("a transaction above the maximum size is refused") {
    val many = (0 until 90).map(i => address(key(i % 200), Some(Magic)) -> 1000L)
    val big = spendAlice(many :+ (aliceAddr -> 1000000L))
    assert(big.raw.size > 4096)
    assert(apply(big).left.exists(_.isInstanceOf[ByronError.TxTooLarge]))
  }

  test("a transaction cannot spend the same UTxO entry twice in one block") {
    val first = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val next = apply(first).toOption.get
    // the entry is gone: replaying the transaction fails
    assert(apply(first, next).left.exists(_.isInstanceOf[ByronError.MissingInput]))
  }

  test("a transaction with the same input twice is counted once (the input set)") {
    val in = addrIn(aliceAddr)
    val twice = aux(
      config,
      Seq((in, alice, false), (in, alice, false)),
      Seq(bobAddr -> 1000000, aliceAddr -> 50000000)
    )
    val next = apply(twice).fold(e => fail(e.toString), identity)
    assertEquals(next.size, 4)
  }

  test("surplus witnesses are ignored, as upstream's zip does") {
    val a = aux(
      config,
      Seq((addrIn(aliceAddr), alice, false)),
      Seq(bobAddr -> 1000000, aliceAddr -> 50000000)
    )
    val extra = a.copy(witnesses = a.witnesses ++ a.witnesses)
    assert(apply(extra).isRight)
  }

  // `updateUTxOTxWitness` zips the inputs' addresses with the witnesses and nothing counts them
  // (`Chain/UTxO/Validation.hs:379-397`, cardano-ledger f649f975): an input past the last witness
  // is spent unsigned, and the witnesses that are there belong to the first inputs.
  test("inputs past the last witness are spent unsigned, as upstream's zip does") {
    def spending(inputs: Vector[TxIn], signers: Vector[Key]): ByronTxAux =
      val encoded = tx(inputs, Seq(bobAddr -> 1000000L))
      val witnesses = signers.map(signTx(config, ByronSig.SignTx, _, false, txId(encoded)))
      decodeAux(Cb.arr(encoded, Cb.arr(witnesses*)))
    val fromAlice = addrIn(aliceAddr)
    val fromBob = addrIn(bobAddr)
    for signers <- Vector(Vector(alice), Vector.empty) do
      val short = spending(Vector(fromAlice, fromBob), signers)
      assertEquals(short.witnesses.size, signers.size)
      val next = apply(short).fold(e => fail(e.toString), identity)
      assertEquals(
        next,
        utxo0 - fromAlice - fromBob + (TxIn(short.tx.id, 0) -> ByronOut(bobAddr, 1000000))
      )
    // alice's witness is held against the first input, which is bob's
    assertEquals(
      apply(spending(Vector(fromBob, fromAlice), Vector(alice))),
      Left(ByronError.WrongKey(fromBob))
    )
  }

  test("minimum fee: 155381 + ceil(43.946 * size) lovelace") {
    assertEquals(params.txFeePolicy.minimumFee(0), Right(BigInt(155381)))
    assertEquals(params.txFeePolicy.minimumFee(1), Right(BigInt(155381 + 44)))
    assertEquals(params.txFeePolicy.minimumFee(1000), Right(BigInt(155381 + 43946)))
    assertEquals(params.txFeePolicy.minimumFee(1001), Right(BigInt(155381 + 43946 + 44)))
  }

  test("linear fee arithmetic failures retain their typed cause through transaction admission") {
    val transaction = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val impossible =
      params.copy(txFeePolicy = TxFeePolicy(ByronLedger.MaxLovelace * 1000000000, 1000000000))
    assertEquals(
      ByronLedger.applyTx(config, impossible, utxo0, transaction),
      Left(
        ByronError.FeeCalculation(
          TxFeePolicy.Error.Overflow(ByronLedger.MaxLovelace + transaction.raw.size)
        )
      )
    )
  }

  property("value is conserved: inputs = outputs + fee, and the UTxO total falls by the fee") {
    forAll(Gen.choose(1000000L, 90000000L)) { sent =>
      val template = spendAlice(Seq(bobAddr -> sent, aliceAddr -> 1000000))
      val fee = minFee(template)
      val change = 100000000L - sent - fee
      val tx = spendAlice(Seq(bobAddr -> sent, aliceAddr -> change))
      val result = apply(tx)
      // the minimum fee may differ by a few bytes from the template (integer widths): both outcomes
      // are consistent with the rule
      result match
        case Right(next) =>
          val before = utxo0.values.map(_.value).sum
          val after = next.values.map(_.value).sum
          val paid = BigInt(100000000L) - tx.tx.outputs.map(_.value).sum
          after == before - paid && params.txFeePolicy.minimumFee(tx.raw.size).exists(paid >= _)
        case Left(ByronError.FeeTooSmall(min, actual)) => actual < min
        case Left(other)                               => fail(other.toString)
    }
  }

  // Issue 438: a provider that fails on a witness is no verdict on it, not a wrong signature.
  private val failure = providerFailure
  private val defect = ProviderDefect.Ed25519(failure)

  test("a verifier that fails on a witness is a provider defect, not WrongSignature") {
    val spend = spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000))
    val failing = config.copy(signatures = failingOn(ByronSig.SignTx, config.magic, failure))
    assertEquals(
      ByronLedger.applyTx(failing, params, utxo0, spend).map(_ => ()),
      Left(defect)
    )
    // the working provider accepts the same transaction
    assert(apply(spend).isRight)
  }

  test("a verifier that fails on a redeem witness is a provider defect, not WrongSignature") {
    val spend = aux(config, Seq((addrIn(redeemAddr), redeemer, true)), Seq(bobAddr -> 4000000))
    val failing = config.copy(signatures = failingOn(ByronSig.SignRedeemTx, config.magic, failure))
    assertEquals(
      ByronLedger.applyTx(failing, params, utxo0, spend).map(_ => ()),
      Left(defect)
    )
    assert(apply(spend).isRight)
  }

  test("the ledger cannot be started when the provider fails on a genesis certificate") {
    val failing = config.copy(signatures = failingVerifier(failure))
    assertEquals(ByronLedger.initial(failing).map(_ => ()), Left(defect))
    assert(ByronLedger.initial(config).isRight)
  }

  test("the Merkle root of transactions splits at the largest power of two below the count") {
    def leaf(b: Bytes) = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(ByronCbor.of(0) ++ b)
    def node(l: Bytes, r: Bytes) =
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(ByronCbor.of(1) ++ l ++ r)
    val txs = (1 to 6).map(i => Bytes.fromArray(Array.fill(i)(i.toByte))).toVector
    val l = txs.map(leaf)
    assertEquals(ByronTx.merkleRoot(txs.take(1)), l(0))
    assertEquals(ByronTx.merkleRoot(txs.take(2)), node(l(0), l(1)))
    assertEquals(ByronTx.merkleRoot(txs.take(3)), node(node(l(0), l(1)), l(2)))
    assertEquals(ByronTx.merkleRoot(txs.take(4)), node(node(l(0), l(1)), node(l(2), l(3))))
    assertEquals(
      ByronTx.merkleRoot(txs.take(5)),
      node(node(node(l(0), l(1)), node(l(2), l(3))), l(4))
    )
    assertEquals(
      ByronTx.merkleRoot(txs),
      node(node(node(l(0), l(1)), node(l(2), l(3))), node(l(4), l(5)))
    )
    assertEquals(
      ByronTx.merkleRoot(Vector.empty),
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(Bytes.empty)
    )
  }

  // ---------------------------------------------------------------------------------------------
  // The order of the checks (#969). A transaction with two faults is refused with the one that
  // `updateUTxOTxWitness` meets first (cardano-ledger f649f975, `Cardano/Chain/UTxO/Validation.hs`):
  // the input addresses and witnesses (373-390), `validateTxAux` (189-217: size, minimum fee, output
  // balance, input balance, fee, minimum fee reached), then `validateTx` through `updateUTxOTx`
  // (247-258, 365-370: transaction attributes, then each output's attributes and network magic). An
  // output address that does not decode fails before all of them, with the transaction's decoding
  // (`TxOut`'s `decCBOR`, `Cardano/Chain/UTxO/Tx.hs:216-219`). The order is read from that source;
  // these cases are not replayed through the reference.

  /** A transaction, the UTxO it spends from and the parameters it is checked under. */
  private final case class Checked(aux: ByronTxAux, utxo: Map[TxIn, ByronOut], params: ByronParams):
    def tx(f: ByronTx => ByronTx): Checked = copy(aux = aux.copy(tx = f(aux.tx)))
    def address(index: Int, to: Bytes): Checked =
      tx(t => t.copy(outputs = t.outputs.updated(index, t.outputs(index).copy(address = to))))
    def values(paid: BigInt*): Checked =
      tx(t => t.copy(outputs = t.outputs.zip(paid).map((o, v) => o.copy(value = v))))
    def verdict: Either[ByronError | ProviderDefect, Unit] =
      ByronLedger.applyTx(config, params, utxo, aux).map(_ => ())

  /** A fault and the error it alone is refused with. */
  private final case class Fault(name: String, inject: Checked => Checked, error: ByronError)

  private val spentIn = addrIn(aliceAddr)
  private val clean =
    Checked(spendAlice(Seq(bobAddr -> 1000000, aliceAddr -> 50000000)), utxo0, params)
  private val cleanSize = clean.aux.raw.size

  private val excessiveAttributes =
    val attrs = Cb.map(Cb.uint(3) -> Cb.bytes(Bytes.fromArray(Array.fill(128)(0.toByte))))
    val payload = Cb.arr(
      Cb.bytes(ByronAddress.rootOf(ByronAddress.VerKey, bob.extended, attrs)),
      attrs,
      Cb.uint(0)
    )
    Cb.arr(Cb.tag24(payload), ByronCbor.uint(ByronCbor.crc32(payload)))
  private val undecodable = Cb.arr()
  private val undecodableCause =
    ByronAddress.decode(undecodable).fold(identity, a => fail(s"an address: $a"))

  private val missingInput =
    Fault("a missing input", c => c.copy(utxo = c.utxo - spentIn), ByronError.MissingInput(spentIn))
  private val wrongSignature = Fault(
    "a wrong signature",
    c =>
      c.copy(aux = c.aux.copy(witnesses = c.aux.witnesses.map {
        case ByronWitness.VerKey(k, s) =>
          ByronWitness.VerKey(k, Bytes(s.value.updated(5, (s.value(5) ^ 1).toByte)))
        case other => other
      })),
    ByronError.WrongSignature(spentIn)
  )

  /** The transaction witnessed by `signer` alone, with a valid signature. */
  private def witnessedBy(signer: Key)(c: Checked): Checked =
    val signed =
      ByronSig.tag(ByronSig.SignTx, config.magic) ++ ByronCbor.of(0x58, 0x20) ++ c.aux.tx.id
    c.copy(aux =
      c.aux.copy(witnesses = Vector(ByronWitness.VerKey(signer.extended, signer.sign(signed))))
    )
  private val wrongKey =
    Fault("a witness of another key", witnessedBy(bob), ByronError.WrongKey(spentIn))
  private val tooLarge = Fault(
    "a transaction too large",
    c => c.copy(params = c.params.copy(maxTxSize = cleanSize - 1)),
    ByronError.TxTooLarge(cleanSize - 1, cleanSize)
  )
  private val feeCalculation = Fault(
    "a minimum fee out of range",
    c =>
      c.copy(params =
        c.params.copy(txFeePolicy = TxFeePolicy(ByronLedger.MaxLovelace * 1000000000, 1000000000))
      ),
    ByronError.FeeCalculation(TxFeePolicy.Error.Overflow(ByronLedger.MaxLovelace + cleanSize))
  )
  private val outputBalance = Fault(
    "an output balance out of range",
    _.values(ByronLedger.MaxLovelace, 1),
    ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.OutputBalance)
  )
  private val inputBalance = Fault(
    "an input balance out of range",
    c => c.copy(utxo = c.utxo.updated(spentIn, ByronOut(aliceAddr, ByronLedger.MaxLovelace + 1))),
    ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.InputBalance)
  )
  private val feeUnderflow = Fault(
    "outputs above the inputs",
    _.values(99999999, 2),
    ByronError.LovelaceOutOfRange(ByronError.LovelaceContext.Fee)
  )
  private val feeTooSmall = Fault(
    "a fee below the minimum",
    _.values(1000000, 98999999),
    ByronError.FeeTooSmall(minFee(clean.aux), 1)
  )
  private val txAttributes = Fault(
    "unknown transaction attributes",
    _.tx(_.copy(attributes = Vector(BigInt(0) -> Bytes.fromArray(new Array[Byte](128))))),
    ByronError.UnknownAttributes(ByronError.AttributeOwner.Transaction)
  )
  private val addressAttributes = Fault(
    "unknown address attributes in the first output",
    _.address(0, excessiveAttributes),
    ByronError.UnknownAttributes(ByronError.AttributeOwner.Address)
  )
  private val networkMagic = Fault(
    "another network in the first output",
    _.address(0, address(bob, Some(Magic + 1))),
    ByronError.NetworkMagicMismatch(Some(Magic), Some(Magic + 1))
  )
  private val undecodableOutput = Fault(
    "an undecodable address in the last output",
    _.address(1, undecodable),
    ByronError.Decode(undecodableCause)
  )

  private val faults = Vector(
    missingInput,
    wrongSignature,
    wrongKey,
    tooLarge,
    feeCalculation,
    outputBalance,
    inputBalance,
    feeUnderflow,
    feeTooSmall,
    txAttributes,
    addressAttributes,
    networkMagic,
    undecodableOutput
  )

  test("each fault of the check-order cases alone is refused with its own error") {
    assertEquals(clean.verdict, Right(()))
    faults.foreach(f => assertEquals(f.inject(clean).verdict, Left(f.error), f.name))
  }

  /** The pairs whose first error the order decides: the fault the reference meets first, then the
    * other.
    */
  private val firstOfPairs: Vector[(Fault, Fault)] =
    val feeSide = Vector(feeCalculation, outputBalance, inputBalance, feeUnderflow, feeTooSmall)
    val validateTx = Vector(txAttributes, addressAttributes, networkMagic)
    val decodedFirst = Vector(
      missingInput,
      wrongSignature,
      wrongKey,
      tooLarge,
      txAttributes,
      addressAttributes,
      networkMagic
    )
    feeSide.flatMap(fee => validateTx.map(fee -> _)) ++
      Vector(
        outputBalance -> inputBalance,
        feeCalculation -> outputBalance,
        feeCalculation -> inputBalance,
        feeCalculation -> feeUnderflow
      ) ++ decodedFirst.map(undecodableOutput -> _)

  firstOfPairs.foreach { (first, second) =>
    test(s"first error: ${first.name} before ${second.name}") {
      val both = second.inject(first.inject(clean))
      assertEquals(both.verdict, Left(first.error))
      assertEquals(
        first.inject(second.inject(clean)).verdict,
        Left(first.error),
        "injected reversed"
      )
    }
  }
