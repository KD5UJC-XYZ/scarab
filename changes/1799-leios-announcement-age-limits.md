### Added (Leios, #1799)

- The Leios build reads `LeiosAnnouncementAgeLimits`, as rc-2026w50 and later do: how old, in seconds, an announcement may be for the
  node to relay it and offer its endorser block (`Send`, 300 by default), and to accept it from a peer (`Receive`, 600
  by default), past which the peer is disconnected. Both were constants before. A negative `Send`, or a `Receive` not
  above `Send`, stops start-up.
