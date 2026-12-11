### Fixed (Leios, #1689)

- A Conway or Dijkstra selection prepared ahead of its slot withdraws the transactions it had no
  verdict on by their admission tickets, as a Shelley through Babbage one does. A transaction that
  left the mempool and was admitted again after preparation judged it keeps its place.
