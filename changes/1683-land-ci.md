### Changed (ci, #1683)

- CI runs on the pull requests into a `land/**` integration branch and on pushes to it, as it does for `main`, so an
  integration branch's checks are seen before its work reaches `main`.
