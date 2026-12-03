### Changed (the independent review runs at a pinned model and an effort by level)

- **An agent's independent review runs through `scripts/codex_review.py`**, with one pinned Codex model, read-only
  with the network, at an effort no lower than its change's floor: `medium` for level 0, `high` for a design
  document or ADR and for levels 1 and 2, `xhigh` for levels 3 and 4 (CONTRIBUTING.md, "Independent review"). The
  script refuses a run whose session file shows another model, effort or sandbox, or that changed the worktree,
  and stamps the review it writes.
- **The pull request policy check reads the stamp** for a pull request created at or after its cutoff: the
  "Independent review" section links the review, a comment or a pull request review that starts with a stamp, or a
  GitHub review submitted by a person other than the author; a review written in the section no longer counts, and a
  stamp on a model the script does not accept, or below the floor, is refused. Older pull requests keep the earlier
  rule.
