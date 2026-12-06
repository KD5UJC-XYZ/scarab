### Added (reference re-pin inventory, #1664)
- **A pin of a reference build moves only with a decision on every upstream change.** `scripts/reference_inventory.py`
  lists, for a re-pin, each upstream definition added, changed or removed in the watched files and each upstream test
  case added or changed; the `reference-inventory` guard, in preflight and CI, refuses new pins with no inventory and
  any listed change without a decision (mirrored, covered, not applicable, or a gap with its issue). Each upstream
  test case is an item of its own, and the Leios build's inventory includes the Plutus evaluator it links. CI regenerates the
  lists from the pinned upstream commits when they change, and a daily workflow keeps one issue listing the upstream
  changes on the tracked branches that are not classified yet. An inventory also compares the new pins with every
  earlier revision of the build's line that Scarab's code still cites, and the guard refuses a cited pin no build
  accounts for. The Leios build's inventory to rc-2026w49 is seeded from rc-2026w47's pins and the rc-2026w44
  consensus and node its code cites, pending until the re-pin lands.
