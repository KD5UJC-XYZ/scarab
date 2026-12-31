### Changed (pull request policy, #161)

- `release/promotion-policy.json` and `release/publication-policy.json`, the parameters a promotion and a publication
  are checked against, are control files. A pull request that changes one is titled with the type `ci` and may
  change the workflows that read it too; the exceptions are those of every control file (CONTRIBUTING.md, "Commits and
  pull requests").
