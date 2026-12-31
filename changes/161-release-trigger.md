### Changed (release branches, #161)

- A merge into a `release/*` branch starts its release: the version comes from the reviewed proposal in the merged
  commit, and the run waits once for the owner's approval, before the release's tag exists. Publication stays switched
  off until its settings are installed.
- The release checks paused in November run again on every pull request and merge group.
