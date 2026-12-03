### Added (era types, #85)

- Shelley's, Allegra's and Mary's state classes on the era types: the stake accounts with their pointers, the
  instant stake, the governance state (`EraGov`) and Shelley's certificate state, as the reference's instances
  are. The node's governance record of the three eras is read into the era's record and written back byte for
  byte, every stored proposal read as the flat rule reads it: a field kept unread, a key outside the era, and a
  value the era's parameter cannot hold (such as a maximum header size past a `Word16`) kept apart with its
  bytes. Nothing in the node runs them yet; the flat rules still apply these eras' blocks.
