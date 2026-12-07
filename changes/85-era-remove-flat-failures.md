### Removed (era types, #85)

- The flat predicate failure ADT (`PredicateFailure`, `UtxosFailure`, `UtxoFailure`, `UtxowFailure`,
  `PoolFailure`, `DelegFailure`, `GovCertFailure`, `CertFailure`, `CertsFailure`, `GovFailure`)
  and its pre-Conway wire encoder (`PreConwayFailureCbor`), along with the remaining flat-failure
  glue (`LedgerFailure.Rejected`, `TxEnv.static`, `TxEnv.staticOrDefect`, `Refusal.ledger`,
  `Refuse.recorded`, `UpdateChecks.Refusal.inTx`, `ScriptIntegrity.mismatch`,
  `LocalSubmission.NoEncoding`, `FailureCbor.{pool, validationTagMismatch}`, and the dead flat
  `rules.Pool`, `rules.PoolCert`, `rules.CertEnv` and `rules.Withdrawals`). The shared types still
  used by the era rules and wire encoders (`Mismatch`, `VotingPeriod`, `PpupFailure`,
  `PlutusFailure`) move to `FailureTypes.scala` in `xyz.kd5ujc.scarab.ledger`. All test suites
  now assert on each era's own `PredFailure` types and encode pre-Conway refusals through
  `LedgerFailureCbor`. Nothing the node does or stores changes.
