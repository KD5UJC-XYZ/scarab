### Changed (storage format guard, #1865)

- Allow the exact additional paths needed by the approved storage format change in #1874, the Leios reference build's re-pin to rc-2026w51. The exception applies only to that pull request, and a follow-up pull request removes it once #1874 merges (FMT-1). This guard change itself changes no persisted byte.
