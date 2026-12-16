// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

/** A stand-in for the node's `ReferenceBuild` in the suite of `BuildMatches`, which knows the build
  * by its full name: this module does not depend on `protocol`, whose compiler runs the wart.
  */
enum ReferenceBuild derives CanEqual:
  case Release11_1, Release11_2, Leios

object ReferenceBuild:
  val Default: ReferenceBuild = Release11_1

/** A value that carries a build, as a reference layout does. */
final case class Layout(build: ReferenceBuild, era: Int)
