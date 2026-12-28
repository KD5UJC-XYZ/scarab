### Changed (pool tooling, #1404)
- **The KES rotation driver erases a pair only when the node confirms the other one.** Before, a refused reload erased
  the new pair, also when the node had taken it after an earlier signal and forged with its counter; and a run stopped
  during that erasure left the next one to point `current` at an erased generation. Now a refusal puts `current` back to
  the previous pair if the node can load it, keeps both, and ends with exit status 1; every run offers the recorded pair
  again and issues no other. The confirmation must be the last line on the node's credentials since the signal
  (`forgeStarted` no longer counts), and a log that cannot be read is not an empty one.
- **A `gen-...` directory that no `rotation.json` names is no longer erased**; each run names it in a `warning` line, and a
  run that would issue a pair of that name ends with exit status 4. Before, a certificate that `current/node.cert` linked
  to there was lost. `current` moves only to a pair whose key is its certificate's.
- **A pair that was recorded and not yet moved into place when the run stopped is used by the next run**, so the cold key
  signs once for it.
- **A pair the node refuses for good is settled by the operator** (`docs/running/forging.md`, "Settling a rotation by
  hand"); `PoolKesRotationFailing` fires meanwhile. A `rotation.json` of an earlier version is finished the same way.
- A threshold so high that the pair in use would be issued again ends the run with exit status 4; before, the driver could offer, and on a
  refusal erase, the only pair.
