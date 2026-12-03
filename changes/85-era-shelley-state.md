### Added (era types, #85)

- Shelley's, Allegra's and Mary's state classes on the era types: the stake accounts with their pointers, the
  instant stake, the governance state (`EraGov`) and Shelley's certificate state, as the reference's instances
  are; Allegra's and Mary's certificate state comes with their transaction bodies. The node's governance record
  of the three eras is read into the era's record and written back byte for byte, a stored proposal read as the
  flat rule reads it: a field kept unread, a key outside the era, and a value the era's parameter cannot hold
  (such as a maximum header size past a `Word16`) kept apart with its bytes. A parameter record holding such a
  value, which only an adopted legacy proposal leaves, is still refused, as Alonzo's and Babbage's is (a tracked
  gap). Nothing in the node runs them yet; the flat rules still apply these eras' blocks.
