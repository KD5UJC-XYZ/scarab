// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.ConfigProblem
import xyz.kd5ujc.scarab.ledger.json.NativeJson
import xyz.kd5ujc.scarab.ledger.rules.GenesisStartError
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** With faults in two start files, the one refused is the one the reference refuses (#1832): it
  * reads Byron, Shelley, Alonzo, Conway, Dijkstra and then the checkpoints, each file's hash
  * checked and its value decoded before the next is opened (`mkSomeConsensusProtocolCardano`,
  * cardano-node 644be620 `cardano-node/src/Cardano/Node/Protocol/Cardano.hs:112-152`).
  */
class StartFilesOrderSuite extends FunSuite:
  private val dir = Path.of("fixtures/leios/testnet-w49/config")
  private val config =
    val read = NodeSetup
      .readConfig(ReferenceBuild.Leios)(dir.resolve("config.json"))
      .fold(e => fail(e.message), identity)
    read.copy(files = read.files.copy(checkpoints = Some("checkpoints.json")))

  /** The files in the reference's order, each with a field its reader requires. */
  private enum StartedFrom(val name: String, val required: String):
    case Byron extends StartedFrom("byron-genesis.json", "blockVersionData")
    case Shelley extends StartedFrom("shelley-genesis.json", "activeSlotsCoeff")
    case Alonzo extends StartedFrom("alonzo-genesis.json", "maxValueSize")
    case Conway extends StartedFrom("conway-genesis.json", "dRepDeposit")
    case Dijkstra extends StartedFrom("dijkstra-genesis.json", "maxRefScriptSizePerTx")
    case Checkpoints extends StartedFrom("checkpoints.json", "checkpoints")

  /** The files of a start and the hashes listed for them. */
  private final case class Start(
      files: Map[StartedFrom, String],
      hashes: Map[StartedFrom, Bytes]
  ):
    /** `file` with its text changed and the hash of the new text listed: none for the Byron
      * genesis, whose hash is not of its text.
      */
    def edited(file: StartedFrom)(change: String => String): Start =
      val text = change(files(file))
      val hash = Blake2b.hash256.hash(Bytes.fromArray(text.getBytes(UTF_8)))
      Start(
        files.updated(file, text),
        if file == StartedFrom.Byron then hashes - file else hashes.updated(file, hash)
      )

    def result: Either[ConfigProblem, NodeSetup] =
      val listed = GenesisHashes(
        hashes.get(StartedFrom.Byron),
        hashes.get(StartedFrom.Shelley),
        hashes.get(StartedFrom.Alonzo),
        hashes.get(StartedFrom.Conway),
        hashes.get(StartedFrom.Dijkstra),
        hashes.get(StartedFrom.Checkpoints)
      )
      NodeSetup
        .assemble(ReferenceBuild.Leios)(
          config.copy(hashes = listed),
          name =>
            files.collectFirst { case (file, text) if file.name == name => text.getBytes(UTF_8) }
        )
        .left
        .map(_.problem)

  private val sound: Start =
    val texts = StartedFrom.values.map {
      case StartedFrom.Checkpoints => StartedFrom.Checkpoints -> """{"checkpoints": []}"""
      case file                    => file -> Files.readString(dir.resolve(file.name))
    }.toMap
    StartedFrom.values.foldLeft(Start(texts, Map.empty))((start, file) =>
      start.edited(file)(identity)
    )

  private enum Fault:
    case Missing, WrongHash, NotJson, Refused, Trailing

    def in(file: StartedFrom)(start: Start): Start = this match
      case Missing => start.copy(files = start.files - file)
      case WrongHash =>
        start.copy(hashes = start.hashes.updated(file, Bytes.fromArray(new Array[Byte](32))))
      case NotJson => start.edited(file)(_ => "{")
      case Refused =>
        start.edited(file)(_.replace(s"\"${file.required}\"", s"\"x${file.required}\""))
      case Trailing => start.edited(file)(_ + " x")

  /** The faults that refuse a file: the canonical JSON of the Byron genesis is read up to its end
    * and what follows it is not looked at (`CanonicalJson`).
    */
  private def faults(file: StartedFrom): List[Fault] =
    Fault.values.toList.filterNot(_ == Fault.Trailing && file == StartedFrom.Byron)

  private def refusal(start: Start, what: String = ""): ConfigProblem =
    start.result.fold(identity, _ => fail(s"$what: the start was not refused"))

  private lazy val single: Map[(StartedFrom, Fault), ConfigProblem] =
    (for
      file <- StartedFrom.values
      fault <- faults(file)
    yield (file, fault) -> refusal(fault.in(file)(sound), s"$file $fault")).toMap

  test("the start without a fault is accepted, and each single fault has its own refusal") {
    assert(sound.result.isRight, s"${sound.result.left.toOption}")
    assertEquals(single.values.toSet.size, single.size, s"$single")
  }

  StartedFrom.values.toList.combinations(2).foreach {
    case List(first, second) =>
      test(s"a fault in $first and one in $second: the refusal is $first's") {
        for
          a <- faults(first)
          b <- faults(second)
        do
          assertEquals(
            refusal(a.in(first)(b.in(second)(sound))),
            single((first, a)),
            s"$first $a, $second $b"
          )
      }
    case _ => ()
  }

  // an injection's entry the file's instance refuses, `member` put first in the file
  private def member(file: StartedFrom, text: String)(start: Start): Start =
    start.edited(file)(_.replaceFirst("\\{", s"{$text,"))

  test("a refused injection entry is its own file's fault, before a later file's") {
    val shelley = member(StartedFrom.Shelley, """"extraConfig": {"stakePools": false}""")
    val conway = member(StartedFrom.Conway, """"delegs": {"x": 5}""")
    Fault.values.foreach { fault =>
      assertEquals(refusal(shelley(fault.in(StartedFrom.Alonzo)(sound))), refusal(shelley(sound)))
      assertEquals(refusal(conway(fault.in(StartedFrom.Dijkstra)(sound))), refusal(conway(sound)))
      // and after an earlier file's
      assertEquals(
        refusal(conway(fault.in(StartedFrom.Alonzo)(sound))),
        single((StartedFrom.Alonzo, fault))
      )
    }
  }

  test("a DRep anchor's data hash that is not 32 bytes is refused with the Conway genesis") {
    def anchored(hash: String) = member(
      StartedFrom.Conway,
      s""""initialDReps": {"keyHash-${"22" * 28}": {"expiry": 7, "deposit": 9, "anchor": {"url": "https://drep.example", "dataHash": "$hash"}}}"""
    )(sound)
    val refused = refusal(anchored("00"))
    assert(
      refused match
        case ConfigProblem.GenesisStart(GenesisStartError.Vocab(_)) => true
        case _                                                      => false,
      s"$refused"
    )
    faults(StartedFrom.Checkpoints).foreach { fault =>
      def reached(hash: String) = refusal(fault.in(StartedFrom.Checkpoints)(anchored(hash)))
      assertEquals(reached("00"), refused)
      // a hash of 32 bytes is read, so the later file's fault is reached
      assertEquals(reached("33" * 32), single((StartedFrom.Checkpoints, fault)))
    }
  }

  test("a value the reference reads and this node refuses is refused after every file is read") {
    // `slotLength` of half a millisecond, a `NominalDiffTimeMicro`; a KES period of zero slots and a
    // Byron k of zero, both a Word64
    val slot = sound.edited(StartedFrom.Shelley)(
      _.replaceFirst("\"slotLength\": *[0-9.]+", "\"slotLength\": 0.0005")
    )
    val kes = sound.edited(StartedFrom.Shelley)(
      _.replaceFirst("\"slotsPerKESPeriod\": *[0-9]+", "\"slotsPerKESPeriod\": 0")
    )
    val k = sound.edited(StartedFrom.Byron)(_.replaceFirst("\"k\": *[0-9]+", "\"k\": 0"))
    assert(
      refusal(slot) match
        case ConfigProblem.FractionalSlotMilliseconds(_) => true
        case _                                           => false,
      s"${refusal(slot)}"
    )
    assertEquals(refusal(kes), ConfigProblem.SlotsPerKesPeriodZero)
    assertEquals(refusal(k), ConfigProblem.SecurityParamZero)
    for
      file <- StartedFrom.values
      fault <- faults(file)
    do
      if file.ordinal > StartedFrom.Shelley.ordinal then
        Vector(slot, kes).foreach(start =>
          assertEquals(refusal(fault.in(file)(start)), single((file, fault)))
        )
      if file != StartedFrom.Byron then
        assertEquals(refusal(fault.in(file)(k)), single((file, fault)))
    // the check for input after the value, in the same file
    assertEquals(
      refusal(Fault.Trailing.in(StartedFrom.Shelley)(slot)),
      ConfigProblem.AesonSyntax("shelley-genesis.json", NativeJson.DecodeError.TrailingGarbage)
    )
  }
