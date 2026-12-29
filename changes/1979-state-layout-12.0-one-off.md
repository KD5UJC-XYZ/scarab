### Changed (storage format guard, #1979)

- Allow the exact additional paths needed by the approved storage format change in #1989, the `12.0` build's state layout. The exception applies only to that pull request, and a follow-up pull request removes it once #1989 merges (FMT-1). This guard change itself changes no persisted byte.
