### Added (era types, #85)

- Shelley, Allegra and Mary have their protocol parameters on the era types: Shelley's record as higher-kinded
  data, the parameters and an update of each era, their CBOR and descriptions, and the record read from the
  parameters the node keeps and written back to them unchanged. The minimum UTxO value is a class of the eras up to
  Mary, as the decentralisation and the extra entropy are of the eras up to Alonzo and the protocol version of the
  eras up to Babbage. An update proposal of the three eras read the typed way is stored byte for byte as the flat
  decoder stores it, and refused where the reference refuses it.
- The least coin of an output (`getMinCoinTxOut`) of Shelley and Allegra is the minimum UTxO value; Mary's scales it
  to the output's value (`scaledMinDeposit`), as the flat path does.
- Alonzo's parameters and updates are upgraded from Mary's and downgraded to them as the reference's are. An
  upgraded update drops the minimum UTxO value.
- None of this is wired into the node yet: Shelley, Allegra and Mary blocks still run on the flat rules.

### Fixed (ledger, #85)

- A parameter update proposed in Mary and still pending when the chain enters Alonzo loses its minimum UTxO value,
  as cardano-ledger's translation drops it. Two such proposals that differed only in that value now count as one
  update in Alonzo's vote, where they were counted apart. Mainnet, preprod and preview never held such a proposal
  at the boundary.
