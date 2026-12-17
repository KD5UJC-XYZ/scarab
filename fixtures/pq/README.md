<!-- SPDX-License-Identifier: Apache-2.0 -->
# Post-quantum prototype fixtures

Public inputs for the post-quantum prototype that follows Blink Labs' Dingo (`xyz.kd5ujc.scarab.crypto.pq`).

## CIP-0206 test vectors

`cip0206/test-vectors.json` is `CIP-0206/test-vectors.json` of cardano-foundation/CIPs at commit
`9b02c3e55721ec72dbd2afab2c611efc7400c01e`, licensed CC-BY-4.0, copied unmodified from
blinklabs-io/gouroboros at `ab1345fcdf` (`pqcrypto/testdata/cip0206-test-vectors.json`, whose README states
the source and the licence). Its keys come from fixed public seeds; it holds no secret.

Read by `PqObjectSuite` (crypto): the eight encoding vectors and the eight rejection vectors against
`PqObject.parse`. Read by `PqShimSuite` (crypto), when the post-quantum library is built: the sixteen
verification vectors against `VerifyObject` through the library, where `failure` is a malformed pair
(mismatched schemes, or an object of the wrong kind). The builtin a vector names is not modelled: a
vector whose only fault is the builtin it is given to (an SLH-DSA pair handed to `verifyMlDsaSignature`)
verifies here, as it does in gouroboros's `VerifyObject`, and the suite says so.
