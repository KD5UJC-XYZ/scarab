### Changed (process, #1664)

- Every workflow that reports a required check runs on `merge_group` too, so GitHub's merge queue can check a pull
  request on top of the target and the pull requests ahead of it before it lands; the queue itself is a repository
  setting. The fuzz gate and the change classification compare a merge group with its `base_sha`, dependency review
  runs on it, and the PR policy checks a merge group's form only, since the queue admits a pull request only once that
  check, when it is required, passed on the pull request's own event. A test refuses a required check that no job reports, or that a merge
  group leaves out.
- The required checks no longer name "portable Linux amd64 native byte comparison", which no job has reported since
  #651.
