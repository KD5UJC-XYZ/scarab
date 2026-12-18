### Changed (storage format guard, #1002)

- Allow the exact additional paths needed by the approved storage format change in #1861, the 11.2 reference build's state layout. The exception applies only to that pull request, and a follow-up pull request removes it once #1861 merges (FMT-1). This guard change itself changes no persisted byte.
