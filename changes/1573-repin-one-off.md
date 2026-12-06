### Changed (storage format guard, #1573)

- The storage format guard's one-off path exceptions are globs, matched as its format-change paths are (`*` within
  one path segment, `**` across them), and one names the paths of the Leios build's re-pin to rc-2026w49, a storage
  format change approved on 2026-12-03, for the pull request that brings the re-pin into `main`.
