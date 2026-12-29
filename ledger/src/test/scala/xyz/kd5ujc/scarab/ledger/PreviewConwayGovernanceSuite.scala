// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.plutus.ExUnits
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.crypto.witness.{StrictEd25519, VerificationResult}
import munit.FunSuite
import scala.jdk.CollectionConverters.*

/** Real Preview (protocol version 11) Conway blocks with governance and Plutus V3: the
  * state-independent parts of the rules. `fixtures/preview/conway-governance.hex` holds the blocks,
  * `conway-governance.json` what an explorer reported for their transactions and the cost models of
  * the epochs, so decoding, transaction ids, witnesses and the script data hash are checked against
  * independent data. Full validation needs the ledger state at the block and is out of reach here.
  */
class PreviewConwayGovernanceSuite extends FunSuite:
  private val manifest: Json =
    parse(Files.readString(Path.of("fixtures/preview/conway-governance.json")))
      .fold(e => fail(e.getMessage), identity)

  private val blocks: Vector[Block.Shelley] =
    Files
      .readAllLines(Path.of("fixtures/preview/conway-governance.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(Block.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: Block.Shelley => b }

  private val txs: Vector[(Block.Shelley, era.conway.ConwayTx)] =
    blocks.flatMap(b =>
      b.transactions.map(t =>
        b -> era.conway.ConwayTx
          .decode(t, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
          .fold(e => fail(s"tx ${t.id.hex}: $e"), identity)
      )
    )

  private val byId: Map[String, (Block.Shelley, era.conway.ConwayTx)] =
    txs.map(x => x._2.body.id.hex -> x).toMap

  private def tx(id: String): era.conway.ConwayTx =
    byId.getOrElse(id, fail(s"transaction $id is not in the fixture"))._2

  private def field(j: Json, name: String): Json =
    j.hcursor.downField(name).focus.getOrElse(Json.Null)
  private def text(j: Json, name: String): String = field(j, name).asString.getOrElse("")
  private def array(j: Json, name: String): Vector[Json] =
    field(j, name).asArray.getOrElse(Vector.empty)

  test(
    "the captured Conway blocks decode, commit to their bodies and run protocol version 10 or 11"
  ) {
    assert(blocks.size >= 20)
    blocks.foreach { b =>
      assertEquals(b.bodyHash, b.header.bodyHash)
      assert(b.header.protocolVersion._1 >= 10)
    }
    assert(txs.size > 40)
  }

  test("every vkey witness of every transaction verifies against the transaction id") {
    txs.foreach { case (_, t) =>
      assertEquals(t.body.id, Blake2b.hash256.hash(t.body.raw))
      t.wits.vkeys.foreach { w =>
        assertEquals(
          StrictEd25519.verify(w.vkey, w.signature, t.body.id),
          Right(VerificationResult.SignatureVerified),
          s"tx ${t.body.id.hex}"
        )
      }
    }
  }

  test("proposal transactions decode to the proposals the explorer lists") {
    val expected = array(manifest, "proposals")
    assertEquals(expected.size, 14)
    expected.foreach { entry =>
      val id = text(entry, "id")
      val body = tx(id).body
      val listed = array(entry, "proposals")
      val props = body.proposalProcedures.toVector
      assertEquals(props.size, listed.size, s"proposals of $id")
      listed.foreach { p =>
        val decoded = props(field(p, "index").as[Int].toOption.get).read
        assertEquals(decoded.deposit, field(p, "deposit").as[BigInt].toOption.get)
        assertEquals(
          Bytes(decoded.returnAccount.credential.hash.value).hex,
          text(p, "returnAccount").drop(2),
          s"return account of $id"
        )
        val previous = text(p, "previous")
        val (kind, prev) = decoded.action match
          case GovAction.ParameterChange(pr, _, _)    => ("ParameterChange", pr)
          case GovAction.HardFork(pr, _, _)           => ("HardForkInitiation", pr)
          case GovAction.TreasuryWithdrawals(_, _)    => ("TreasuryWithdrawals", None)
          case GovAction.NoConfidence(pr)             => ("NoConfidence", pr)
          case GovAction.UpdateCommittee(pr, _, _, _) => ("NewCommittee", pr)
          case GovAction.NewConstitution(pr, _, _)    => ("NewConstitution", pr)
          case GovAction.Info                         => ("InfoAction", None)
        assertEquals(kind, text(p, "type"), s"kind of $id")
        assertEquals(prev.map(i => s"${i.txId.hex}#${i.index}").getOrElse(""), previous)
        // the explorer's rendering of the action
        val description = field(p, "description")
        decoded.action match
          case GovAction.TreasuryWithdrawals(ws, policy) =>
            val listedAmounts = array(description, "contents").head.asArray.get
              .map(e => e.asArray.get(1).as[BigInt].toOption.get)
            assertEquals(ws.map(_._2).toList, listedAmounts.toList)
            assertEquals(
              policy.map(_.hex),
              array(description, "contents").lift(1).flatMap(_.asString)
            )
          case GovAction.ParameterChange(_, update, policy) =>
            val parameters = array(description, "contents")(1).asObject.get
            assertEquals(update.keys.size, parameters.size)
            // the explorer names each parameter; the typed value must be the one it reports
            assertEquals(
              update.collectFirst { case ConwayParam.MinPoolCost(v) => v.value },
              parameters("minPoolCost").flatMap(_.as[BigInt].toOption),
              s"minPoolCost of $id"
            )
            assertEquals(
              policy.map(_.hex),
              array(description, "contents").lift(2).flatMap(_.asString)
            )
          case GovAction.HardFork(_, major, minor) =>
            val version = array(description, "contents")(1)
            assertEquals(field(version, "major").as[BigInt].toOption, Some(major))
            assertEquals(field(version, "minor").as[BigInt].toOption, Some(minor))
          case GovAction.UpdateCommittee(_, removed, added, _) =>
            val contents = array(description, "contents")
            assertEquals(contents(1).asArray.get.size, removed.size)
            assertEquals(
              contents(2).asObject.map(_.size).orElse(contents(2).asArray.map(_.size)),
              Some(added.size)
            )
          case GovAction.NewConstitution(_, script, anchor) =>
            val constitution = array(description, "contents")(1)
            assertEquals(text(field(constitution, "anchor"), "url"), anchor.url)
            assertEquals(text(field(constitution, "anchor"), "dataHash"), anchor.hash.hex)
            assertEquals(field(constitution, "script").asString, script.map(_.hex))
          case _ => ()
      }
    }
  }

  test("vote transactions decode to the votes the explorer lists") {
    array(manifest, "votes").foreach { entry =>
      val id = text(entry, "id")
      val body = tx(id).body
      val cast = body.votingProcedures.unVotingProcedures.flatMap { case (voter, ps) =>
        ps.map { case (aid, v) => (voter, aid, v.vote) }
      }
      array(entry, "votes").foreach { v =>
        val hash = text(v, "voterHash")
        val proposal = (text(v, "proposalTx"), field(v, "proposalIndex").as[Int].toOption.get)
        val vote = text(v, "vote") match
          case "Yes"     => Vote.Yes
          case "No"      => Vote.No
          case "Abstain" => Vote.Abstain
        val found = cast.exists { case (voter, aid, cv) =>
          val h = voter match
            case Voter.DRepVoter(c)    => c.hash.hex
            case Voter.CommitteeHot(c) => c.hash.hex
            case Voter.Pool(p)         => p.hex
          h == hash && aid.txId.hex == proposal._1 && aid.index == BigInt(proposal._2) && cv == vote
        }
        assert(found, s"vote of ${text(v, "voterKind")} $hash in $id")
      }
    }
  }

  test("the DRep registration certificate carries the deposit and the anchor") {
    val entry = field(manifest, "drepRegistration")
    val body = tx(text(entry, "id")).body
    val registrations = body.certs.toVector.collect {
      case era.conway.ConwayTxCert.ConwayTxCertGov(c: era.ConwayGovCert.ConwayRegDRep) => c
    }
    assertEquals(registrations.size, 1)
    val credHex = registrations.head.credential match
      case state.Credential.KeyHashObj(h)    => h.bytes.hex
      case state.Credential.ScriptHashObj(h) => h.bytes.hex
    assertEquals(
      credHex,
      text(array(entry, "updates").head, "hex")
    )
    assertEquals(registrations.head.deposit.value, BigInt(500000000))
  }

  test(
    "transactions that use Plutus V3 have the script data hash the cost models of their epoch give"
  ) {
    val costModels: Map[String, Map[Int, Vector[BigInt]]] =
      field(manifest, "epochParams").asObject.get.toMap.map { case (epoch, params) =>
        epoch -> Vector("PlutusV1" -> 0, "PlutusV2" -> 1, "PlutusV3" -> 2).flatMap { case (n, ix) =>
          field(field(params, "costModels"), n).as[Vector[BigInt]].toOption.map(ix -> _)
        }.toMap
      }
    def hasV3(t: era.conway.ConwayTx): Boolean = t.wits.rep.scripts.values.exists(_.rep match
      case era.AlonzoScriptRep.PlutusScript(p) => p.kind == ScriptKind.PlutusV3
      case _                                   => false)
    val withHash = txs.filter(_._2.body.scriptIntegrityHash.isDefined)
    assert(withHash.exists(x => hasV3(x._2)))
    val subsets = Vector(
      Set.empty[xyz.kd5ujc.scarab.plutus.PlutusLanguage],
      Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1),
      Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V2),
      Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V3),
      Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V2, xyz.kd5ujc.scarab.plutus.PlutusLanguage.V3),
      Set(
        xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1,
        xyz.kd5ujc.scarab.plutus.PlutusLanguage.V2,
        xyz.kd5ujc.scarab.plutus.PlutusLanguage.V3
      )
    )
    withHash.foreach { case (b, t) =>
      val epoch = (b.header.slot / 86400).toString
      val models = costModels.getOrElse(epoch, fail(s"no cost models for epoch $epoch"))
      val stored = TestLedger.params(11).copy(costModels = models)
      val pp = era.PParams[state.Conway](
        era.conway.ConwayPParams.fromStored(stored).fold(e => fail(s"$e"), identity)
      )
      val matching = subsets.filter(s =>
        era.ScriptIntegrity
          .mkScriptIntegrity[state.Conway, era.TxLevel.Top](pp, t, s)(using
            era.EraTx.conway,
            era.AlonzoEraPParams.conway,
            era.EraTxWits.conway,
            era.EraTx.conway.bodyOf.top
          )
          .map(era.ScriptIntegrity.hashScriptIntegrity(_)(using era.Era.conway)) ==
          t.body.scriptIntegrityHash
      )
      assert(matching.nonEmpty, s"script data hash of ${t.body.id.hex} in epoch $epoch")
      if hasV3(t) then
        assert(
          matching.forall(_.contains(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V3)),
          s"V3 in ${t.body.id.hex}"
        )
    }
  }

  test(
    "redeemers in the map and in the list form decode and every purpose names an existing item"
  ) {
    txs.filter(_._2.wits.rep.redeemers.entries.nonEmpty).foreach { case (_, t) =>
      assert(
        t.wits.rep.redeemers.raw
          .exists(_.value.headOption.exists(b => (b & 0xe0) == 0xa0 || (b & 0xe0) == 0x80))
      )
      assert(
        t.wits.rep.redeemers.entries.size == t.wits.rep.redeemers.entries.keys
          .map(p => (p.tag, p.ix.value))
          .size
      )
      t.wits.rep.redeemers.entries.keys.foreach { p =>
        p match
          case era.conway.ConwayPlutusPurpose.ConwaySpending(a) =>
            assert(a.ix.value < t.body.spendInputs.size)
          case era.conway.ConwayPlutusPurpose.ConwayMinting(a) =>
            assert(a.ix.value < t.body.mint.size)
          case era.conway.ConwayPlutusPurpose.ConwayCertifying(a) =>
            assert(a.ix.value < t.body.certs.size)
          case era.conway.ConwayPlutusPurpose.ConwayWithdrawing(a) =>
            assert(a.ix.value < t.body.withdrawals.unWithdrawals.size)
          case era.conway.ConwayPlutusPurpose.ConwayVoting(a) =>
            assert(a.ix.value < t.body.votingProcedures.unVotingProcedures.size)
          case era.conway.ConwayPlutusPurpose.ConwayProposing(a) =>
            assert(a.ix.value < t.body.proposalProcedures.size)
      }
    }
  }

  test("fees cover the Conway minimum fee and outputs the minimum value, as the chain required") {
    val parameters = field(manifest, "epochParams").asObject.get.toMap
    def decimal(j: Json, name: String): Rational =
      Rational.fromDecimal(field(j, name).as[BigDecimal].toOption.get)
    var exact = 0
    // transactions that use no reference input need no knowledge of the ledger state for the fee
    txs.filter(_._2.body.referenceInputs.isEmpty).foreach { case (b, t) =>
      val p = parameters((b.header.slot / 86400).toString)
      val pp = TestLedger
        .params(11)
        .copy(
          minFeeA = field(p, "minFeeA").as[BigInt].toOption.get,
          minFeeB = field(p, "minFeeB").as[BigInt].toOption.get,
          priceMem = decimal(p, "priceMem"),
          priceSteps = decimal(p, "priceSteps"),
          coinsPerUTxOByte = field(p, "coinsPerUtxoByte").as[BigInt].toOption.get
        )
      val units = t.wits.rep.redeemers.entries.values
        .map(_._2)
        .foldLeft(ExUnits.zero)((acc, u) => ExUnits(acc.mem + u.mem, acc.steps + u.steps))
      val scriptFee =
        (pp.priceMem * Rational(units.mem) + pp.priceSteps * Rational(units.steps)).ceil
      val minimum = pp.minFeeA * t.sizeTxForFeeCalculation + pp.minFeeB + scriptFee
      assert(t.body.fee.value >= minimum, s"fee of ${t.body.id.hex}: ${t.body.fee} < $minimum")
      // wallets estimate the size with a few bytes to spare, so the fee exceeds the minimum by whole
      // multiples of the per-byte fee
      if units == ExUnits.zero then
        assertEquals(
          (t.body.fee.value - minimum) % pp.minFeeA,
          BigInt(0),
          s"fee of ${t.body.id.hex}"
        )
      if t.body.fee.value - minimum <= pp.minFeeA * 2 then exact += 1
      t.body.outputs.foreach { o =>
        assert(
          o.value.rep.value.lovelace >= (160 + o.size) * pp.coinsPerUTxOByte,
          s"output of ${t.body.id.hex}"
        )
      }
    }
    assert(exact >= 3, s"only $exact transactions pay within two bytes of the minimum fee")
  }
