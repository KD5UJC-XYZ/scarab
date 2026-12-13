### Changed (logging, #1742)

- The lines of a block built ahead of its slot and handed over at the slot's onset, `startLeadershipCheck` to
  `forgedBlock`, are written at the onset, when the node confirms the block still holds and hands it over. Each line made before that confirmation
  carries `built`, with the time its step ran and the seconds from then to the confirmation. So such a block's
  lines come no earlier than the onset, as the benchmarking team's specification asks, and the early work stays
  visible in each line. The checks of an attempt that is not handed over keep their own times.
- The pool scenario times an early block's build by `built.at`.
