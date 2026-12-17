// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import scalus.cardano.ledger.Language as ScalusLanguage
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Support classification for the opt-in Scalus VM module (`plutus-scalus`, ADR 0027 amendment of
  * 2026-12-14).
  *
  * This module isolates every `org.scalus` dependency downstream of `plutus`, keeping `uplc`,
  * `plutus` and `ledger` free of Scalus on both compile and test class paths. Phase 1a establishes
  * the module boundary and release-aware language mapping; the full evaluator, native crypto check,
  * cache weight estimator and three-way conformance suites arrive in Phase 2.
  */
object ScalusSupport:

  /** Whether a shipping Scalus artifact is eligible to evaluate a given Plutus release in
    * production or only in evaluation suites.
    */
  enum Eligibility:
    case EvaluationOnly
    case Unsupported

  /** Maps Scarab's [[PlutusLanguage]] to the Scalus [[ScalusLanguage]] the evaluator uses; PlutusV4
    * evaluates as PlutusV3, as the reference ledger evaluates it (ADR 0027, amendment of
    * 2026-11-15).
    */
  def language(lang: PlutusLanguage): ScalusLanguage = lang match
    case PlutusLanguage.V1 => ScalusLanguage.PlutusV1
    case PlutusLanguage.V2 => ScalusLanguage.PlutusV2
    case PlutusLanguage.V3 => ScalusLanguage.PlutusV3
    case PlutusLanguage.V4 => ScalusLanguage.PlutusV3

  /** Production eligibility for the currently pinned Maven Central Scalus 1.5.0 release across
    * Scarab's [[PlutusRelease]] values (ADR 0027, amendment of 2026-12-14). Scalus 1.5.0 lacks
    * plutus 1.73 semantics and carries known PV 11 divergences, so it is not eligible for
    * production node evaluation; eligibility is re-evaluated per shipping Maven Central release.
    */
  def release1_5_0Eligibility(release: PlutusRelease): Eligibility = release match
    case PlutusRelease.Plutus1_71 => Eligibility.EvaluationOnly
    case PlutusRelease.Plutus1_72 => Eligibility.EvaluationOnly
    case PlutusRelease.Plutus1_73 => Eligibility.Unsupported
