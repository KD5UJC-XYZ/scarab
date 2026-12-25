### Changed (scripts, #1170)

- The build commands, `scripts/preflight --check` and the devnet refuse a dependency cache they cannot use, naming it
  and `SCARAB_CACHE_DIR`, instead of failing later in a container: for a build, a linked worktree with no populated
  cache of its own or of the main checkout, and a cache the user cannot write; for a devnet, an empty cache. A cache that
  `SCARAB_CACHE_DIR` names is held to the same, but a build may fill an empty one. A main checkout's first build still fills its own `.cache`.
  `scripts/preflight --doctor` warns in the same cases.
