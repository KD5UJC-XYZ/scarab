// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}

class ConfigErrorCaseSuite extends FunSuite:
  private def problem(args: String*): ConfigProblem =
    Main.parse(args.toList) match
      case Left(ConfigError(ConfigProblem.WithUsage(cause, _))) => cause
      case Left(ConfigError(cause))                             => cause
      case Right(_)                                             => fail("unexpected valid command")

  test("unknown, duplicate and incomplete flags retain the offending flag") {
    assertEquals(problem("follow", "--unknown", "x"), ConfigProblem.UnknownFlag("--unknown"))
    assertEquals(
      problem("follow", "--seconds", "1", "--seconds", "2"),
      ConfigProblem.DuplicateFlag("--seconds")
    )
    assertEquals(problem("follow", "--config"), ConfigProblem.MissingFlagValue("--config"))
  }

  test("an invalid flag value retains its flag and original input") {
    assertEquals(
      problem("follow", "--config", "config.json", "--peer", "127.0.0.1:3001", "--seconds", "bad"),
      ConfigProblem.FlagValue("seconds", "bad")
    )
  }

  // #1577: every session validates headers first, as the reference has no block-only mode, so
  // the flag that chose between the two is gone, `on` with `off`
  test("--header-first is an unknown flag of follow and run under every reference build") {
    val follow = List("follow", "--config", "config.json", "--peer", "127.0.0.1:3001")
    for
      build <- ReferenceBuild.values.toList
      value <- List("on", "off")
      command <- List(follow, List("run"))
    do
      val chosen = command ++ List("--reference-build", build.name)
      assertEquals(
        problem((chosen ++ List("--header-first", value))*),
        ConfigProblem.UnknownFlag("--header-first"),
        s"${command.head} ${build.name}: --header-first $value"
      )
    // a final flag follow does not know is unknown, not a flag missing its value: alone, and in
    // the attached form, which follow does not split
    List("--header-first", "--header-first=off").foreach(flag =>
      assertEquals(problem((follow :+ flag)*), ConfigProblem.UnknownFlag(flag), flag)
    )
    assertEquals(
      problem((follow :+ "--read-ahead")*),
      ConfigProblem.MissingFlagValue("--read-ahead")
    )
    // run takes a value attached to its flag, as the reference's parser does
    List("on", "off").foreach(value =>
      assertEquals(
        problem("run", s"--header-first=$value"),
        ConfigProblem.UnknownFlag(s"--header-first=$value")
      )
    )
  }

  test("a configuration that is valid JSON but has the wrong shape is distinguished") {
    assertEquals(
      NodeConfig.parse(ReferenceBuild.Default)("[]").left.map(_.problem),
      Left(ConfigProblem.ExpectedObject("configuration", io.circe.Json.arr()))
    )
  }
