<!-- SPDX-License-Identifier: Apache-2.0 -->
# The configuration cardano-node 11.2.4 publishes

**Status: Current fixture contract.**

`config.json`, `topology.json` and `peer-snapshot.json` of mainnet, preprod and preview, byte for byte from
`share/<network>/` of `cardano-node-11.2.4-linux-amd64.tar.gz`, the archive of the GitHub release 11.2.4 of
`IntersectMBO/cardano-node` (206291115, Apache-2.0), SHA-256
`fb69ec27ecf7ccaa9b44cdc0d4b3cc1e1a97898947b649a451faa9cd48ed5540`.

The genesis files and the checkpoints the archive holds beside them are byte for byte those built into the node
(`node/src/main/resources/xyz/kd5ujc/scarab/node/networks/<network>/`), which the suite takes instead of a second copy.

## Provenance and identity

`SHA256SUMS` lists each file's digest. Repository-wide fixture identities are pinned by
`scripts/check_test_coverage.py`.

## Assertions and limits

[PublishedConfigurationSuite](../../../scala/xyz/kd5ujc/scarab/node/PublishedConfigurationSuite.scala) reads each set as
`--config` and `--topology` under the `11.2` build, up to the point where the node would open its database. No node is
started and no peer is asked for anything.

## Changes and reproduction

The files are never edited. A re-pin of the `11.2` build takes those of the new release's archive, in a directory of
its own name.
