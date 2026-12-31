### Changed (Scalus, #2056)

- The opt-in Scalus snapshot (`SCARAB_SCALUS_SNAPSHOT=1`) is `1.5.0+411-75139a64-SNAPSHOT`, which fails a builtin given an
  empty list of another element type, as the reference does
  ([scalus#589](https://github.com/scalus3/scalus/issues/589)). The default Scalus `1.5.0` does not have the fix, so a node
  run with `--plutus-vm scalus` on it still accepts such a script; the default `--plutus-vm scarab` is not affected.
