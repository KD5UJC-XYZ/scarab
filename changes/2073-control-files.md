### Changed (pull request policy, #2073)

- A pull request that changes a control file (the workflows, the guard registry and its runner, the change
  classifier, the test shards' planner, the sbt launcher, the scripts' test runner, the crypto guard and its Semgrep
  rules, the fuzz gate's and the CDDL gate's verdicts, the policy and review scripts, `AGENTS.md`, and the modules
  they import) is a pull request of its own, titled with the type `ci`, that touches only control files,
  documentation and the rest of `scripts/` and `.github/`. The other checks of a pull request run its own workflows
  and scripts, so a pull request could change a codec and, in the same diff, switch off the check that would refuse
  it; every other pull request now runs the target branch's checks. Adding a guard to the registry with the code it
  checks is not a control change.
- The PR policy runs the storage format guard as the target branch holds it over the pull request's files, written
  from git's objects as data (`scripts/head_tree.py`), never checked out or run, so the storage format freeze no
  longer rests on the pull request's own run of the guard.
