<!-- SPDX-License-Identifier: Apache-2.0 -->
# iproute `readMaybe` oracle

The reference tells a relay's address from a domain with `readMaybe` of iproute's `Read IP`
(`toRelayAccessPoint`, `RelayAccessPoint.hs:78-82` of ouroboros-network
`c45735a56c567fa977969173d18943bac6bb3821`, and the peer snapshot's `:202-206`). Scarab's
`ReadIp` transcribes that reader. [Main.hs](Main.hs) prints what `readMaybe` makes of each input,
which `ReadIpSuite` holds as literals: an input a line, as the hex of its bytes, answered with
`v4 <hex>` or `v6 <hex>` of the address's bytes, or `-` for none.

It links `iproute-1.7.15` and its parser library `appar-0.1.8`, the versions cardano-node 11.1.3,
11.2.1 and the Leios build link (each release binary's unit ids name them; both are registered in
[the reference registry](../../../docs/data/reference-pins.json)). Those units are in the cabal store of
the Leios reference image (`scarab-leios-testnet:local`, [the Leios decoder image](../leios-testnet/README.md)),
whose GHC 9.10.3 compiles the program. [inputs.py](inputs.py) writes its inputs, one hex line each:
`curated` the table's, `random` 6,000 more drawn with a fixed seed.

```sh
python3 scripts/oracle/iproute-read/inputs.py curated > cases.hex
docker run --rm -v "$PWD/scripts/oracle/iproute-read":/w:ro -v "$PWD/cases.hex":/cases.hex:ro \
  --entrypoint sh scarab-leios-testnet:local -c '
  db=/root/.local/state/cabal/store/ghc-9.10.3-1be3/package.db
  id=$(ghc-pkg --package-db $db field iproute-1.7.15 id | head -1 | cut -d" " -f2)
  ghc-pkg --package-db $db field iproute-1.7.15 depends | grep -q appar-0.1.8 || exit 1
  cd /tmp && cp /w/Main.hs . && ghc -v0 -package-db $db -package-id $id -package bytestring Main.hs -o readip &&
  ./readip < /cases.hex'
```

The suite's table was printed this way. The `random` inputs, strings of address characters and spaces
and mutations of addresses, were read by `ReadIp` and by the oracle once, when the reader was written,
with no difference (#1558). The output itself is not committed.
