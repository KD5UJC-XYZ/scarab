### Changed (Leios forging, #1811)

- A Conway or Dijkstra block that the Leios build forges without having prepared it spends at most 0.1 s on applying the
  mempool's transactions again, as rc-2026w51's does, whatever `MempoolTimeoutCapacity` is. The step in progress at
  that moment still ends. A block prepared ahead of its slot is not affected.
