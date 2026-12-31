### Changed (changelog, #161)

- A release's changelog is a directory of pages by area, `docs/changelog/<version>/`, for prereleases too, and
  `CHANGELOG.md` links them. `release/changelog-areas.json` places each section by its topic, and a guard refuses a
  section without an area. Release notes are written by hand in `docs/release-notes/<version>.md`.
