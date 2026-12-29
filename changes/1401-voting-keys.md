### Changed (crypto, node, #1401)

- The BLS voting keys of `--shelley-bls-key` are erased as the VRF and KES keys are: the scalar when a reload replaces
  the key, forging is disabled or the credentials read are not taken, and the native binding's copy after each use.
  The VRF, KES and voting keys a start has read are erased too when it fails before the forger takes them.
  Files of flat envelopes are read as bytes, with no `String` or `BigInteger` of the key. A key in a CBOR byte string of
  indefinite length is refused, as the reference refuses it; what else is accepted and refused, and every other error,
  are unchanged. The copies this does not reach are listed in
  `docs/security/threat-model.md`, boundary B7.
