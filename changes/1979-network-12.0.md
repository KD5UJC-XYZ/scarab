### Added (connections and configuration of cardano-node 12.0.0, #1979)

- Under the `12.0` reference build the node offers node-to-node 16 and node-to-client 23 and 24 without experimental
  protocols, as cardano-node 12.0.0 does, and promotes endorser blocks without evicting them from its transaction
  cache. The build is still refused at start; the other builds do not change.
