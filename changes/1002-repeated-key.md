### Fixed (repeated keys of the configuration, #1002)

- Under `--reference-build 11.2` the last value of a key counts where a `cardano-config` envelope repeats it, at any
  depth, as in cardano-node 11.2.4. The node took the first, so such a file could give the two nodes different settings.
