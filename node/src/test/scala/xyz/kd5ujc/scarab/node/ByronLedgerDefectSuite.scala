// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.consensus.{ByronRules, ByronRulesConfig, ByronState, ByronTip, FollowState}
import xyz.kd5ujc.scarab.consensus.state.PBftState
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  BlockRule,
  ChainError,
  DecodeField,
  Header,
  LedgerDecodeError,
  PeerError,
  ProviderDefect,
  TxIn,
  ValidationError,
  VerificationDefect
}
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronSig}
import xyz.kd5ujc.scarab.ledger.byron.ByronTestKit
import xyz.kd5ujc.scarab.ledger.byron.ByronTestKit.*
import munit.FunSuite
import xyz.kd5ujc.scarab.crypto.witness.VerificationError

/** A signature of the Byron ledger (a transaction witness, an update proposal) that a failing
  * provider cannot check is no verdict on the block (issue 438, folded into issue 393): the Byron
  * rules return the [[ProviderDefect]] beside their refusals, the node's block rules give
  * [[BlockFailure.Unverifiable]] and not [[BlockFailure.Byron]], and the session stops the node.
  * The same block with a working provider is accepted.
  *
  * [[ByronLedgerDefectKit.failure]] is also the source of the rows of the session matrix of
  * [[SessionFailureSuite]]: the failure it gives is what the real Byron rules produce.
  */
class ByronLedgerDefectSuite extends FunSuite:
  import ByronLedgerDefectKit.*

  private val sites = List(
    "the transaction witness" -> ByronSig.SignTx,
    "the update proposal" -> ByronSig.SignUpdateProposal
  )

  sites.foreach { (name, kind) =>
    test(s"a provider that fails on $name is no verdict on the Byron block") {
      val failing = ByronRules.update(start, block, rules(kind))
      assertEquals(failing.map(_ => ()), Left(ProviderDefect.Ed25519(providerFailure)))
      // the block-level boundary gives the unverifiable failure, never a Byron refusal
      assertEquals(
        step(kind).map(_ => ()),
        Left(BlockFailure.Unverifiable(BlockRule.Byron, ProviderDefect.Ed25519(providerFailure)))
      )
    }

    test(s"a defect on $name stops the node: no refusal, no blame") {
      val refused = ValidationError(header.point, failure(kind))
      val held = VerificationDefect(
        header.point,
        VerificationDefect.Site.Header,
        ProviderDefect.Ed25519(providerFailure)
      )
      assertEquals(refused.unverifiable, Some(held))
      assertEquals(
        SessionEnd.of(PeerError.InvalidBlock(refused)),
        SessionEnd.Unverifiable(held)
      )
      assertEquals(
        FailurePolicy.disposition(SessionEnd.Unverifiable(held)),
        Disposition.StopNode(Fatal.Unverifiable(held))
      )
      assertEquals(SessionEnd.peerError(SessionEnd.Unverifiable(held)), None)
    }
  }

  test("the same block is accepted with a working provider") {
    assert(ByronRules.update(start, block, rules(ByronSig.SignTx)) match {
      case Left(
            ProviderDefect.Ed25519(
              VerificationError.ImplementationFailure(_: java.lang.IllegalStateException)
            )
          ) =>
        true
      case _ => false
    })
    assert(ByronRules.update(start, block, working).isRight)
    assert(
      NodeRules
        .byronStep(byronState, follow, header, raw, Some(working), ReferenceBuild.Default)
        .isRight
    )
  }

  /** The Byron step's answer to `raw` under this suite's Byron header, read as `build`. */
  private def answered(raw: Bytes, build: ReferenceBuild): Either[BlockFailure, Unit] =
    NodeRules.byronStep(byronState, follow, header, raw, Some(working), build).map(_ => ())

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def items(raw: Bytes): Vector[Node] =
    Cbor.decode(raw).map(_.value) match
      case Right(Value.Arr(xs)) => xs
      case other                => fail(s"expected a list: $other")

  private lazy val leiosBlock: Bytes = Files
    .readString(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
    .linesIterator
    .map(_.split("\t", -1))
    .collectFirst { case p if p(0) == "announcing-with-txs" => hex(p(5)) }
    .getOrElse(fail("no recorded block"))

  test("a block of another era under a Byron header is refused for its era by every build") {
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        answered(leiosBlock, build),
        Left(BlockFailure.EraAnnounced(Era.Dijkstra, Era.Byron)),
        build.toString
      )
    )
  }

  test("under a Byron header 12.0 alone refuses a value past the old bound for the block's era") {
    // an output of 1,489 names under one policy, which 12.0 reads (`Mary/Value.hs:397-409`,
    // cardano-ledger 48bf9494), so that this rule refuses the block for its era. cardano-node 12.0.0
    // decodes it too and refuses it as not its header's, this one for its point
    // (`BlockFetchProtocolFailureWrongBlock`, `BlockFetch/Client.hs:253-254`, ouroboros-network
    // e1d9cb90). 11.1, 11.2 and Leios refuse it where they decode the value, as they did before the
    // readers named their build
    val names = (0 until 1489).map(i => f"42$i%04x01").mkString
    val value = s"8200a1581c${"11" * 28}b905d1$names"
    val tx = s"84a30081825820${"01" * 32}00018182581d61${"22" * 28}${value}0200a0f6f5"
    val dijkstra = items(items(leiosBlock)(1).original)(0).original
    val block = hex("820882") ++ dijkstra ++ hex(s"8381${tx}f6f6")
    ReferenceBuild.values.foreach { build =>
      (build, answered(block, build)) match
        case (ReferenceBuild.Release12_0, answer) =>
          assertEquals(answer, Left(BlockFailure.EraAnnounced(Era.Dijkstra, Era.Byron)))
        case (_, Left(BlockFailure.Decode(ChainError.Decode(_, cause)))) =>
          assertEquals(
            cause,
            LedgerDecodeError.MultiAssetTooBig(DecodeField.OutputValue, 1489, 1),
            build.toString
          )
        case (_, other) => fail(s"$build: $other")
    }
  }

object ByronLedgerDefectKit:
  private val genesisKeys = Vector.fill(4)(key())
  private val delegates = Vector.fill(4)(key())
  private val holder = key()
  private val holderAddress = address(holder, Some(Magic))
  val genesis = ByronTestKit.genesis(
    genesisKeys,
    delegates,
    nonAvvm = Vector(holderAddress -> BigInt(10000000))
  )
  private val ledgerConfig = ByronLedger.Config(genesis, requiresNetworkMagic = true)
  private val transaction = aux(
    ledgerConfig,
    Seq((TxIn(Blake2b.hash256.hash(holderAddress), 0), holder, false)),
    Seq(holderAddress -> 9000000L)
  )

  /** A signed Byron block with one transaction and one update proposal. */
  val raw: Bytes = ByronTestKit.signedBlock(
    ledgerConfig,
    genesis,
    genesisKeys(0),
    delegates(0),
    transaction,
    ByronTestKit.signedProposal(ledgerConfig, delegates(0), (1, 0, 0)),
    (1, 0, 0)
  )

  val block: Block.Byron =
    Block.decode(raw, ledgerConfig.epochSlots) match
      case Right(b: Block.Byron) => b
      case other                 => throw new AssertionError(s"expected a Byron block: $other")

  val header: Header.Byron = block.header

  /** The rules over a ledger whose provider fails on the messages of one signing kind. */
  def rules(kind: Int): ByronRules.Config =
    ByronRulesConfig(
      ledgerConfig.copy(signatures = failingOn(kind, ledgerConfig.magic, providerFailure)),
      0.6,
      None
    )

  val working: ByronRules.Config = ByronRulesConfig(ledgerConfig, 0.6, None)

  private val initial =
    ByronLedger.initial(ledgerConfig).fold(e => throw new AssertionError(e.toString), identity)

  val start: ByronRules.State =
    ByronRules.State(
      Some(ByronTip(genesis.hash, 0, 0, boundary = true)),
      initial,
      PBftState.empty
    )

  val byronState: ByronState =
    ByronState.starting(initial).copy(tip = start.tip)

  val follow: FollowState = FollowState.initial

  /** The block through the node's Byron step, over a failing provider for one signing kind. */
  def step(kind: Int) =
    NodeRules.byronStep(byronState, follow, header, raw, Some(rules(kind)), ReferenceBuild.Default)

  /** The failure the node's block rules give for the block over a provider failing on `kind`. */
  def failure(kind: Int): BlockFailure =
    step(kind).fold(identity, _ => throw new AssertionError("the failing provider was not met"))
