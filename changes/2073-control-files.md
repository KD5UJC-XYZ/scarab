### Changed (pull request policy, #2073)

- A pull request that changes a control file, one of the files that decide which checks its CI runs and how they
  pass, is a pull request of its own, titled with the type `ci` (CONTRIBUTING.md, "Commits and pull requests"). The
  other checks of a pull request run its own workflows and scripts, so a pull request could change a codec and, in
  the same diff, switch off the check that would refuse it.
- The PR policy runs the default branch's storage format guard over the pull request's files, written from git's
  objects as data (`scripts/head_tree.py`), never checked out or run, so the storage format freeze no longer rests
  on the pull request's own run of the guard. A symbolic link in the pull request's tree fails the policy.
