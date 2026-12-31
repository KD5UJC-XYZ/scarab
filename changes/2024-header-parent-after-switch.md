### Fixed (networking, #2024)

- After a switch to another fork, the check of a peer's header could take an older block that both chains share for the
  header's parent, and disconnect the peer for a valid header. It now takes the parent itself.
