### Added (reference re-pin inventory, #1664)
- **A pin of a reference build moves only with a decision on every upstream change.** `scripts/reference_inventory.py`
  lists, for a re-pin, each upstream definition added, changed or removed in the watched files and each upstream test
  case added or changed; the `reference-inventory` guard, in preflight and CI, refuses new pins with no inventory and
  any listed change without a decision (mirrored, covered, not applicable, or a gap with its issue). CI regenerates the
  lists from the pinned upstream commits when they change, and a daily workflow keeps one issue listing the upstream
  changes on the tracked branches that are not classified yet. The Leios build's rc-2026w47 to rc-2026w49 inventory is
  seeded, pending until the re-pin lands.
