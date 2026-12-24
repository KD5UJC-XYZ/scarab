### Added (build, #1168)

- `scripts/check_uncaught_fibers.py`, run by preflight and CI, refuses a test suite that starts a fiber without `FailsOnUncaught`, against a baseline that only shrinks. The trait moved from network's test tree to codec's, which the tests of every module with such a suite depend on, and the suites that started fibers without it now do, except `LeiosStoreSuite`.
