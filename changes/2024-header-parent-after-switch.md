### Fixed (networking, #2024)

- A peer whose chain was found at one of our blocks is no longer dropped for its next header when our own chain has left
  that block meanwhile. The node checked the header's number, slot and previous hash against the newest block the two chains
  still shared, not against the header's parent, and refused it as invalid.
