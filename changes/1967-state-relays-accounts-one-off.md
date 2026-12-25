### Changed (storage format guard, #1967)

- Allow the exact additional paths needed by the approved storage format change in #1977, which reads a pool's relays and an account address's network in the ledger state as the reference reads them. The exception applies only to that pull request, and a follow-up pull request removes it once #1977 merges (FMT-1). This guard change itself changes no persisted byte.
