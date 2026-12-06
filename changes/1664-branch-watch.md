### Added (ci, #1664)

- A nightly branch watch (`scripts/branch_watch.py`, `.github/workflows/branch-watch.yml`) keeps one issue listing the
  remote branches whose commits reached no base branch and that no pull request carries, their tips older than a day.
  A commit cherry-picked or rebased onto a base counts as landed, as does a branch whose squash-merged pull request had
  its tip as head; a run that cannot read its evidence whole fails as incomplete and leaves the issue as it is.
- A branch kept unlanded on purpose is named in `docs/data/branch-watch-held.txt` with its issue and reason, and the
  issue lists it apart from the branches no one has accounted for, which come newest first with their nearest base.
