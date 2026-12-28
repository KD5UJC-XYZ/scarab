### Changed (crypto, node, #1401)

- The BLS voting keys of `--shelley-bls-key` are erased as the VRF and KES keys are: the scalar when a reload replaces
  the key, forging is disabled or the credentials read are not taken, and the native binding's copy after each use.
  Files of flat envelopes are read as bytes, with no `String` or `BigInteger` of the key. What is accepted and refused,
  and every error, are unchanged. The copies this does not reach are listed in
  `docs/security/threat-model.md`, boundary B7.
