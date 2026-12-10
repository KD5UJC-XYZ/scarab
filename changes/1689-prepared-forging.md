### Changed (Leios, #1689)

- The forger prepares transactions ahead of a led slot on the prospective predecessor, restarting
  when the tip changes. `PreparedForgingLeadSlots` defaults to one and zero disables preparation.
  A Dijkstra block that reaches its slot without a matching preparation announces no endorser
  block. A certifying block in that case carries the certificate and no transactions.
- Under the Leios build the forger also prepares the transactions of a Shelley through Babbage slot
  ahead of it (#1573). A transaction that preparation withholds leaves the mempool by its admission
  ticket. A preparation abandoned for an output W49 cannot carry back to the slot's era is replaced
  by the slot's ordinary selection at onset, traced as unprepared.
