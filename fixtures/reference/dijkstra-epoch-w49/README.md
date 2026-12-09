# W49 Dijkstra epoch and governance oracle

On 2026-12-08, Haskell ledger `7e72138b` ticked two genuine W49 ledger states. The private
devnet supplied its first Dijkstra block, slot 207 in epoch 1. The public Musashi Dojo supplied
slot 505431 in epoch 23. The reference node for both was `2d43d1c5`. The [provenance](provenance.json)
binds the snapshot and genesis hashes, source checkouts, build files, executable and generated
state hashes. The [private chain](../../dijkstra-devnet-w49/README.md) identifies the fork.

* [cases.json](cases.json) records 28 paths and 48 tick results. Each state was ticked across
  epoch boundaries with and without starting its reward update first. Additional paths exercise
  pool retirement, re-registration, shared VRF keys, the pledge cap and committee size. The
  cap lowers account rewards on both captures. On the private devnet it also lowers treasury
  income. In each case the reserves increase by the total reduction.
* [ratification.json](ratification.json) records a parameter change proposed in a derived
  Musashi state, its ratification and the following enactment.
* [governance.json](governance.json) records the reference's removal of enacted and expired
  proposal branches, and its crediting of a returned proposal deposit to a delegated account.

The governance proposals are derived test cases. Their source ledger state is public chain
data. The separate direct-Dijkstra genesis experiment uses the [release image defaults](image-genesis/)
from `/app/config` of the W49 reference image pinned in the [private chain manifest](../../dijkstra-devnet-w49/manifest.json).
Its protocol version is 12 and its Byron UTxO is empty. The real Musashi respin starts in Conway
at version 11. Its own genesis supplies the network parameters for the public snapshot ticks.

The oracle keeps selected serialized reference states and a digest for every state. Run
`python3 scripts/oracle/dijkstra-epoch/run.py --w49` to verify the retained inputs and outputs
offline. Add `--replay` to regenerate and compare all results using the measured W49 oracle image.
The Haskell ledger and genesis templates are Apache-2.0. [Oracle build and cases](../../../scripts/oracle/dijkstra-epoch/README.md#final-w49-release).
