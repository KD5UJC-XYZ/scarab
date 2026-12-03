### Changed (Nix development shell)

- `nix develop` sets `LANG` and `LC_ALL` to `C.UTF-8` when the environment names no UTF-8 locale, so the JDK can
  encode the non-ASCII file names some storage tests create; a UTF-8 locale the caller set is kept. `docs/nix.md`
  says so, and that the storage tests that simulate a refused cleanup fail when the shell runs as root.
