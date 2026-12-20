# A Plutus validity upper bound past the forecast horizon: cardano-node 11.2.4's refusal

`refusal.json` holds one refusal recorded on a throwaway devnet in Conway whose three pools are the Haskell
`cardano-node` 11.2.4 (`206291115de9cc2c6661827e60748468062f421b`; `devnet.py up --node-image` with the
11.2.4 reference image), with the genesis and configuration of `cardano-testnet` as `devnet.py` writes them.

| field | meaning |
|---|---|
| `item` | the signed transaction, with a Plutus V3 minting policy and the validity upper bound `upperBound` |
| `tip` | the node's tip when it refused the transaction, the same before and after |
| `reason` | the complete `ApplyTxErr` the node sent over LocalTxSubmission, with its SHA-256 |

The refusal carries the text of the hard-fork combinator's `PastHorizonException`, whose call stack and bounds
are the build's. 11.1.3's are recorded in [plutus-forecast-horizon](../plutus-forecast-horizon/README.md), with
the states the transactions were judged on. `PastHorizonReferenceSuite` compares Scarab's text with the
reference's in both builds; here it builds the era history from the genesis and the tip, and the state is not
recorded.

To record another: the `ntc` scenario submits such a transaction to both nodes
(`plutus-upper-bound-past-horizon` of `scripts/devnet/ntccases.py`) and compares the refusals whole.
