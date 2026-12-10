### Changed (forging, #1742)

- A slot the pool does not lead now logs `startLeadershipCheck` before the line that ends it (`nodeNotLeader`, or the
  line of a check before the leader check), as the reference logs it in every slot; it was logged only at a KES
  period change. The leader check still comes from the schedule.
