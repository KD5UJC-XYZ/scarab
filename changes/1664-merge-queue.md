### Changed (process, #1664)

- Every workflow that reports a required check runs on `merge_group` too, so GitHub's merge queue can check a pull
  request on top of the target and the pull requests ahead of it before it lands; the queue itself is a repository
  setting. The fuzz gate and the change classification compare a merge group with its `base_sha`, dependency review
  runs on it. On a merge group the PR policy (`scripts/merge_group_policy.py`) finds the group's pull requests from
  the queue's entries, checks that each entry's commit holds its pull request's head squashed (the merged content, not
  the head's name), and runs the policy again on each as it stands, so a review deleted before that check, or a head
  whose content changed after queuing, fails the group; what it cannot read fails
  it too. A test refuses a required check that no job reports, or that a merge group leaves out.
- The required checks no longer name "portable Linux amd64 native byte comparison", which no job has reported since
  #651.
- A rebase past changes of the target that touch none of the pull request's files no longer needs a new review: the
  PR policy compares what each reviewed commit changes (every touched path with its mode and blob before and after)
  with what each commit from the new merge base changes (`scripts/patch_series.py`, run by the workflow on a blob-less
  clone of the whole history) and carries the earlier head's review over when they are the same, in order. A rebase
  onto a target that changed one of the pull request's files, a changed hunk, a resolved conflict, or a commit added,
  dropped or reordered still needs a review.
