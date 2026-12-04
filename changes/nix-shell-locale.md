### Changed (Nix development shell)

- `nix develop` sets `LC_ALL` to `C.UTF-8` when the effective character-type locale is not UTF-8 as the shell's
  glibc sees it (none set, or one it does not have), or any other category names a locale that glibc does not have,
  so the JDK can encode the non-ASCII file names some storage tests create; a UTF-8 locale is left as it is when
  that glibc has every category it names. `docs/nix.md` says so, and that the storage tests that simulate a refused
  cleanup fail when the shell runs as root.
