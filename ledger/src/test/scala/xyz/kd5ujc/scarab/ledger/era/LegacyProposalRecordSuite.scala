// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{ParamUpdate, ProtocolParams, UpdateChecks}
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyPpup
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  EraTag,
  FuturePParams as StoredFuturePParams,
  Genesis,
  KeyHash,
  Mary,
  Shelley,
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
      15 -> "1a000f4240",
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

  private def fallbackCases[E <: EraTag](era: String, least: Int, own: Map[Int, String])(using
      r: ShelleyGovStateRecord[E]
  ): Unit =
    test(s"$era: the flat rule's application of each key lands on the era decoder's field") {
      val keys =
        canonical.keys.toVector.sorted.filter(KeptPParamsUpdate.parameterOf[E](_).isDefined)
      assert(keys.sizeIs >= least, keys.toString)
      keys.foreach { key =>
        val bytes = hex(own.getOrElse(key, canonical(key)))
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
  private def everyUpdateCase[E <: EraTag](era: String, outsideKey: Int)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    // a quorum proposes the fee and a key outside the era's update keys (`outsideKey`: 15 from
    // Alonzo, 17 before), and one delegate the fee alone; the record holds no prediction of them,
    // as one written before the vote would
    val outside = ParamUpdate(Map(0 -> hex("01"), outsideKey -> hex("1863")))
    val fee = ParamUpdate(Map(0 -> hex("01")))
    val quorate = record(Vector.fill(3)(outside) :+ fee)
      .copy(futurePParams = StoredFuturePParams.PotentialPParamsUpdate(None))
    // the fourth delegate's proposal, proposed again
    val again = Sorted.map(Vector(delegate(4) -> fee))

    test(s"$era: a timely update that changes no proposal votes, a winner outside the era's too") {
      val adopted = flatVoted[E](quorate.curProposals)
      assertEquals(
        adopted,
        Some(
          if outsideKey == 15 then current.copy(minFeeA = 1, minUTxOValue = 99)
          else current.copy(minFeeA = 1, coinsPerUTxOWord = 99)
        )
      )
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
  everyUpdateCase[Alonzo]("Alonzo", 15)
  everyUpdateCase[Babbage]("Babbage", 15)
  fallbackCases[Alonzo]("Alonzo", 20, Map.empty)
  fallbackCases[Babbage]("Babbage", 20, Map.empty)
  outsideCase[Alonzo]("Alonzo")
  outsideCase[Babbage]("Babbage")

  // ---- Shelley, Allegra and Mary: one parameter record (`ShelleyPParams`), keys 0 to 16 their
  // own, key 17 and later outside the era (#85,
  // https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7319509289)

  /** A field kept unread (key 17 holding text), and a field in a stored form the era's decoder
    * refuses that the flat rule applies (key 14, the protocol version, as an indefinite list): read
    * as the flat rule reads them, written back as stored and voted as the flat rule votes.
    */
  private def preAlonzoCases[E <: EraTag](era: String)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    def run(what: String, proposals: Vector[ParamUpdate]): Option[ProtocolParams] =
      judged[E](s"$era $what", proposals)
    // a major past the era's (`decodeProtVer`, `BaseTypes.hs:253-262`, cardano-ledger f649f975),
    // which the flat rule applies
    val pastVersion = ParamUpdate(Map(14 -> hex("820700")))

    test(s"$era: a field kept unread is read, kept apart and never adopted, as the flat rule") {
      val read = right("read")(KeptPParamsUpdate.fromRecord[E](unread, current))
      assertEquals(read.outside, SortedMap(17 -> ParamUpdate.Typed.Unread(hex("6161"))))
      assertEquals(read.stored, unread)
      assertEquals(run("unread at the quorum", Vector.fill(3)(unread)), None)
      assert(
        run(
          "unread beside its readable part",
          Vector.fill(2)(unread) ++ Vector.fill(3)(ParamUpdate(Map(0 -> hex("01"))))
        ).exists(_.minFeeA == 1)
      )
    }

    /** Each of keys 0 to 16 in its canonical form and in others an earlier build may have stored:
      * wider integer encodings, values past the parameter's type, indefinite lists, untagged and
      * wide ratios, text and negative numbers. Each proposal reads, writes back as stored, and its
      * vote at the quorum is the flat rule's, whether the era's decoder reads the form or not.
      */
    test(s"$era: every stored form of each key reads, writes back and votes as the flat rule") {
      val ratio = Vector("d81e82010a", "820110", "d81e9f010aff", "d81e821a000000011a0000000a")
      val forms: Map[Int, Vector[String]] = Map(
        0 -> Vector("182c", "1a0000002c", "1b000000000000002c", "1b0000000100000000"),
        1 -> Vector("1a00025ef5", "1b0000000000025ef5"),
        2 -> Vector("1a00010000", "1b0000000100000000"),
        3 -> Vector("194000", "1a00004000", "1b0000000100000000"),
        4 -> Vector("19044c", "1a0000044c", "1a00010000", "1a00011170"),
        5 -> Vector("1a001e8480", "1b00000000001e8480"),
        6 -> Vector("1a1dcd6500", "1b000000001dcd6500"),
        7 -> Vector("12", "1a00000012", "1b0000000100000000"),
        8 -> Vector("1901f4", "1a000001f4", "1a00010000"),
        9 -> ratio,
        10 -> (ratio :+ "d81e820302"),
        11 -> (ratio :+ "d81e820302"),
        12 -> (ratio :+ "d81e820302"),
        13 -> Vector("8100", "82015820" + "00" * 32),
        14 -> Vector("820300", "9f0300ff", "82031a00000001", "82030100"),
        15 -> Vector("1a000f4240", "1b00000000000f4240", "1b0000000100000000"),
        16 -> Vector("1a1443fd00", "1b000000001443fd00")
      )
      val all = (0 to 16).toVector.flatMap(k =>
        (forms.getOrElse(k, Vector.empty) ++ Vector("6161", "20")).distinct.map(f => k -> f)
      )
      val refused = all.count((k, f) =>
        KeptPParamsUpdate
          .fromStored[E](ParamUpdate(Map(k -> hex(f))))(using r.pparamsOf, r.eraOf)
          .isLeft
      )
      assert(refused > 0, s"$era: no form the era's decoder refuses")
      all.foreach { (k, f) =>
        val u = ParamUpdate(Map(k -> hex(f)))
        val read = right(s"$era key $k $f")(KeptPParamsUpdate.fromRecord[E](u, current))
        assertEquals(read.stored, u, s"key $k $f")
        run(s"key $k form $f at the quorum", Vector.fill(3)(u))
      }
    }

    test(
      s"$era: a version past the era's, which the era's decoder refuses, is read as the flat rule"
    ) {
      assert(KeptPParamsUpdate.fromStored[E](pastVersion)(using r.pparamsOf, r.eraOf).isLeft)
      val read = right("read")(KeptPParamsUpdate.fromRecord[E](pastVersion, current))
      assertEquals(read.outside, SortedMap.empty[Int, ParamUpdate.Typed])
      assertEquals(read.stored, pastVersion)
      val voted = run("past at the quorum", Vector.fill(3)(pastVersion))
      assertEquals(voted.map(p => (p.protocolMajor, p.protocolMinor)), Some((BigInt(7), BigInt(0))))
    }

  /** A key outside the era (17, which the flat rule applies to a field the era does not read) and a
    * value outside the type of the era's parameter (Mary's `{4: 65536}`, a maximum header size past
    * a `Word16`): each read, kept apart, counted with its value, and voted as the flat rule votes
    * it, the record written back as the flat rule writes it.
    */
  private def preAlonzoOutsideCase[E <: EraTag](era: String)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    val inert = ParamUpdate(Map(0 -> hex("01"), 17 -> hex("1863")))
    val wide = ParamUpdate(Map(4 -> hex("1a00010000")))

    test(
      s"$era: fields outside the era's parameters are read, counted and voted as the flat rule"
    ) {
      assert(KeptPParamsUpdate.fromStored[E](wide)(using r.pparamsOf, r.eraOf).isLeft)
      val read = right("read")(ShelleyGovStateRecord.fromStored[E](record(Vector(inert, wide))))
      assertEquals(
        read.sgsCurProposals.updates.values.map(_.outside.keySet).toSet,
        Set(Set(17), Set(4))
      )
      assertEquals(
        read.sgsCurProposals.updates.values.flatMap(_.outside.get(4)).toVector,
        ParamUpdate.typed(wide).get(4).toVector
      )
      val adopted = voteWrittenAsFlat[E]("inert at the quorum", Vector.fill(3)(inert))
      assertEquals(
        adopted.map(p => (p.minFeeA, p.coinsPerUTxOWord)),
        Some((BigInt(1), BigInt(99)))
      )
      assertEquals(
        voteWrittenAsFlat[E](
          "inert split",
          Vector.fill(2)(inert) :+ ParamUpdate(Map(0 -> hex("01"), 17 -> hex("1864")))
        ),
        None
      )
      assertEquals(
        voteWrittenAsFlat[E](
          "wide below the quorum",
          wide +: Vector.fill(3)(ParamUpdate(Map(0 -> hex("01"))))
        ).map(_.minFeeA),
        Some(BigInt(1))
      )
      // 16,384 + 65,536 is not below 65,536: the flat rule's size check refuses it, as here
      assertEquals(voteWrittenAsFlat[E]("wide at the quorum", Vector.fill(3)(wide)), None)
    }

    /** Where the flat rule's size check admits the wide winner, the vote is written as the flat
      * rule writes it, a parameter record the era's type cannot hold; reading that record back is
      * refused (`GovStateParams.Future`), as Alonzo's and Babbage's is, the open item of #85
      * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7298091925, which the reference
      * never meets (its decoder refuses the value).
      */
    test(
      s"$era: a wide winner the flat size check admits is written as the flat rule writes it, and its record is then refused (7298091925)"
    ) {
      val roomy = current.copy(maxBlockBodySize = 100000)
      val base = record(Vector.empty).copy(curPParams = roomy, prevPParams = roomy)
      val read = right("read")(ShelleyGovStateRecord.fromStored[E](base))
      val pup = KeptProposedPPUpdates[E](
        proposed(Vector.fill(3)(wide)).transform((_, u) =>
          right("wide")(KeptPParamsUpdate.fromRecord[E](u, roomy))
        )
      )
      given EraPParams[E] = r.pparamsOf
      val voted = ShelleyPpup.votedThisEpoch[E](read, pup, read.sgsCurPParams, quorum)
      val written = ShelleyGovStateRecord.toStored[E](voted, base, quorum)
      val flat = UpdateChecks.voted[E](
        roomy,
        proposed(Vector.fill(3)(wide)).iterator.map((k, u) => k.bytes -> u).toMap,
        quorum
      )
      assertEquals(flat.map(_.maxBlockHeaderSize), Some(BigInt(65536)))
      assertEquals(written.futurePParams, StoredFuturePParams.PotentialPParamsUpdate(flat))
      assert(
        ShelleyGovStateRecord.fromStored[E](written) match
          case Left(ShelleyGovStateReadError.Parameters(GovStateParams.Future, _)) => true
          case _                                                                   => false
      )
    }

    /** The same value held by the current or the previous parameters, as the flat rule holds them
      * once such a prediction is adopted: the record is refused there too (7298091925).
      */
    test(s"$era: a parameter record past the era's types is refused in every place (7298091925)") {
      val wideParams = current.copy(maxBlockBodySize = 100000, maxBlockHeaderSize = 65536)
      val base = record(Vector.empty)
      Vector(
        GovStateParams.Current -> base.copy(curPParams = wideParams),
        GovStateParams.Previous -> base.copy(prevPParams = wideParams),
        GovStateParams.Future -> base.copy(futurePParams =
          StoredFuturePParams.DefinitePParamsUpdate(wideParams)
        )
      ).foreach { (place, g) =>
        assert(
          ShelleyGovStateRecord.fromStored[E](g) match
            case Left(ShelleyGovStateReadError.Parameters(`place`, _)) => true
            case _                                                     => false
          ,
          s"$place"
        )
      }
    }

  /** Each key past the era's (17 to 24, the later eras' parameters, in its canonical form) and a
    * key no era has (99): read, kept apart by its key, written back as stored, and its vote at the
    * quorum the flat rule's.
    */
  private def preAlonzoLaterKeys[E <: EraTag](era: String)(using
      r: ShelleyGovStateRecord[E],
      sbe: ShelleyBasedEra[E]
  ): Unit =
    test(
      s"$era: each later era's key, and a key no era has, is kept apart and voted as the flat rule"
    ) {
      ((17 to 24).map(k => k -> canonical(k)) :+ (99 -> "01")).foreach { (key, value) =>
        val u = ParamUpdate(Map(0 -> hex("01"), key -> hex(value)))
        val read = right(s"key $key")(KeptPParamsUpdate.fromRecord[E](u, current))
        assertEquals(read.outside.keySet, Set(key), s"key $key")
        assertEquals(read.stored, u, s"key $key")
        judged[E](s"$era key $key", Vector.fill(3)(u))
      }
    }

  preAlonzoCases[Shelley]("Shelley")
  preAlonzoCases[Allegra]("Allegra")
  preAlonzoCases[Mary]("Mary")
  everyUpdateCase[Shelley]("Shelley", 17)
  everyUpdateCase[Allegra]("Allegra", 17)
  everyUpdateCase[Mary]("Mary", 17)
  fallbackCases[Shelley]("Shelley", 17, Map(14 -> "820300"))
  fallbackCases[Allegra]("Allegra", 17, Map(14 -> "820300"))
  fallbackCases[Mary]("Mary", 17, Map(14 -> "820300"))
  preAlonzoOutsideCase[Shelley]("Shelley")
  preAlonzoOutsideCase[Allegra]("Allegra")
  preAlonzoOutsideCase[Mary]("Mary")
  preAlonzoLaterKeys[Shelley]("Shelley")
  preAlonzoLaterKeys[Allegra]("Allegra")
  preAlonzoLaterKeys[Mary]("Mary")
