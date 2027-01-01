### Fixed (header decoding, #2024)

- On a chain that starts in Shelley, such as Preview, a Byron header from a peer has the slot the Byron genesis gives it,
  as in the reference. The node read it with epochs of one slot. The `started` event's `byronEpochSlots` is now the
  genesis's length there too, not 1.
