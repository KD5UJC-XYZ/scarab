### Changed (Leios, #1689)

- The forger prepares transactions ahead of a led slot on the prospective predecessor, restarting
  when the tip changes. `PreparedForgingLeadSlots` defaults to one and zero disables preparation.
  A Dijkstra block that reaches its slot without a matching preparation announces no endorser
  block. A certifying block in that case carries the certificate and no transactions.
