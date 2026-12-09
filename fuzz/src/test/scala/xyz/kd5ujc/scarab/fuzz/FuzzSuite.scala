// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.fuzz

import munit.FunSuite
import scala.concurrent.duration.*

/** The fuzz run: for each decoder entry point, mutations of its seeds (fixtures and CDDL samples)
  * under the properties of `Probe`. Cases, first seed and seed count come from the `fuzz` command.
  */
class FuzzSuite extends FunSuite:
  override val munitTimeout: Duration = 2.hours

  test("target names are unique") {
    val names = Targets.all.map(_.name)
    assertEquals(names.distinct, names)
  }

  for target <- Targets.all do
    test(s"fuzz ${target.name}") {
      val before = Option(Targets.accepted.get(target.name)).fold(0L)(_.sum())
      Runner.run(target.name, Mutate.generator(target.corpus().toIndexedSeq), target.share)(
        target.check
      )
      val accepted = Option(Targets.accepted.get(target.name)).fold(0L)(_.sum()) - before
      val cases = math.max(1, FuzzConfig.cases / target.share) * FuzzConfig.seeds
      println(s"  ${target.name}: $cases cases, $accepted decoded")
    }

  test("differential target names are unique and are not decoder target names") {
    val names = SodiumTargets.all.map(_.target.name)
    assertEquals(names.distinct, names)
    assertEquals(names.filter(Targets.all.map(_.name).contains(_)), Vector.empty[String])
  }

  test("regression: early-era witness and aux checks run on inputs with 9fff in byte strings") {
    import scala.collection.immutable.{SortedMap, SortedSet}
    import xyz.kd5ujc.scarab.codec.Bytes
    import xyz.kd5ujc.scarab.ledger.{Metadatum, Unsigned}
    import xyz.kd5ujc.scarab.ledger.era.{
      EraTxAuxData,
      EraTxWits,
      ProtVer,
      TxAuxData,
      TxWits,
      UnavailableScript,
      WitVKey
    }
    import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyTxAuxData, ShelleyTxWits}
    import xyz.kd5ujc.scarab.ledger.state.Shelley
    import xyz.kd5ujc.scarab.plutus.ScriptDecoder
    import xyz.kd5ujc.scarab.protocol.Era

    def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
    def target(name: String): Target =
      Targets.all.find(_.name == name).getOrElse(fail(s"missing target $name"))

    val auxWith9fff = hex("a100429fff")
    assert(xyz.kd5ujc.scarab.ledger.DetachedRecords.mayHold(auxWith9fff))
    target("shelley-tx-aux").check(new Input(auxWith9fff.toArray))
    target("allegra-tx-aux").check(new Input(auxWith9fff.toArray))
    target("mary-tx-aux").check(new Input(auxWith9fff.toArray))

    val wrongAuxOf: EraTxAuxData[Shelley] = new EraTxAuxData[Shelley]:
      override def metadata(
          @scala.annotation.unused aux: TxAuxData[Shelley]
      ): SortedMap[Unsigned[Unsigned.Width.W64], Metadatum] =
        SortedMap.empty(using Ordering.by(_.value))
      override def originalBytes(aux: TxAuxData[Shelley]): Bytes =
        EraTxAuxData.shelley.originalBytes(aux)
      override def validateTxAuxData(
          @scala.annotation.unused decoder: ScriptDecoder[cats.Id],
          @scala.annotation.unused stAnnTxCache: Unit,
          @scala.annotation.unused pv: ProtVer,
          @scala.annotation.unused aux: TxAuxData[Shelley]
      ): Either[UnavailableScript, Boolean] = Right(true)
    val decodedAux = ShelleyTxAuxData.decode(auxWith9fff).fold(e => fail(e.toString), identity)
    val auxErr = intercept[Violation] {
      Targets.EarlyEras.verifyAux[Shelley](
        "shelley-tx-aux",
        Era.Shelley,
        auxWith9fff,
        decodedAux,
        _ => Vector.empty
      )(using wrongAuxOf)
    }
    assert(auxErr.getMessage.contains("metadata mismatch"), auxErr.getMessage)

    val witsWith9fff = hex("a100818258209fff" + "00" * 30 + "5840" + "11" * 64)
    assert(xyz.kd5ujc.scarab.ledger.DetachedRecords.mayHold(witsWith9fff))
    target("shelley-tx-witnesses").check(new Input(witsWith9fff.toArray))

    val wrongWitsOf: EraTxWits[Shelley] = new EraTxWits[Shelley]:
      override def scriptsOf = EraTxWits.shelley.scriptsOf
      override def addrTxWits(@scala.annotation.unused wits: TxWits[Shelley]): SortedSet[WitVKey] =
        SortedSet.empty
      override def bootAddrTxWits(wits: TxWits[Shelley]) = EraTxWits.shelley.bootAddrTxWits(wits)
      override def scriptTxWits(wits: TxWits[Shelley]) = EraTxWits.shelley.scriptTxWits(wits)
      override def scriptTxWitsArrival(wits: TxWits[Shelley]) =
        EraTxWits.shelley.scriptTxWitsArrival(wits)
    val decodedWits = ShelleyTxWits.decode(witsWith9fff).fold(e => fail(e.toString), identity)
    val witsErr = intercept[Violation] {
      Targets.EarlyEras.verifyWits[Shelley](
        "shelley-tx-witnesses",
        Era.Shelley,
        witsWith9fff,
        decodedWits
      )(using wrongWitsOf)
    }
    assert(witsErr.getMessage.contains("vkey witnesses mismatch"), witsErr.getMessage)
  }

  // The differential targets against the libsodium the reference links (`SodiumTargets`): skipped
  // when `Sodium.Variable` names no library, failed when it names one that cannot be used, and failed
  // when the run (`SodiumTargets.run`) did not count each kind the target requires.
  for differential <- SodiumTargets.all do
    test(s"fuzz ${differential.target.name}") {
      Sodium.oracle match
        case Left(Sodium.Unavailable.NotConfigured) =>
          println(s"  ${differential.target.name}: skipped: ${Sodium.notConfigured}")
          assume(false, Sodium.notConfigured)
        case Left(why) =>
          fail(s"the libsodium oracle named by ${Sodium.Variable} cannot be used: $why")
        case Right(_) =>
          assertEquals(SodiumTargets.run(differential), Vector.empty, "kinds the run never counted")
    }
