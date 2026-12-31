#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
'use strict';
// Prepare a proposal again from its receipt's own inputs, and require the same version, title and files. The Python
// verifier (scripts/release_proposal.py) checks the files; only release-please knows which version the commits ask for,
// so a proposal below that version is found here.
//
//   node scripts/release-please/recheck.cjs --repo DIR --python PYTHON CUT...
const {parseArgs} = require('node:util');
const path = require('node:path');
const {prepare, HistoryScm, blob, json, PROPOSAL, REPOSITORY, TARGET} = require('./coordinator.cjs');

async function recheck(repo, cut, python) {
  const receipt = JSON.parse(blob(repo, cut, PROPOSAL));
  const ordinal = /-[a-z]+\.([0-9]+)$/.exec(receipt.version);
  // The publication authenticates a published baseline; here it is only the point where the history starts.
  const request = {repo, repository: REPOSITORY, target: TARGET, source: receipt.source, authority: receipt.authority,
    channel: receipt.channel, ordinal: ordinal ? Number(ordinal[1]) : null, date: receipt.date, expectedHead: null,
    maintenance: receipt.maintenance, nextVersion: receipt.nextVersion, overrideReason: receipt.overrideReason,
    python, verifyPublished: () => {}, recheck: true};
  const coordinator = await prepare(request, new HistoryScm(request));
  await coordinator.manifest.buildPullRequests();
  const again = coordinator.getReceipt();
  if (!again) throw new Error(`${cut}: release-please proposes nothing from this receipt's inputs`);
  for (const key of ['version', 'pullRequestTitle', 'generatedFiles', 'notesSha256', 'fragmentPlanSha256'])
    if (json(again[key]) !== json(receipt[key])) throw new Error(`${cut}: the proposal's ${key} is not what its inputs give`);
  return again.version;
}

async function main() {
  const {values, positionals} = parseArgs({allowPositionals: true,
    options: {repo: {type: 'string', default: '.'}, python: {type: 'string', default: 'python3'}}});
  for (const cut of positionals) console.log(`${cut}: ${await recheck(path.resolve(values.repo), cut, values.python)} prepared again`);
}
module.exports = {recheck};
if (require.main === module) main().catch(error => {console.error(error.message);process.exitCode = 1;});
