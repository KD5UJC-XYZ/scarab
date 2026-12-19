### Changed (storage format guard, #1002)

- Allow the exact additional paths needed by the approved storage format change in #1881, which makes every reference build's state layout total. The exception applies only to that pull request, and a follow-up pull request removes it once #1881 merges (FMT-1). This guard change itself changes no persisted byte.
