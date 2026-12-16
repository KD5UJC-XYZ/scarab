### Changed (storage format guard, #1799)

- Allow the exact additional paths needed by the approved storage format change in #1815, the Leios reference build's re-pin to rc-2026w50. The exception applies only to that pull request, and a follow-up pull request removes it once #1815 merges (FMT-1). This guard change itself changes no persisted byte.
