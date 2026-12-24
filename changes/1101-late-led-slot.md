### Fixed (forging from a leader schedule, #1101)

- With prepared forging (the Leios build), a slot the look-ahead found led is forged late when the slot driver was
  still busy at the onset of the slot after it, as the build's forging loop forges it. Before, the driver passed over
  the slot with no line and no block: a look-ahead whose post-quantum VRF proof ran past the slot after it lost the
  slot.
- A slot the leader schedule leads that the slot driver passes over with no attempt is said in a line of Scarab's own,
  `ledSlotPassed`, and counted (`scarab_forge_led_slots_passed_total`, `ledSlotsPassed` in `forgeEpoch` and
  `/forging`). The reference passes over such a slot without a trace.
