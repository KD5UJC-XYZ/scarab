### Fixed (scripts, #1737)

- Per-owner cleanup now preserves Git worktrees and local branches. It removes eligible run directories and stopped labelled containers for the named owners. The CLI rejects combining `--owner` with the machine-wide `--stale-days` sweep.
- Run-directory cleanup, in any mode, keeps an entry that is or holds a git checkout or that it could not read in full, lists only directories and symlinks, and refuses a data directory inside a git checkout.
