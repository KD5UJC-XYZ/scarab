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
  * (`UpdateChecks.voted`), applied or not alike. PPUP's state change of each update
  * (`ShelleyPpup.votedThisEpoch`, `proposedForNextEpoch`), written back by the glue, is the flat
  * rule's on every timely update, however little it changes the proposals, as the reference votes
  * on each (`Shelley/Rules/Ppup.hs:180-192`, cardano-ledger f649f975), and on every late one.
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

  /** The delegates' proposals of an update or a record, the first `n` delegates' each. */
  private def proposed(proposals: Vector[ParamUpdate]): SortedMap[KeyHash[Genesis], ParamUpdate] =
    Sorted.map(proposals.zipWithIndex.map((u, i) => delegate(i + 1) -> u))

  /** The flat rule's vote on the proposals `ps` over the current parameters. */
  private def flatVoted[E <: EraTag](ps: SortedMap[KeyHash[Genesis], ParamUpdate])(using
      sbe: ShelleyBasedEra[E]
  ): Option[ProtocolParams] =
    UpdateChecks.voted[E](current, ps.iterator.map((k, u) => k.bytes -> u).toMap, quorum)

  /** A timely update proposing `update` on the record `base`, as the era's block run applies it:
    * the record read through the glue, PPUP's state change of a timely update
    * (`ShelleyPpup.votedThisEpoch`) and the record written back (`toStored`). What is written is
    * the flat rule's state change (the flat PPUP, `ShelleyUtxo`): the update's proposals put over
    * this epoch's and the prediction the flat rule's vote on them gives over the current parameters
    * (`UpdateChecks.voted`), whatever the update changed. The flat rule's prediction is returned.
    */
  private def timelyWrittenAsFlat[E <: EraTag](
      what: String,
      base: StoredShelleyGovState,
      update: SortedMap[KeyHash[Genesis], ParamUpdate]
  )(using r: ShelleyGovStateRecord[E], sbe: ShelleyBasedEra[E]): Option[ProtocolParams] =
    given EraPParams[E] = r.pparamsOf
    val read = right(s"$what read")(ShelleyGovStateRecord.fromStored[E](base))
    val pup = KeptProposedPPUpdates[E](
      update.transform((_, u) =>
        right(s"$what update")(KeptPParamsUpdate.fromRecord[E](u, current))
      )
    )
    val voted = ShelleyPpup.votedThisEpoch[E](read, pup, read.sgsCurPParams, quorum)
    val proposals = base.curProposals ++ update
    val flatVote = flatVoted[E](proposals)
    assertEquals(
      ShelleyGovStateRecord.toStored[E](voted, base, quorum),
      base.copy(
        curProposals = proposals,
        futurePParams = StoredFuturePParams.PotentialPParamsUpdate(flatVote)
      ),
      s"$what: written back as the flat rule writes it"
    )
    flatVote

  /** Read through the glue and written back as stored; then voted on by an empty timely update, as
    * the flat rule votes: the era's prediction written over the current parameters is the flat
    * rule's.
    */
  private def judged[E <: EraTag](what: String, proposals: Vector[ParamUpdate])(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Option[ProtocolParams] =
    val g = record(proposals)
    val era = right(s"$what read")(ShelleyGovStateRecord.fromStored[E](g))
    assertEquals(ShelleyGovStateRecord.toStored[E](era, g, quorum), g, s"$what: written back")
    timelyWrittenAsFlat[E](s"$what, voted", g, Sorted.empty)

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

  /** A vote of this epoch's proposals `proposals` as the era's block run casts it: the record read
    * with no proposal and a timely update proposing them ([[timelyWrittenAsFlat]]).
    */
  private def voteWrittenAsFlat[E <: EraTag](what: String, proposals: Vector[ParamUpdate])(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Option[ProtocolParams] =
    timelyWrittenAsFlat[E](what, record(Vector.empty), proposed(proposals))

  /** A key that is not one of the era's update keys (15), whose value the flat rule applies to a
    * field of its record the era does not read, and a value outside the type of the era's parameter
    * (a maximum header size past a `Word16`, which an earlier build's decoder admitted): each read,
    * kept apart, counted with its value, and voted as the flat rule votes it, the record written
    * back as the flat rule writes it.
    */
  private def outsideCase[E <: EraTag](era: String)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    test(
      s"$era: fields outside the era's parameters are read, counted and voted as the flat rule"
    ) {
      val inert = ParamUpdate(Map(0 -> hex("01"), 15 -> hex("1863")))
      val wide = ParamUpdate(Map(4 -> hex("1a00011170")))
      val read = right("read")(ShelleyGovStateRecord.fromStored[E](record(Vector(inert, wide))))
      assertEquals(
        read.sgsCurProposals.updates.values.map(_.outside.keySet).toSet,
        Set(Set(15), Set(4))
      )
      // the quorum adopts the fee and the inert field both, as the flat rule does
      val adopted = voteWrittenAsFlat[E]("inert at the quorum", Vector.fill(3)(inert))
      assertEquals(adopted.map(p => (p.minFeeA, p.minUTxOValue)), Some((BigInt(1), BigInt(99))))
      // a different value under the key splits the vote
      assertEquals(
        voteWrittenAsFlat[E](
          "inert split",
          Vector.fill(2)(inert) :+ ParamUpdate(Map(0 -> hex("01"), 15 -> hex("1864")))
        ),
        None
      )
      // the wide header size below the quorum stops nothing; at the quorum the flat rule's size
      // check refuses it (16,384 + 70,000 is not below 65,536), as here
      assertEquals(
        voteWrittenAsFlat[E](
          "wide below the quorum",
          wide +: Vector.fill(3)(ParamUpdate(Map(0 -> hex("01"))))
        ).map(_.minFeeA),
        Some(BigInt(1))
      )
      assertEquals(voteWrittenAsFlat[E]("wide at the quorum", Vector.fill(3)(wide)), None)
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

  /** Every update PPUP records, timely or late, written back as the flat rule writes it: a timely
    * update votes however little it changes this epoch's proposals
    * (`Shelley/Rules/Ppup.hs:180-192`, cardano-ledger f649f975), and its prediction is written over
    * the current parameters, as the flat rule's vote is made on them; a late update leaves the
    * prediction as it is (`Shelley/Rules/Ppup.hs:193-200`, cardano-ledger f649f975).
    */
  private def everyUpdateCase[E <: EraTag](era: String)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    // a quorum proposes the fee and a key outside the era's update keys (15), and one delegate the
    // fee alone; the record holds no prediction of them, as one written before the vote would
    val outside = ParamUpdate(Map(0 -> hex("01"), 15 -> hex("1863")))
    val fee = ParamUpdate(Map(0 -> hex("01")))
    val quorate = record(Vector.fill(3)(outside) :+ fee)
      .copy(futurePParams = StoredFuturePParams.PotentialPParamsUpdate(None))
    // the fourth delegate's proposal, proposed again
    val again = Sorted.map(Vector(delegate(4) -> fee))

    test(s"$era: a timely update that changes no proposal votes, a winner outside the era's too") {
      val adopted = Some(current.copy(minFeeA = 1, minUTxOValue = 99))
      assertEquals(timelyWrittenAsFlat[E]("again, outside", quorate, again), adopted)
      assertEquals(timelyWrittenAsFlat[E]("empty, outside", quorate, Sorted.empty), adopted)
    }

    test(
      s"$era: a timely vote is written over the current parameters, not the earlier prediction"
    ) {
      // the earlier prediction differs from the current parameters in a field the era does not read
      val stale = current.copy(minFeeA = 1, minUTxOValue = 1234)
      val held = record(Vector.fill(3)(fee))
        .copy(futurePParams = StoredFuturePParams.PotentialPParamsUpdate(Some(stale)))
      val adopted = Some(current.copy(minFeeA = 1))
      assertEquals(
        timelyWrittenAsFlat[E]("again, stale", held, Sorted.map(Vector(delegate(1) -> fee))),
        adopted
      )
      assertEquals(timelyWrittenAsFlat[E]("empty, stale", held, Sorted.empty), adopted)
    }

    test(
      s"$era: a late update puts its proposals over the next epoch's, the prediction as it was"
    ) {
      val stale = current.copy(minFeeA = 7, minUTxOValue = 1234)
      Vector(
        StoredFuturePParams.NoPParamsUpdate,
        StoredFuturePParams.PotentialPParamsUpdate(None),
        StoredFuturePParams.PotentialPParamsUpdate(Some(stale)),
        StoredFuturePParams.DefinitePParamsUpdate(stale)
      ).foreach { future =>
        val base = quorate.copy(futureProposals = proposed(Vector(outside)), futurePParams = future)
        val read = right(s"$future read")(ShelleyGovStateRecord.fromStored[E](base))
        val pup = KeptProposedPPUpdates[E](
          Sorted.map(
            Vector(
              delegate(1) -> right("late")(
                KeptPParamsUpdate.fromStored[E](fee)(using r.pparamsOf, r.eraOf)
              )
            )
          )
        )
        assertEquals(
          ShelleyGovStateRecord
            .toStored[E](ShelleyPpup.proposedForNextEpoch[E](read, pup), base, quorum),
          base.copy(futureProposals =
            base.futureProposals ++ Sorted.map(Vector(delegate(1) -> fee))
          ),
          s"$future"
        )
      }
    }

  cases[Alonzo]("Alonzo")
  cases[Babbage]("Babbage")
  everyUpdateCase[Alonzo]("Alonzo")
  everyUpdateCase[Babbage]("Babbage")
  fallbackCases[Alonzo]("Alonzo")
  fallbackCases[Babbage]("Babbage")
  outsideCase[Alonzo]("Alonzo")
  outsideCase[Babbage]("Babbage")
