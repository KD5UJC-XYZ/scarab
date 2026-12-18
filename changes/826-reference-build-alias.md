### Added (reference builds, #826)

- `--reference-build leios` names the Leios testnet build, whichever release it is pinned at, so an operator's flag
  need not change at each weekly re-pin. The alias is a flag value only: the start log and the snapshots record the
  build's own name (`leios-rc-2026w50` today), and a file recorded under `leios` is not read. A release line's name
  such as `11.3` is not used as an alias for the Leios build.
