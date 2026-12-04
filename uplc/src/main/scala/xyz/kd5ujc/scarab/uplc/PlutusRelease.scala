// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

/** The plutus release whose `plutus-ledger-api` a reference build links, as far as the ledger's
  * admission and evaluation of a script differ between the releases this evaluator implements. One
  * binary of the reference links one release; Scarab selects it by the build it mirrors (the
  * ledger's `PlutusReleases`), and takes it as a `using` parameter wherever a verdict depends on
  * it. No release is given implicitly: a caller that does not name one does not compile.
  */
enum PlutusRelease derives CanEqual:
  /** Plutus 1.71.0.0 (`261766ad`), linked by cardano-node 11.2.1 and by the Leios builds up to
    * rc-2026w48; below protocol 12 its verdicts are 1.70.0.0's (`507cab8c`), which cardano-node
    * 11.1.3 links, so it stands for both.
    */
  case Plutus1_71

  /** Plutus 1.72.0.0 (`152220ae`, CHaP's revision of the release), linked by the Leios build
    * rc-2026w49 (cardano-node 2570ee81, CHaP index-state 2026-11-18). Against 1.71.0.0 it changes
    * two things a ledger can observe: the scope check of `mkTermToEvaluate` also enters the fields
    * of a `constr` and the scrutinee and branches of a `case` from protocol 12
    * (`PlutusLedgerApi/Common/Eval.hs:130-134`, plutus #7968), and the decoder bounds a constant's
    * type and a `constr` at every protocol, not from protocol 11 only
    * (`PlutusLedgerApi/Common/Versions.hs:391-395`, plutus #7973).
    */
  case Plutus1_72
