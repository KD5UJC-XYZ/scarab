<!-- SPDX-License-Identifier: Apache-2.0 -->
# Refresh the official network files built into the node

**Status: Current.** `follow --network preview|preprod|mainnet` reads copies of the networks' official files that are
built into the node ([the official files built in](../running/configuration.md#the-official-files-built-in), #1635).
The published files change between releases (a new peer snapshot, a configuration a network starts to need), so
every release refreshes the copies before its preparation. A refresh changes what the node reads, so it is a level 2
change ([CONTRIBUTING](../../CONTRIBUTING.md#levels)) with its own pull request and changelog fragment.

## Steps

1. Note the revision the pages publish from: the head of `main` of
   [input-output-hk/cardano-playground](https://github.com/input-output-hk/cardano-playground)
   (`gh api repos/input-output-hk/cardano-playground/commits/main --jq .sha`).
2. Fetch each network's files from its page into a new, empty directory outside the checkout: `config.json`,
   `topology.json`, the snapshot the topology names (`peerSnapshotFile`), every file the configuration names
   (`*GenesisFile`, `CheckpointsFile`), from `https://book.play.dev.cardano.org/environments/<network>/<file>`. A file the
   configuration or topology no longer names is dropped; one they name for the first time is added.
3. Check that the fetched files are that revision's, byte for byte: for each file, `git hash-object <file>` equals the
   `sha` that `gh api "repos/input-output-hk/cardano-playground/contents/static/book.play.dev.cardano.org/environments/<network>?ref=<revision>"`
   lists for it. If they differ, the pages moved on while you fetched; start again.
4. Replace `node/src/main/resources/xyz/kd5ujc/scarab/node/networks/<network>/` with the fetched files, unchanged
   (`.gitattributes` keeps their bytes).
   `config-12.0.json` and `dijkstra-genesis.json` are the `12.0` build's: the page's `config.json` of format 5 and the
   genesis it names (for a network whose main page has none yet, from `environments-pre/<network>/`), with their
   revision and date in `OfficialNetwork.source`. The pages can be deployed from a branch (`next-<date>`) before `main`
   has it: step 3's comparison finds the revision.
5. In `node/src/main/scala/xyz/kd5ujc/scarab/node/OfficialNetwork.scala`, set `Revision` and `Retrieved`, and make
   `pinned` list every file of each set with its `sha256sum`.
6. Run `node/testOnly xyz.kd5ujc.scarab.node.OfficialNetworkSuite`: it checks that each set holds exactly its pinned
   files, that each configuration's genesis hashes verify, that each topology's snapshot loads for its network, and that
   no configuration names `DatabasePath`, `SocketPath` or `MempoolCapacityBytesOverride`, which would give `--network`
   a default for `--db`, `--local-socket` or `--mempool-bytes`. A failure there is a finding to raise, not a test to
   change ([raise a deviation or an audit finding](raise-a-deviation-or-audit-finding.md)). Then update
   `fixtures/log/golden.jsonl` for the new revision and date (`LogGoldenSuite`), and refresh the fixture inventory
   (`python3 scripts/check_test_coverage.py --refresh-fixtures`).
7. If a configuration now names a key the node does not read yet, or a file of a kind it has not read before, say so
   in the pull request: the copies are what the release runs with.
8. Run the gates of level 2, and a bounded start of each network from the image built of the branch
   (`follow --network <network> --seconds 300 --db <scratch dir>`), which loads the set, connects and validates some
   blocks; record the commands and counts in the pull request.
