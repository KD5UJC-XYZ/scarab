### Fixed (forging from a leader schedule, #1101)

- A slot the leader schedule leads that the slot driver passes over with no attempt is said in a line of Scarab's own,
  `ledSlotPassed`, and counted (`scarab_forge_led_slots_passed_total`, `ledSlotsPassed` in `forgeEpoch` and
  `/forging`). The reference passes over such a slot without a trace.
