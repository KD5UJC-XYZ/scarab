### Fixed (CI, #1171)

- The nightly flaky-test report reads coloured job logs and identifies failed jobs with unreadable logs or
  no named MUnit failure. It continues collecting named tests from the other jobs.
