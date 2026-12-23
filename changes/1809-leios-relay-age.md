### Changed (relaying Leios announcements, #1809)

- Whether an announcement is young enough to relay is decided by its age when it was validated, as rc-2026w51 does, and
  no longer by its age when it is accepted or sent. One that waited for its place, or for a peer's credit, is still
  relayed until the node next drops what is too old, which it does once a second, together with the votes.
