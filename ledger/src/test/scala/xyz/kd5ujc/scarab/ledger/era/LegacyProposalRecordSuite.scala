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
      assertEquals(read.outside, SortedMap(17 -> ParamUpdate.Typed.Unread(hex("6161"))))
      assert(!read.adoptable)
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

  /** A key that is not one of the era's update keys (`key`), whose value the flat rule applies to a
    * field of its record the era does not read (`inert`): read, kept apart as the flat rule reads
    * it, counted with its value, and adopted with the update as the flat rule adopts it; the era's
    * parameters voted are the flat rule's, and its inert field is the current one's, which the flat
    * rule would set.
    */
  private def outsideCase[E <: EraTag](era: String, key: Int, inert: ProtocolParams => BigInt)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    test(
      s"$era: a key outside the era's update keys is read, counted and adopted as the flat rule"
    ) {
      given EraPParams[E] = r.pparamsOf
      val outside = ParamUpdate(Map(0 -> hex("01"), key -> hex("1863")))
      val g = record(Vector.fill(3)(outside))
      val read = right("read")(ShelleyGovStateRecord.fromStored[E](g))
      assertEquals(ShelleyGovStateRecord.toStored[E](read, g), g, "written back")
      assert(
        read.sgsCurProposals.updates.values.forall(k => k.adoptable && k.outside.keySet == Set(key))
      )
      val eraVote = ShelleyPpup
        .votedKeptFuturePParams[E](read.sgsCurProposals, read.sgsCurPParams, quorum)
        .map(r.storedPParams(_, current))
      val flatVote = UpdateChecks.voted[E](
        current,
        g.curProposals.iterator.map((k, u) => k.bytes -> u).toMap,
        quorum
      )
      assertEquals(eraVote.map(_.minFeeA), Some(BigInt(1)))
      assertEquals(eraVote.map(r.pparams), flatVote.map(r.pparams), "the era's parameters")
      assertEquals(flatVote.map(inert), Some(BigInt(99)))
      assertEquals(eraVote.map(inert), Some(inert(current)), "the inert field, not the era's")
      // with the proposals of a different value under the key, no update has the quorum
      val split = record(
        Vector.fill(2)(outside) :+ ParamUpdate(Map(0 -> hex("01"), key -> hex("1864")))
      )
      val splitRead = right("read")(ShelleyGovStateRecord.fromStored[E](split))
      assertEquals(
        ShelleyPpup
          .votedKeptFuturePParams[E](splitRead.sgsCurProposals, splitRead.sgsCurPParams, quorum),
        None
      )
      assertEquals(
        UpdateChecks
          .voted[E](current, split.curProposals.iterator.map((k, u) => k.bytes -> u).toMap, quorum),
        None
      )
    }

  /** A value of each update key in its canonical form: the flat rule's application of it, read back
    * into the era's parameter, is the era decoder's reading of it, so that the fallback of
    * `fromRecord` lands each field where the era's decoder would.
    */
  private val canonical: Map[Int, String] =
    val ratio = "d81e82010a"
    Map(
      0 -> "182c",
      1 -> "1a00025ef5",
      2 -> "1a00010000",
      3 -> "194000",
      4 -> "19044c",
      5 -> "1a001e8480",
      6 -> "1a1dcd6500",
      7 -> "12",
      8 -> "1901f4",
      9 -> ratio,
      10 -> ratio,
      11 -> ratio,
      12 -> ratio,
      13 -> "8100",
      14 -> "820600",
      16 -> "1a1443fd00",
      17 -> "1910d6",
      18 -> ("a100" + "98a6" + "01" * 166),
      19 -> ("82" + ratio + ratio),
      20 -> "821a000f42401a3b9aca00",
      21 -> "821a02faf0801b00000009502f9000",
      22 -> "191388",
      23 -> "1896",
      24 -> "03"
    )

  private def fallbackCases[E <: EraTag](era: String)(using r: ShelleyGovStateRecord[E]): Unit =
    test(s"$era: the flat rule's application of each key lands on the era decoder's field") {
      val keys =
        canonical.keys.toVector.sorted.filter(KeptPParamsUpdate.parameterOf[E](_).isDefined)
      assert(keys.sizeIs >= 20, keys.toString)
      keys.foreach { key =>
        val bytes = hex(canonical(key))
        val d = KeptPParamsUpdate.parameterOf[E](key).getOrElse(fail(s"key $key"))
        val era = right(s"key $key, era")(KeptPParamsUpdate.eraRead[E](key, bytes))
        assertEquals(
          KeptPParamsUpdate.flatRead[E](d, key, bytes, current),
          Some(era),
          s"key $key"
        )
      }
    }

  cases[Alonzo]("Alonzo")
  cases[Babbage]("Babbage")
  fallbackCases[Alonzo]("Alonzo")
  fallbackCases[Babbage]("Babbage")
  outsideCase[Alonzo]("Alonzo", 15, _.minUTxOValue)
  outsideCase[Babbage]("Babbage", 15, _.minUTxOValue)
