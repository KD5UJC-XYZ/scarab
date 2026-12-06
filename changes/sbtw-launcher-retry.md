### Fixed (build)

- `scripts/sbtw` retries the sbt launcher's download when Maven Central answers with a rate limit (429) or another
  transient error, and keeps the launcher only once its SHA-256 matches, so a fresh CI runner or release candidate no
  longer fails on its first request and an interrupted download no longer leaves a bad launcher in the cache.
