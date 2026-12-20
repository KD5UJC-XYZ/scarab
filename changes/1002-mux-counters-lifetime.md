### Fixed (reference build 11.2, #1002)

- Under `--reference-build 11.2` the mux counters' gauges and their log line are written only while the
  peer network runs, as cardano-node 11.2.4's `withCounters` races their loop with diffusion: none
  appear during a long storage open, and the loop and the network end together.
