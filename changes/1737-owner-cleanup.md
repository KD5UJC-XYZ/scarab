### Fixed (scripts, #1737)

- Per-owner cleanup now preserves Git worktrees and local branches. It removes eligible run directories and stopped labelled containers for the named owners. The CLI rejects combining `--owner` with the machine-wide `--stale-days` sweep.
- Cleanup never removes a run directory that is or holds a git checkout, in any mode, and lists only directories and symlinks as run directories.
