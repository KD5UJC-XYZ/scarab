### Added (post-quantum prototype, pq-prototype branch)

- On a network whose Shelley genesis enables `pqCrypto` and sets `pqCrypto.plutusBuiltins` to `true`, PlutusV3 and
  PlutusV4 scripts may use the two builtins of the CIP-0206 prototype that Dingo's prototype added,
  `verifyMlDsaSignature` (ML-DSA-44, -65 and -87) and `verifySlhDsaSignature` (SLH-DSA-SHA2-128s), at every
  protocol version, with Dingo's fixed costs, verdicts and failures. This is a Deviation with no Haskell reference,
  kept to this branch. With the setting absent or `false`, on every other network, and in PlutusV1 and PlutusV2, a
  script that names them is malformed, as before.
