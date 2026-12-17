// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import scalus.cardano.ledger.Language
import scalus.uplc.BuiltinSemanticsVariant
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Release and artifact eligibility metadata for the isolated `plutus-scalus` module (ADR 0027,
  * amendment of 2026-12-14).
  *
  * Every shipping Scalus artifact earns eligibility on its own merits for each `(PlutusRelease,
  * protocolMajor)` pair: a snapshot pass never qualifies an older Maven Central release binary.
  */
object ScalusSupport:
  /** Production eligibility status of a Scalus artifact for a given Scarab [[PlutusRelease]]. */
  enum Eligibility(val label: String):
    case ProductionEligible extends Eligibility("production-eligible")
    case EvaluationOnly extends Eligibility("evaluation-only")
    case Unsupported extends Eligibility("unsupported")

  /** Whether the resolved Scalus artifact defines `BuiltinSemanticsVariant` F and G (plutus
    * 1.73.0.0 / PV 12 support, present in 1.5.0+ snapshots and absent in Maven Central 1.5.0).
    */
  val supportsPlutus1_73: Boolean = BuiltinSemanticsVariant.values.length >= 7

  /** Maps Scarab's [[PlutusLanguage]] onto Scalus's `Language` (evaluating PlutusV4 as PlutusV3,
    * mirroring `PlutusLanguage.evaluatedAs`).
    */
  def languageOf(language: PlutusLanguage): Language =
    language.evaluatedAs match
      case PlutusLanguage.V1 => Language.PlutusV1
      case PlutusLanguage.V2 => Language.PlutusV2
      case PlutusLanguage.V3 => Language.PlutusV3
      case PlutusLanguage.V4 => Language.PlutusV3

  /** Eligibility of the currently resolved Scalus artifact for `release`.
    *
    * Maven Central 1.5.0 lacks 1.73/PV 12 variants (F/G) and has known PV 11/12 divergences, so it
    * is `EvaluationOnly` for 1.71/1.72 and `Unsupported` for 1.73. Snapshot artifacts with F/G
    * support remain `EvaluationOnly` until a shipping release (e.g. 1.6.0) completes Level 4 gates.
    */
  def eligibilityFor(release: PlutusRelease): Eligibility =
    release match
      case PlutusRelease.Plutus1_71 | PlutusRelease.Plutus1_72 => Eligibility.EvaluationOnly
      case PlutusRelease.Plutus1_73 =>
        if supportsPlutus1_73 then Eligibility.EvaluationOnly else Eligibility.Unsupported

  /** Whether the currently resolved Scalus artifact can attempt evaluation for `(release,
    * protocolMajor)`.
    */
  def canEvaluate(release: PlutusRelease, protocolMajor: Int): Boolean =
    if protocolMajor >= 12 && !supportsPlutus1_73 then false
    else
      release match
        case PlutusRelease.Plutus1_73 => supportsPlutus1_73
        case _                        => true
