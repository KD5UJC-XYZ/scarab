// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import java.nio.file.Path
import xyz.kd5ujc.scarab.uplc.bls.{BlsCorpus, BlsReplay}

/** Writes the requests of the BLS12-381 oracle by hand:
  * `sbt "tools/runMain xyz.kd5ujc.scarab.uplc.BlsOracleCorpusMain [directory] [seed] [random cases]"`.
  */
object BlsOracleCorpusMain:
  def main(args: Array[String]): Unit =
    BlsCorpus.write(
      args.headOption.fold(BlsReplay.Directory)(Path.of(_)),
      args.lift(1).fold(BlsCorpus.Seed)(_.toLong),
      args.lift(2).fold(BlsCorpus.RandomCases)(_.toInt)
    )
