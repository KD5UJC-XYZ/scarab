### Added (forging, #1147)
- **A forged block still waiting for chain selection at the next slot is reported.** The forge still waits for chain
  selection's verdict on its own block without a deadline, as cardano-node does. A timer beside that wait offers one
  `adoptionPending` line (`Scarab.Forge.AdoptionPending`, Warning, with the block's `slot`, `hash` and `waitedMs`)
  for a block whose wait is still pending at the onset of the next slot. The counter
  `scarab_forge_adoption_pending_total` counts such waits, and the gauge `scarab_forge_adoption_pending_seconds`
  shows how long the block still waiting has waited, back to 0 at its outcome. cardano-node waits silently: an
  approved Deviation ([ADR 0029](https://github.com/KD5UJC-XYZ/scarab/blob/main/docs/adr/0029-lanes-the-critical-path-never-waits.md#amendment-2026-12-16-the-open-questions-settled)).
