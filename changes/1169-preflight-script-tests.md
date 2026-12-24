### Changed (scripts, #1169)

- `scripts/preflight` also runs the unit tests of the scripts, in an environment with the pinned changelog tool
  (`scripts/script_tests.py`, which CI runs too), and the crypto containment guard, now registered in
  `scripts/guards.json`. When the environment cannot be made, as without a network, preflight ends INCOMPLETE. A test
  holds each command step CI runs on a pull request to one that preflight runs, or to a stated reason why it does not;
  steps that run an action, and jobs exempted as a whole, are not compared step by step.
