// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{ParamUpdate, ProtocolParams, UpdateChecks}
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyPpup
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  EraTag,
  FuturePParams as StoredFuturePParams,
  Genesis,
  KeyHash,
  ShelleyBasedEra,
  ShelleyGovState as StoredShelleyGovState,
  Sorted,
  Word64
}
import xyz.kd5ujc.scarab.plutus.ExUnits

/** The node's record of an Alonzo or Babbage governance state holding a proposal in a stored form
  * an earlier build left, read through the era's glue as the flat rule applies it (#85, owner
  * decision of 2026-11-30 on the plan's question 2,
  * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7285989390): a field kept unread
  * (key 17 holding text, https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7222565136)
  * and a field in a form the era's decoder refuses (key 20 as an indefinite list,
  * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7232304451). Each record reads,
  * writes back as it is stored, and votes for the parameters the flat rule's vote gives
  * (`UpdateChecks.voted`), applied or not alike.
  */
class LegacyProposalRecordSuite extends FunSuite:
  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private def hex(s: String): Bytes = right(s)(Bytes.fromHex(s))

  private def delegate(i: Int): KeyHash[Genesis] =
    right("genesis key hash")(KeyHash.fromBytes[Genesis](Bytes(Vector.fill[Byte](28)(i.toByte))))

  private val quorum: Word64 = Word64.fromUnsigned(3L)

  /** Parameters both eras read, whose sizes leave an update's room below the block body's. */
  private val current: ProtocolParams = ProtocolParams.empty.copy(
    minFeeA = 44,
    minFeeB = 155381,
    maxBlockBodySize = 65536,
    maxTxSize = 16384,
    maxBlockHeaderSize = 1100,
    keyDeposit = 2000000,
    poolDeposit = 500000000,
    eMax = 18,
    nOpt = 500,
    a0 = Rational(3, 10),
    rho = Rational(3, 1000),
    tau = Rational(1, 5),
    protocolMajor = 6,
    protocolMinor = 0,
    minPoolCost = 340000000,
    coinsPerUTxOWord = 34482,
    coinsPerUTxOByte = 4310,
    costModels = Map(0 -> Vector.fill(166)(BigInt(1))),
    priceMem = Rational(577, 10000),
    priceSteps = Rational(721, 10000000),
    maxTxExUnits = ExUnits(10000000, 10000000000L),
    maxBlockExUnits = ExUnits(50000000, 40000000000L),
    maxValueSize = 5000,
    collateralPercentage = 150,
    maxCollateralInputs = 3
  )

  /** A record whose current proposals are `proposals`, the first `n` delegates' each. */
  private def record(proposals: Vector[ParamUpdate]): StoredShelleyGovState =
    StoredShelleyGovState(
      Sorted.map(proposals.zipWithIndex.map((u, i) => delegate(i + 1) -> u)),
      Sorted.empty,
      current,
      current,
      StoredFuturePParams.NoPParamsUpdate
    )

  /** Read through the glue, written back as stored, and voted as the flat rule votes: the era's
    * prediction written over the current parameters is the flat rule's.
    */
  private def judged[E <: EraTag](what: String, proposals: Vector[ParamUpdate])(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Option[ProtocolParams] =
    given EraPParams[E] = r.pparamsOf
    val g = record(proposals)
    val era = right(s"$what read")(ShelleyGovStateRecord.fromStored[E](g))
    assertEquals(ShelleyGovStateRecord.toStored[E](era, g), g, s"$what: written back")
    val eraVote = ShelleyPpup
      .votedKeptFuturePParams[E](era.sgsCurProposals, era.sgsCurPParams, quorum)
      .map(r.storedPParams(_, current))
    val flatVote =
      UpdateChecks
        .voted[E](current, g.curProposals.iterator.map((k, u) => k.bytes -> u).toMap, quorum)
    assertEquals(eraVote, flatVote, s"$what: the vote")
    eraVote

  private val unread = ParamUpdate(Map(0 -> hex("01"), 17 -> hex("6161")))
  private val canonicalUnits = ParamUpdate(Map(20 -> hex("821a000f42401a3b9aca00")))
  private val indefiniteUnits = ParamUpdate(Map(20 -> hex("9f1a000f42401a3b9aca00ff")))

  private def cases[E <: EraTag](era: String)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    def run(what: String, proposals: Vector[ParamUpdate]): Option[ProtocolParams] =
      judged[E](s"$era $what", proposals)

    test(s"$era: a field kept unread is read, kept apart and never adopted, as the flat rule") {
      val read = right("read")(KeptPParamsUpdate.fromRecord[E](unread, current))
      assertEquals(read.unread, SortedMap(17 -> hex("6161")))
      assertEquals(read.stored, unread)
      // the quorum proposes it: neither applies it
      assertEquals(run("unread at the quorum", Vector.fill(3)(unread)), None)
      // the unread field's bytes take part in the count: three proposals of key 0 alone win
      assert(
        run(
          "unread beside its readable part",
          Vector.fill(2)(unread) ++ Vector.fill(3)(
            ParamUpdate(Map(0 -> hex("01")))
          )
        ).exists(_.minFeeA == 1)
      )
    }

    test(s"$era: a field in a stored form the era's decoder refuses is read as the flat rule") {
      assert(KeptPParamsUpdate.fromStored[E](indefiniteUnits)(using r.pparamsOf, r.eraOf).isLeft)
      val read = right("read")(KeptPParamsUpdate.fromRecord[E](indefiniteUnits, current))
      val canonical = right("canonical")(KeptPParamsUpdate.fromRecord[E](canonicalUnits, current))
      // the value the canonical form gives, the stored bytes kept
      assertEquals(read, canonical)
      assertEquals(read.stored, indefiniteUnits)
      val voted = run("indefinite at the quorum", Vector.fill(3)(indefiniteUnits))
      assertEquals(voted.map(_.maxTxExUnits), Some(ExUnits(1000000, 1000000000L)))
      // counted with the canonical form as one update
      assertEquals(
        run("indefinite and canonical", Vector(indefiniteUnits, canonicalUnits, indefiniteUnits)),
        voted
      )
    }

  cases[Alonzo]("Alonzo")
  cases[Babbage]("Babbage")
