### Changed (pull request policy, #161)

- `release/promotion-policy.json` and `release/publication-policy.json`, the parameters a promotion and a publication
  are checked against, are control files: only a pull request titled with the type `ci` changes them, and it may
  change them together with the workflows that read them.
