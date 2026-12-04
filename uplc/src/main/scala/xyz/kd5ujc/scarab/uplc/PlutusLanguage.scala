// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

/** Plutus language versions; `id` is the ledger's `Language` enumeration (its CBOR encoding). */
enum PlutusLanguage(val id: Int):
  case V1 extends PlutusLanguage(0)
  case V2 extends PlutusLanguage(1)
  case V3 extends PlutusLanguage(2)
  case V4 extends PlutusLanguage(3)

  /** The plutus ledger language Scarab deserialises, admits and evaluates a script of this language
    * as: a PlutusV4 script through plutus's PlutusV3 functions, as cardano-ledger 9df9f98c ran it
    * (`PV3.deserialiseScript`, `PV3.evaluateScriptRestricting`, `mkTermToEvaluate P.PlutusV3` and
    * `PV3.mkEvaluationContext`, `libs/cardano-ledger-core/src/Cardano/Ledger/
    * Plutus/Language.hs:582-605` and `CostModels.hs:283-290` at 9df9f98c). The re-cut Leios build's
    * ledger, cardano-ledger fa5547e6, runs it through plutus's own PlutusV4 functions
    * (`PV4.deserialiseScript`, `PV4.evaluateScriptRestricting`, `mkTermToEvaluate P.PlutusV4` and
    * `PV4.mkEvaluationContext`, `Language.hs:591-611` and `CostModels.hs:285-290` at fa5547e6), a
    * difference #1573 records as equal at protocol 12. Scarab keeps of PlutusV4 its script context,
    * the tag of its hash and the protocol version from which it decodes (the reference's
    * `guardPlutus`, `Language.hs:652-656` at fa5547e6), and evaluates it as this language, V3.
    */
  def evaluatedAs: PlutusLanguage = this match
    case V4    => V3
    case other => other
