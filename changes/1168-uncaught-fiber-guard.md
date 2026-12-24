### Added (build, #1168)

- `scripts/check_uncaught_fibers.py`, run by preflight and CI, refuses a test suite that starts a fiber without `FailsOnUncaught`, against a baseline that only shrinks. The trait moved to codec's test tree, so every module's suites can extend it, and the suites that started fibers without it now do, except `LeiosStoreSuite`.
