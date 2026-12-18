### Changed (storage, pq-prototype branch)

- **Storage format change, V10 in place:** the sidecar of a Shelley-based snapshot holds each pool's last operational
  certificate (hot key and start period) beside its counter in Praos2's chain-dependent state, for the operational
  certificate reuse of Dingo's post-quantum prototype. A V10 snapshot written before the change is refused at start
  with the sidecar schema mismatch; there is no migration from it, as V10 is not deployed. Files of V5 to V9 migrate
  as before and hold no certificate. The Haskell section, and so the import and export of a reference node's
  database, is unchanged.
