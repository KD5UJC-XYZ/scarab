// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.node.RecordedLeiosSetup
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, Tx as FlatTx, Utxo}
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.{DelegsEra, Outcome, Rec}
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTestKit, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  DelegsEnv,
  ShelleyDelegPredFailure,
  ShelleyDelegsPredFailure,
  ShelleyDelplPredFailure,
  ShelleyLedgerPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.{Convert, Globals, RuleT, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  Accounts,
  Allegra,
  Alonzo,
  Babbage,
  Build,
  Coin,
  Credential,
  DState,
  DeltaCoin,
  EpochNo,
  EraTag,
  GenesisDelegate,
  KeyHash,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  SlotNo,
  Sorted,
  Staking,
  TxIx,
  UtxoTables,
  VRFVerKeyHash,
  Withdrawals
}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.mempool.LocalSubmission
import xyz.kd5ujc.scarab.node.ntc.{LedgerFailureCbor, ReferenceRefusalSuite}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.{Family, RefusalEra}
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}

/** Shelley's DELEGS on the era types of `E` (cardano-ledger f649f975 `Shelley/Rules/Delegs.hs`)
  * against the flat `ShelleyDelegs` and the reference's recorded verdicts, on the recorded data:
  *
  *   - the era-walking captures (`fixtures/eras` and `fixtures/chain-dep`, each replayed from
  *     genesis by the node's rules): the certificates their blocks of the era hold (counted; only
  *     Shelley's hold any), each transaction's judged on the state before its block ticked to its
  *     slot, its withdrawals drained, accepted both ways as the reference accepted them and leaving
  *     the node's certificate state after the block; and on every state of the era, the
  *     certificates its accounts, pools and genesis delegations make (each delegated again,
  *     registered again, unregistered, each pool registered again and retired, a genesis key
  *     delegated to its own pair and to another's, a MIR certificate from each pot and a transfer),
  *     as one transaction and each alone, the two rules giving the same failures in order or the
  *     same certificate state after;
  *   - the refusal corpora's cases of the era with certificates, each on the reference's state
  *     ticked to its slot: the same judgment both ways; a case refused by DELEG and POOL alone is
  *     the reference's refusal, byte for byte, and one they do not refuse is accepted by DELEGS.
  */
abstract class ShelleyDelegsCorpus[E <: EraTag](
    name: String,
    protocolEra: ProtocolEra,
    refusalEra: RefusalEra
)(using d: DelegsEra[E], sbe: ShelleyBasedEra[E])
    extends FunSuite
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = s"delegs-corpus-${name.toLowerCase}.jsonl"

  /** The certificates of a transaction of the era, read by the era's decoder at the 11.1 layout. */
  protected def certificatesOf(envelope: Bytes): Vector[TxCert[E]]

  /** The withdrawals of a transaction of the era, read as [[certificatesOf]] reads it. */
  protected def withdrawalsOf(envelope: Bytes): Withdrawals

  /** The parameters in force in `nes`, the node's record. */
  protected def pparamsOf(nes: NewEpochState[E]): node.ProtocolParams

  /** The counts the corpora give, asserted so that a loader that loses a case fails. */
  protected val blocks: Map[String, (Int, Int)]
  protected val certificates: Map[String, Int]
  protected val states: Map[String, Int]
  protected val alone: Map[String, (Int, Int, Int)]
  protected val reached: Set[Either[Int, Int]]
  protected val refusalCases: Int
  protected val refusedAlone: Int

  /** The refusal corpora's cases of the era that certificates and other rules refuse together, by
    * their label: the failures DELEGS gives, in the era's own types and the reference's order, as
    * the reference's rendering of each case names them.
    */
  protected val mixed: Map[String, List[Rec[E]]]

  protected def delegF(f: ShelleyDelegPredFailure[E]): Rec[E] = EraDelegsRun.delegF[E](f)

  protected def keyCred(hex: String): Credential[Staking] =
    Credential.KeyHashObj[Staking](
      right("key")(KeyHash.fromBytes[Staking](right("hex")(Bytes.fromHex(hex))))
    )

  protected def delegKinds(fs: ShelleyDelegPredFailure[E]*): Set[Either[Int, Int]] =
    fs.map(f => Left(f.ordinal)).toSet

  protected val zeroCred: Credential[Staking] =
    Credential.KeyHashObj[Staking](
      right("key")(KeyHash.fromBytes[Staking](Bytes.fromArray(Array.fill(28)(0.toByte))))
    )
  protected val zeroGenDeleg: KeyHash[GenesisDelegate] =
    right("delegate")(KeyHash.fromBytes[GenesisDelegate](Bytes.fromArray(Array.fill(28)(0.toByte))))
  protected val zeroVrf: VRFVerKeyHash =
    right("vrf")(VRFVerKeyHash.fromBytes(Bytes.fromArray(Array.fill(32)(0.toByte))))

  /** Whether the era runs below version 5 only, where no MIR transfer is allowed, so the deltas of
    * the pots are zero on every state; the flat DELEG counts a delta below version 5, the
    * reference's does not (`Shelley/Rules/Deleg.hs:358-360`, cardano-ledger f649f975), so the two
    * agree only there.
    */
  protected def belowVersion5: Boolean = false

  private def right[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)
  private val t = d.t

  // ---- the captures

  private final case class Capture(
      globals: Globals,
      states: Vector[(SlotNo, NewEpochState[E])],
      blocks: Int,
      transactions: Int,
      certificates: Int,
      withCertificates: Vector[CertifiedBlock]
  )

  /** A block of the era whose transactions hold certificates: its slot, the node's state before it
    * and after it, and its transactions.
    */
  private final case class CertifiedBlock(
      slot: SlotNo,
      before: MirrorState,
      after: NewEpochState[E],
      transactions: Vector[Block.Transaction]
  )

  /** The transaction `tx` of a block as it is sent alone: `[body, witnesses, auxiliary data]`. */
  private def envelopeOf(tx: Block.Transaction): Bytes =
    Bytes.fromArray(Array(0x83.toByte)) ++ tx.body ++ tx.witnesses ++
      tx.auxiliaryData.getOrElse(Bytes.fromArray(Array(0xf6.toByte)))

  private def eraState(what: String, m: MirrorState): NewEpochState[E] =
    MirrorStep.nesOf(m) match
      case Some(i: EraNes.InEra[e]) =>
        NewEpochState.retype(i.era, sbe)(i.nes).getOrElse(fail(s"$what: not $name"))
      case other => fail(s"$what: $other")

  private def lines(path: Path): Vector[Bytes] =
    Files
      .readAllLines(path)
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(l => right(s"$path")(Bytes.fromHex(l)))

  /** The capture in `dir` replayed from genesis, the state after each block of the era kept. */
  private def capture(dir: String): Capture =
    val setup =
      right(dir)(NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis")))
    val raws = lines(Path.of(dir, "blocks.hex"))
    val (_, kept) =
      raws.zipWithIndex.foldLeft(
        (setup.mirrorStart, Vector.empty[(Block, MirrorState, MirrorState)])
      ) { case ((state, acc), (raw, i)) =>
        val block = right(s"$dir block $i")(Block.decode(raw, setup.geometry.byron.epochSlots))
        val next = right(s"$dir block $i")(MirrorSteps.block(setup, state, block.header, raw))
        (next, if block.era == protocolEra then acc :+ (block, state, next) else acc)
      }
    val txs = kept.flatMap {
      case (b: Block.Shelley, _, _) =>
        b.transactions.map(parts => right("transaction")(FlatTx.fromBlock(parts, protocolEra)))
      case _ => Vector.empty
    }
    Capture(
      Globals(setup.globals, setup.geometry),
      kept.map((b, _, m) => right("slot")(SlotNo.fromBigInt(b.header.slot)) -> eraState(dir, m)),
      kept.size,
      txs.size,
      txs.map(_.body.certificates.size).sum,
      kept.collect {
        case (b: Block.Shelley, before, after)
            if b.transactions.exists(tx => certificatesOf(envelopeOf(tx)).nonEmpty) =>
          CertifiedBlock(
            right("slot")(SlotNo.fromBigInt(b.header.slot)),
            before,
            eraState(dir, after),
            b.transactions
          )
      }
    )

  private lazy val captures: Map[String, Capture] =
    Vector("fixtures/eras", "fixtures/chain-dep").map(dir => dir -> capture(dir)).toMap

  /** The certificates a state's accounts, pools and genesis delegations make. */
  private def made(globals: Globals, nes: NewEpochState[E], epoch: EpochNo): Vector[TxCert[E]] =
    val cert = d.certState(nes.es.ls.cert)
    val accounts = cert.dState.accounts.states.toVector
    val pools = cert.pState.stakePools.toVector
    val firstPool = pools.headOption.map(_._1)
    val unknown = Credential.KeyHashObj[Staking](
      right("key")(
        xyz.kd5ujc.scarab.ledger.state.KeyHash
          .fromBytes[Staking](Bytes.fromArray(Array.fill(28)(0xee.toByte)))
      )
    )
    val delegations = accounts.flatMap { (c, a) =>
      a.pool.orElse(firstPool).map(p => t.mkDelegStakeTxCert(c, p)).toVector
    } ++ firstPool.map(p => t.mkDelegStakeTxCert(unknown, p))
    val again = accounts.map((c, _) => t.mkRegTxCert(c))
    val unregistered = accounts.map((c, _) => t.mkUnRegTxCert(c))
    val poolCerts = pools.flatMap { (id, p) =>
      val params = Build.stakePoolParams(
        node.PoolParams(
          id.bytes,
          p.vrf.bytes,
          p.pledge.value,
          p.cost.value,
          p.margin,
          node.RewardAccount(globals.networkId.wire, Convert.back(p.accountId)),
          p.owners.map(_.bytes).toSet,
          p.relays,
          None
        )
      )
      Vector(
        t.mkRegPoolTxCert(params),
        t.mkRetirePoolTxCert(id, EpochNo.fromUnsigned(epoch.word.bits + 1))
      )
    }
    val genesis = cert.dState.genDelegs.toVector
    val genesisCerts = genesis.take(2).zip(genesis.drop(1).take(1) ++ genesis.take(1)).flatMap {
      case ((g, own), (_, other)) =>
        Vector(own, other).map(pair =>
          t.mkGenesisDelegTxCert(
            GenesisDelegCert(
              g,
              right("delegate")(xyz.kd5ujc.scarab.ledger.state.KeyHash.fromBytes(pair.delegate)),
              right("vrf")(xyz.kd5ujc.scarab.ledger.state.VRFVerKeyHash.fromBytes(pair.vrf))
            )
          )
        )
    }
    val mirs = accounts.headOption.toVector.flatMap((c, _) =>
      Vector(
        t.mkMirTxCert(
          MIRCert(
            MIRPot.ReservesMIR,
            MIRTarget.StakeAddressesMIR(Sorted.map(Vector(c -> DeltaCoin(1))))
          )
        ),
        t.mkMirTxCert(
          MIRCert(
            MIRPot.TreasuryMIR,
            MIRTarget.StakeAddressesMIR(Sorted.map(Vector(c -> DeltaCoin(2))))
          )
        ),
        t.mkMirTxCert(MIRCert(MIRPot.TreasuryMIR, MIRTarget.SendToOppositePotMIR(Coin(BigInt(3)))))
      )
    )
    delegations ++ poolCerts ++ genesisCerts ++ mirs ++ again ++ unregistered

  private def judge(
      globals: Globals,
      nes: NewEpochState[E],
      slot: SlotNo,
      certs: Vector[TxCert[E]]
  ): Outcome[E] =
    val epoch = right("epoch")(EpochNo.fromBigInt(globals.epochOf(slot.toBigInt)))
    val cert = d.certState(nes.es.ls.cert)
    val b = EraDelegsRun.both[E](
      globals,
      slot,
      epoch,
      TxIx.minBound,
      pparamsOf(nes),
      nes.es.chainAccount,
      cert,
      certs
    )
    recordedAs(s"${slot.toBigInt}", Vector(b.cell))
    b.told.foreach(told =>
      assertEquals(
        told,
        EraDelegsRun.expectedTold[E](epoch, cert.pState.stakePools.keySet.map(_.bytes).toSet, certs)
      )
    )
    b.era

  if belowVersion5 then
    test(s"$name: every state of the captures has no delta of the pots, which needs a transfer") {
      captures.toVector.sortBy(_._1).foreach { (dir, c) =>
        assertEquals(c.states.size, states(dir), dir)
        c.states.foreach { (slot, nes) =>
          val ir = d.certState(nes.es.ls.cert).dState.iRewards
          assertEquals(
            (ir.deltaReserves, ir.deltaTreasury),
            (DeltaCoin(0), DeltaCoin(0)),
            s"$dir $slot"
          )
          assert(pparamsOf(nes).protocolMajor < 5, s"$dir $slot")
        }
      }
    }

  test(s"$name: the captures' blocks of the era, their transactions and certificates") {
    assertEquals(
      captures.view.mapValues(c => (c.blocks, c.transactions)).toMap,
      blocks
    )
    assertEquals(captures.view.mapValues(_.certificates).toMap, certificates)
  }

  recordedTest(
    "name-captures-certificates",
    s"$name: the captures' certificates, each transaction's on the state before it: accepted both ways, the state after the block the node's"
  ) {
    val judged = captures.toVector
      .sortBy(_._1)
      .map { (dir, c) =>
        c.withCertificates.map { r =>
          val what = s"$dir ${r.slot}"
          val before = eraState(what, r.before)
          val ticked = right(s"$what tick")(Sts(Tick.sts[E])(c.globals, (), before, r.slot))
          val epoch = right("epoch")(EpochNo.fromBigInt(c.globals.epochOf(r.slot.toBigInt)))
          val accountsL = d.c.certDStateL.andThen(DState.accounts[Accounts[E]])
          val after = r.transactions.zipWithIndex.foldLeft(ticked.es.ls.cert) {
            // a transaction whose scripts fail runs no DELEGS and keeps the certificate state
            // (`Alonzo/Rules/Ledger.hs:119-130`, cardano-ledger f649f975); none before Alonzo fails
            case (cert, (tx, _)) if !tx.isValid => cert
            case (cert, (tx, i)) =>
              val envelope = envelopeOf(tx)
              // LEDGER drains the withdrawn accounts before DELEGS (`Shelley/Rules/Ledger.hs:323-329`,
              // cardano-ledger f649f975)
              val drained = accountsL.modify(
                EraAccounts.drainAccounts[E](withdrawalsOf(envelope), _)(using d.a)
              )(cert)
              val b = EraDelegsRun.both[E](
                c.globals,
                r.slot,
                epoch,
                right("index")(TxIx.txIxFromIntegral(i).toRight(i)),
                pparamsOf(ticked),
                ticked.es.chainAccount,
                d.certState(drained),
                certificatesOf(envelope)
              )
              recordedAs(s"$what $i", Vector(b.cell))
              b.era match
                case Outcome.Accepted(state) => d.certState.flip(state)
                case refused                 => fail(s"$what transaction $i: $refused")
          }
          assertEquals(d.certState(after), d.certState(r.after.es.ls.cert), what)
          val (valid, failing) = r.transactions.partition(_.isValid)
          def count(txs: Vector[Block.Transaction]): Int =
            txs.map(tx => certificatesOf(envelopeOf(tx)).size).sum
          (count(valid), count(failing))
        }
      }
      .flatten
    val applied = judged.map(_._1).sum
    val skipped = judged.map(_._2).sum
    // every certificate of the captures is either applied or in a transaction whose scripts fail;
    // no captured transaction with certificates fails its scripts
    assertEquals(applied + skipped, certificates.values.sum)
    assertEquals(skipped, 0)
    // the counts too, so that an era whose captures hold no certificate has a row of its own
    recordedAs("certificates", Vector(s"$applied/$skipped"))
  }

  /** The certificates `nes` makes judged on it, together and each alone, then those accepted alone
    * with a fresh account registered and delegated: the outcomes, those alone, and the joint one.
    */
  private def sweep(
      c: Capture,
      dir: String,
      fresh: Credential[Staking],
      slot: SlotNo,
      nes: NewEpochState[E]
  ): (Vector[Outcome[E]], Vector[Outcome[E]], Outcome[E]) =
    val epoch = right("epoch")(EpochNo.fromBigInt(c.globals.epochOf(slot.toBigInt)))
    val certs = made(c.globals, nes, epoch)
    assert(certs.nonEmpty, s"$dir $slot")
    val whole = judge(c.globals, nes, slot, certs)
    val each = certs.map(cert => cert -> judge(c.globals, nes, slot, Vector(cert)))
    // the certificates accepted alone, together, with a fresh account registered and delegated
    val pool = d.certState(nes.es.ls.cert).pState.stakePools.headOption.map(_._1)
    val kept = each.collect { case (cert, Outcome.Accepted(_)) => cert }
    val together =
      kept ++ (t.mkRegTxCert(fresh) +: pool.map(t.mkDelegStakeTxCert(fresh, _)).toVector)
    val joint = judge(c.globals, nes, slot, together)
    joint match
      case Outcome.Accepted(after) =>
        assertEquals(
          after.dState.accounts.states.get(fresh).map(_.ptr),
          Some(node.Ptr.ofCertificate(slot.toBigInt, 0, kept.size)),
          s"$dir $slot"
        )
        assertEquals(after.dState.accounts.states.get(fresh).flatMap(_.pool), pool)
      case Outcome.Refused(_) => ()
    (whole +: each.map(_._2), each.map(_._2), joint)

  recordedTest(
    "name-state-captures-2",
    s"$name: on every state of the captures, the certificates its state makes, together and each alone"
  ) {
    val fresh = Credential.KeyHashObj[Staking](
      right("key")(
        xyz.kd5ujc.scarab.ledger.state.KeyHash
          .fromBytes[Staking](Bytes.fromArray(Array.fill(28)(0xdd.toByte)))
      )
    )
    captures.toVector.sortBy(_._1).foreach { (dir, c) =>
      assertEquals(c.states.size, states(dir), dir)
      val judged = c.states.map { (slot, nes) =>
        recordedGroup(s"$dir ${slot.toBigInt}")(sweep(c, dir, fresh, slot, nes))
      }
      val each = judged.flatMap(_._2)
      assertEquals(
        (
          each.count(_.isInstanceOf[Outcome.Accepted[?]]),
          each.count(_.isInstanceOf[Outcome.Refused[?]]),
          judged.count(_._3.isInstanceOf[Outcome.Accepted[?]])
        ),
        alone(dir),
        dir
      )
      // the failures the states reach, by their constructor in the era's own types
      val kinds = judged
        .flatMap(_._1)
        .flatMap {
          case Outcome.Refused(fs) => fs.map(kindOf)
          case Outcome.Accepted(_) => Nil
        }
        .toSet
      assertEquals(kinds, reached, dir)
    }
  }

  /** A failure of DELEG or POOL by the ordinal of its era constructor. */
  private def kindOf(f: Rec[E]): Either[Int, Int] = f match
    case ShelleyDelegsPredFailure.DelplFailure(delpl) =>
      d.delpl(delpl) match
        case ShelleyDelplPredFailure.DelegFailure(g) => Left(d.deleg(g).ordinal)
        case ShelleyDelplPredFailure.PoolFailure(p)  => Right(d.pool(p).ordinal)

  // ---- the refusal corpora

  private final case class Recorded(
      label: String,
      families: Vector[Family],
      reason: Bytes,
      id: Bytes,
      globals: Globals,
      ticked: NewEpochState[E],
      slot: SlotNo,
      certificates: Vector[TxCert[E]]
  )

  private lazy val recorded: Vector[Recorded] =
    val loaded = right("the refusal corpus")(
      ReferenceRefusalSuite.load(Path.of("fixtures/reference/refusals"))
    )
    loaded.corpora.filter(_.era == refusalEra).flatMap { c =>
      val setup = right(s"${c.path} genesis")(
        RecordedLeiosSetup.fromFiles(c.build)(name => c.genesis.get(name).map(_.toArray))
      )
      val globals = Globals(setup.globals, setup.geometry)
      val codecs = right(s"${c.path} layout")(ReferenceRefusalSuite.stateCodecs(c.build))
      c.cases.flatMap { rc =>
        val what = s"${c.path}/${rc.label}"
        val bytes = right(s"$what item")(LocalSubmission.unwrap(rc.item)).raw
        val certs = certificatesOf(bytes)
        Option.when(certs.nonEmpty) {
          val nes = right(s"$what state")(
            codecs.newEpochState[E].decodeBytes(c.states(rc.state), HaskellState.limits)
          )
          val known = right(s"$what UTxO")(UtxoCodecs.utxo.decodeBytes(c.utxos(rc.utxo)))
          val funded = NewEpochState
            .ledger[E]
            .modify(ls => ls.copy[E](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(known)))))(
              nes
            )
          val slot = right("slot")(SlotNo.fromBigInt(rc.tipSlot + 1))
          val ticked = right(s"$what tick")(Sts(Tick.sts[E])(globals, (), funded, slot))
          val flat = right(s"$what flat")(FlatTx.fromEnvelope(bytes, protocolEra))
          // the flat rule judges the flat decoder's certificates, the era's read the same
          assertEquals(
            certs.map(c => BabbageTestKit.flatCertRep(d.rep.shelleyTxCert(c))),
            flat.body.certificates,
            what
          )
          Recorded(what, rc.families, rc.reason, flat.body.id, globals, ticked, slot, certs)
        }
      }
    }

  private val certificateFamilies: Set[Family] = Set(Family.DELEGS, Family.DELEG, Family.POOL)

  recordedTest(
    "name-refusal-corpora",
    s"$name: the refusal corpora's cases with certificates: the same judgment both ways, the reference's verdict"
  ) {
    assertEquals(recorded.size, refusalCases)
    recorded.foreach { r =>
      val outcome = judge(r.globals, r.ticked, r.slot, r.certificates)
      val refusedHere = r.families.count(certificateFamilies)
      outcome match
        case Outcome.Refused(fs) => assertEquals(fs.size, refusedHere, r.label)
        case Outcome.Accepted(_) => assertEquals(refusedHere, 0, r.label)
    }
  }

  recordedTest(
    "name-cases-other",
    s"$name: the cases other rules refuse too: DELEGS's failures, each the reference's constructor and value"
  ) {
    val together = recorded.filter(r =>
      r.families.exists(certificateFamilies) && !r.families.forall(certificateFamilies)
    )
    assertEquals(together.map(_.label.split('/').last).toSet, mixed.keySet)
    together.foreach { r =>
      // both ways first, then the era's failures one level below LEDGER, which reports them in
      // that order
      judge(r.globals, r.ticked, r.slot, r.certificates)
      assertEquals(belowLedger(r).toChain.toList, mixed(r.label.split('/').last), r.label)
    }
  }

  /** The era DELEGS's failures of a refusal case, in the era's own types, one level below LEDGER,
    * in the order LEDGER reports them.
    */
  private def belowLedger(r: Recorded): cats.data.NonEmptyChain[Rec[E]] =
    val epoch = right("epoch")(EpochNo.fromBigInt(r.globals.epochOf(r.slot.toBigInt)))
    val env = DelegsEnv[E](
      r.slot,
      epoch,
      TxIx.minBound,
      d.pparams(pparamsOf(r.ticked)),
      d.tx(),
      r.ticked.es.chainAccount
    )
    EraDelegsRun.era[E](
      r.globals,
      env,
      r.ticked.es.ls.cert,
      r.certificates,
      RuleT.Policy.Accumulate,
      depth = 1
    ) match
      case Right(Left(fs)) => fs
      case other           => fail(s"${r.label}: $other")

  test(
    s"$name: the cases refused by DELEG and POOL alone are the reference's refusals, byte for byte"
  ) {
    val only = recorded.filter(_.families.forall(certificateFamilies))
    assertEquals(only.size, refusedAlone)
    only.foreach { r =>
      val failures =
        belowLedger(r).map(f => ShelleyLedgerPredFailure.DelegsFailure[E](d.delegs.flip(f)))
      assertEquals(
        LedgerFailureCbor.applyTxError[E](d.mempool, failures),
        Right(r.reason),
        r.label
      )
    }
  }

/** Shelley's DELEGS on Babbage's era types against the flat rule and the reference's verdicts. */
class BabbageDelegsCorpusSuite
    extends ShelleyDelegsCorpus[Babbage]("Babbage", ProtocolEra.Babbage, RefusalEra.Babbage)(using
      DelegsEra.babbage,
      ShelleyBasedEra.SBabbage
    ):
  private val t = EraTx.babbage

  protected def certificatesOf(envelope: Bytes): Vector[TxCert[Babbage]] =
    val tx = BabbageTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Babbage's decoder: $e"), identity)
    t.bodyOf.certs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using t.bodyOf.top)

  protected def withdrawalsOf(envelope: Bytes): Withdrawals =
    val tx = BabbageTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Babbage's decoder: $e"), identity)
    t.bodyOf.withdrawals[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  protected def pparamsOf(nes: NewEpochState[Babbage]): node.ProtocolParams =
    nes.es.ls.utxo.gov.curPParams

  protected val blocks: Map[String, (Int, Int)] =
    Map("fixtures/eras" -> (188, 2), "fixtures/chain-dep" -> (196, 2))
  protected val certificates: Map[String, Int] =
    Map("fixtures/eras" -> 0, "fixtures/chain-dep" -> 0)
  protected val states: Map[String, Int] = Map("fixtures/eras" -> 188, "fixtures/chain-dep" -> 196)
  protected val alone: Map[String, (Int, Int, Int)] =
    Map("fixtures/eras" -> (2557, 1767, 188), "fixtures/chain-dep" -> (2645, 1863, 196))
  // a balance left, a registration again, an unknown account delegated, a genesis key's delegate
  // and VRF key held by another, and MIR from the stability window before the next epoch
  protected val reached: Set[Either[Int, Int]] =
    delegKinds(
      ShelleyDelegPredFailure.StakeKeyNonZeroAccountBalanceDELEG[Babbage](Coin(0)),
      ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Babbage](zeroCred),
      ShelleyDelegPredFailure.StakeDelegationImpossibleDELEG[Babbage](zeroCred),
      ShelleyDelegPredFailure.DuplicateGenesisDelegateDELEG[Babbage](zeroGenDeleg),
      ShelleyDelegPredFailure.DuplicateGenesisVRFDELEG[Babbage](zeroVrf),
      ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG[Babbage](
        Mismatch[RelLT, SlotNo](SlotNo.fromUnsigned(0L), SlotNo.fromUnsigned(0L))
      )
    )
  protected val refusalCases: Int = 9
  protected val refusedAlone: Int = 7
  // `mir-signed-intermediate-{reserves,treasury}`: beside UTXOW's `MIRInsufficientGenesisSigsUTXOW`,
  // three MIR certificates too late (`Mismatch (RelLT) {supplied: SlotNo 6997, expected: SlotNo
  // 6975}`) and two `MIRProducesNegativeUpdate`, in the reference's order
  protected val mixed: Map[String, List[Rec[Babbage]]] =
    val late = delegF(
      ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG[Babbage](
        Mismatch[RelLT, SlotNo](SlotNo.fromUnsigned(6997L), SlotNo.fromUnsigned(6975L))
      )
    )
    val negative = delegF(ShelleyDelegPredFailure.MIRProducesNegativeUpdate[Babbage]())
    val failures = List(late, late, negative, late, negative)
    Map(
      "mir-signed-intermediate-reserves" -> failures,
      "mir-signed-intermediate-treasury" -> failures
    )

/** Shelley's DELEGS on Alonzo's era types against the flat rule and the reference's verdicts. */
class AlonzoDelegsCorpusSuite
    extends ShelleyDelegsCorpus[Alonzo]("Alonzo", ProtocolEra.Alonzo, RefusalEra.Alonzo)(using
      DelegsEra.alonzo,
      ShelleyBasedEra.SAlonzo
    ):
  private val t = EraTx.alonzo

  protected def certificatesOf(envelope: Bytes): Vector[TxCert[Alonzo]] =
    val tx = AlonzoTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Alonzo's decoder: $e"), identity)
    t.bodyOf.certs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using t.bodyOf.top)

  protected def withdrawalsOf(envelope: Bytes): Withdrawals =
    val tx = AlonzoTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Alonzo's decoder: $e"), identity)
    t.bodyOf.withdrawals[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  protected def pparamsOf(nes: NewEpochState[Alonzo]): node.ProtocolParams =
    nes.es.ls.utxo.gov.curPParams

  protected val blocks: Map[String, (Int, Int)] =
    Map("fixtures/eras" -> (192, 2), "fixtures/chain-dep" -> (198, 2))
  protected val certificates: Map[String, Int] =
    Map("fixtures/eras" -> 0, "fixtures/chain-dep" -> 0)
  protected val states: Map[String, Int] = Map("fixtures/eras" -> 192, "fixtures/chain-dep" -> 198)
  protected val alone: Map[String, (Int, Int, Int)] =
    Map("fixtures/eras" -> (2892, 1524, 192), "fixtures/chain-dep" -> (2991, 1563, 198))
  // a balance left, a registration again, an unknown account delegated, a genesis key's delegate
  // and VRF key held by another, and MIR from the stability window before the next epoch
  protected val reached: Set[Either[Int, Int]] =
    delegKinds(
      ShelleyDelegPredFailure.StakeKeyNonZeroAccountBalanceDELEG[Alonzo](Coin(0)),
      ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Alonzo](zeroCred),
      ShelleyDelegPredFailure.StakeDelegationImpossibleDELEG[Alonzo](zeroCred),
      ShelleyDelegPredFailure.DuplicateGenesisDelegateDELEG[Alonzo](zeroGenDeleg),
      ShelleyDelegPredFailure.DuplicateGenesisVRFDELEG[Alonzo](zeroVrf),
      ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG[Alonzo](
        Mismatch[RelLT, SlotNo](SlotNo.fromUnsigned(0L), SlotNo.fromUnsigned(0L))
      )
    )
  protected val refusalCases: Int = 3
  protected val refusedAlone: Int = 2
  // `deleg-stake-key-registered`: `StakeKeyAlreadyRegisteredDELEG (KeyHashObj (KeyHash {unKeyHash =
  // "86e324c222caf456c7ccf8871ee316c0aeb49675022275b024312721"}))` beside a UTXO failure
  protected val mixed: Map[String, List[Rec[Alonzo]]] = Map(
    "deleg-stake-key-registered" -> List(
      delegF(
        ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Alonzo](
          keyCred("86e324c222caf456c7ccf8871ee316c0aeb49675022275b024312721")
        )
      )
    )
  )

/** Shelley's DELEGS on Shelley's era types against the flat rule and the reference's verdicts. */
class ShelleyDelegsCorpusSuite
    extends ShelleyDelegsCorpus[Shelley]("Shelley", ProtocolEra.Shelley, RefusalEra.Shelley)(using
      DelegsEra.shelley,
      ShelleyBasedEra.SShelley
    ):
  private val t = EraTx.shelley

  protected def certificatesOf(envelope: Bytes): Vector[TxCert[Shelley]] =
    val tx = ShelleyTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Shelley's decoder: $e"), identity)
    t.bodyOf.certs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using t.bodyOf.top)

  protected def withdrawalsOf(envelope: Bytes): Withdrawals =
    val tx = ShelleyTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Shelley's decoder: $e"), identity)
    t.bodyOf.withdrawals[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  protected def pparamsOf(nes: NewEpochState[Shelley]): node.ProtocolParams =
    nes.es.ls.utxo.gov.curPParams

  protected val blocks: Map[String, (Int, Int)] =
    Map("fixtures/eras" -> (100, 2), "fixtures/chain-dep" -> (100, 2))
  protected val certificates: Map[String, Int] =
    Map("fixtures/eras" -> 9, "fixtures/chain-dep" -> 9)
  protected val states: Map[String, Int] = Map("fixtures/eras" -> 100, "fixtures/chain-dep" -> 100)
  protected val alone: Map[String, (Int, Int, Int)] =
    Map("fixtures/eras" -> (1420, 785, 100), "fixtures/chain-dep" -> (1420, 785, 100))
  // a registration again, an unknown account delegated, a genesis key's delegate and VRF key held
  // by another, a MIR certificate the reserves cannot pay, MIR from the stability window before the
  // next epoch and a transfer below version 5
  protected val reached: Set[Either[Int, Int]] =
    delegKinds(
      ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Shelley](zeroCred),
      ShelleyDelegPredFailure.StakeDelegationImpossibleDELEG[Shelley](zeroCred),
      ShelleyDelegPredFailure.DuplicateGenesisDelegateDELEG[Shelley](zeroGenDeleg),
      ShelleyDelegPredFailure.DuplicateGenesisVRFDELEG[Shelley](zeroVrf),
      ShelleyDelegPredFailure.InsufficientForInstantaneousRewardsDELEG[Shelley](
        MIRPot.ReservesMIR,
        Mismatch[RelLTEQ, Coin](Coin(0), Coin(0))
      ),
      ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG[Shelley](
        Mismatch[RelLT, SlotNo](SlotNo.fromUnsigned(0L), SlotNo.fromUnsigned(0L))
      ),
      ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed[Shelley]()
    )
  protected val refusalCases: Int = 3
  protected val refusedAlone: Int = 2
  // `deleg-stake-key-registered`: `StakeKeyAlreadyRegisteredDELEG (KeyHashObj (KeyHash {unKeyHash =
  // "7fdd4701f59b426da5893ef84b3f71fa269d9a7120453a8431d6ad84"}))` beside a UTXO failure
  protected val mixed: Map[String, List[Rec[Shelley]]] = Map(
    "deleg-stake-key-registered" -> List(
      delegF(
        ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Shelley](
          keyCred("7fdd4701f59b426da5893ef84b3f71fa269d9a7120453a8431d6ad84")
        )
      )
    )
  )
  override protected def belowVersion5: Boolean = true

/** Shelley's DELEGS on Allegra's era types against the flat rule and the reference's verdicts. */
class AllegraDelegsCorpusSuite
    extends ShelleyDelegsCorpus[Allegra]("Allegra", ProtocolEra.Allegra, RefusalEra.Allegra)(using
      DelegsEra.allegra,
      ShelleyBasedEra.SAllegra
    ):
  private val t = EraTx.allegra

  protected def certificatesOf(envelope: Bytes): Vector[TxCert[Allegra]] =
    val tx = AllegraTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Allegra's decoder: $e"), identity)
    t.bodyOf.certs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using t.bodyOf.top)

  protected def withdrawalsOf(envelope: Bytes): Withdrawals =
    val tx = AllegraTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Allegra's decoder: $e"), identity)
    t.bodyOf.withdrawals[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  protected def pparamsOf(nes: NewEpochState[Allegra]): node.ProtocolParams =
    nes.es.ls.utxo.gov.curPParams

  protected val blocks: Map[String, (Int, Int)] =
    Map("fixtures/eras" -> (100, 1), "fixtures/chain-dep" -> (100, 1))
  protected val certificates: Map[String, Int] =
    Map("fixtures/eras" -> 0, "fixtures/chain-dep" -> 0)
  protected val states: Map[String, Int] = Map("fixtures/eras" -> 100, "fixtures/chain-dep" -> 100)
  protected val alone: Map[String, (Int, Int, Int)] =
    Map("fixtures/eras" -> (1570, 730, 100), "fixtures/chain-dep" -> (1570, 730, 100))
  // a registration again, an unknown account delegated, a genesis key's delegate and VRF key held
  // by another, MIR from the stability window before the next epoch and a transfer below version 5
  protected val reached: Set[Either[Int, Int]] =
    delegKinds(
      ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Allegra](zeroCred),
      ShelleyDelegPredFailure.StakeDelegationImpossibleDELEG[Allegra](zeroCred),
      ShelleyDelegPredFailure.DuplicateGenesisDelegateDELEG[Allegra](zeroGenDeleg),
      ShelleyDelegPredFailure.DuplicateGenesisVRFDELEG[Allegra](zeroVrf),
      ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG[Allegra](
        Mismatch[RelLT, SlotNo](SlotNo.fromUnsigned(0L), SlotNo.fromUnsigned(0L))
      ),
      ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed[Allegra]()
    )
  protected val refusalCases: Int = 3
  protected val refusedAlone: Int = 2
  // `deleg-stake-key-registered`: `StakeKeyAlreadyRegisteredDELEG (KeyHashObj (KeyHash {unKeyHash =
  // "6b736bf1ef0bcc3851cf956561a823e7b0432e5a708ac6e433fe9166"}))` beside a UTXO failure
  protected val mixed: Map[String, List[Rec[Allegra]]] = Map(
    "deleg-stake-key-registered" -> List(
      delegF(
        ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Allegra](
          keyCred("6b736bf1ef0bcc3851cf956561a823e7b0432e5a708ac6e433fe9166")
        )
      )
    )
  )
  override protected def belowVersion5: Boolean = true

/** Shelley's DELEGS on Mary's era types against the flat rule and the reference's verdicts. */
class MaryDelegsCorpusSuite
    extends ShelleyDelegsCorpus[Mary]("Mary", ProtocolEra.Mary, RefusalEra.Mary)(using
      DelegsEra.mary,
      ShelleyBasedEra.SMary
    ):
  private val t = EraTx.mary

  protected def certificatesOf(envelope: Bytes): Vector[TxCert[Mary]] =
    val tx = MaryTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Mary's decoder: $e"), identity)
    t.bodyOf.certs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using t.bodyOf.top)

  protected def withdrawalsOf(envelope: Bytes): Withdrawals =
    val tx = MaryTx
      .fromEnvelope(envelope, StateLayout.Node11_1)
      .fold(e => fail(s"Mary's decoder: $e"), identity)
    t.bodyOf.withdrawals[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  protected def pparamsOf(nes: NewEpochState[Mary]): node.ProtocolParams =
    nes.es.ls.utxo.gov.curPParams

  protected val blocks: Map[String, (Int, Int)] =
    Map("fixtures/eras" -> (98, 1), "fixtures/chain-dep" -> (96, 1))
  protected val certificates: Map[String, Int] =
    Map("fixtures/eras" -> 0, "fixtures/chain-dep" -> 0)
  protected val states: Map[String, Int] = Map("fixtures/eras" -> 98, "fixtures/chain-dep" -> 96)
  protected val alone: Map[String, (Int, Int, Int)] =
    Map("fixtures/eras" -> (1550, 704, 98), "fixtures/chain-dep" -> (1510, 698, 96))
  // a registration again, an unknown account delegated, a genesis key's delegate and VRF key held
  // by another, MIR from the stability window before the next epoch and a transfer below version 5
  protected val reached: Set[Either[Int, Int]] =
    delegKinds(
      ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Mary](zeroCred),
      ShelleyDelegPredFailure.StakeDelegationImpossibleDELEG[Mary](zeroCred),
      ShelleyDelegPredFailure.DuplicateGenesisDelegateDELEG[Mary](zeroGenDeleg),
      ShelleyDelegPredFailure.DuplicateGenesisVRFDELEG[Mary](zeroVrf),
      ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG[Mary](
        Mismatch[RelLT, SlotNo](SlotNo.fromUnsigned(0L), SlotNo.fromUnsigned(0L))
      ),
      ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed[Mary]()
    )
  protected val refusalCases: Int = 3
  protected val refusedAlone: Int = 2
  // `deleg-stake-key-registered`: `StakeKeyAlreadyRegisteredDELEG (KeyHashObj (KeyHash {unKeyHash =
  // "d052f87541a31921a32cda462863e27e052fa21a03b7ea94835661c3"}))` beside a UTXO failure
  protected val mixed: Map[String, List[Rec[Mary]]] = Map(
    "deleg-stake-key-registered" -> List(
      delegF(
        ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Mary](
          keyCred("d052f87541a31921a32cda462863e27e052fa21a03b7ea94835661c3")
        )
      )
    )
  )
  override protected def belowVersion5: Boolean = true
