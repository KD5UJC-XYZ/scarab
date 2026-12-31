### Changed (pull request policy, #161)

- `release/publication-policy.json`, the parameters a publication is checked against, is a control file. A pull request
  that changes it is titled with the type `ci` and may change the workflows that read it too; the exceptions are those
  of every control file (CONTRIBUTING.md, "Commits and pull requests").
