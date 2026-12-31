### Added (protected promotion tooling, #161)
- Validate conventional PR titles, and check in trusted code that `main` takes only a promotion: a snapshot of `dev` whose promotion tests passed, checked on the pull request and again in the merge queue.
- `scripts/open_promotion.py` makes the snapshot, runs the tests and opens the pull request; `scripts/promotion_rules.py` renders the branch and tag rulesets. Nothing is switched on: repository settings remain the owner's.
- Report required CI checks for all planned protected PR targets. CDDL selection now reports a required gate even when no comparison is needed, without rebuilding the tool for unrelated changes.
