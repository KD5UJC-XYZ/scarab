### Fixed (era types, #85)

- The era types' reads of a stored output into Alonzo, Babbage, Conway and Dijkstra refuse a coin outside
  `Word64`, negative or 2^64 and above, as the reads into Shelley, Allegra and Mary do; the output's lovelace is
  the checked coin. No output a chain delivers holds such a coin, and nothing stored changes.
- The size of a multi-asset value, and so Mary's least coin of an output, is counted exactly: a value of more
  than 2^31 bytes of representation, which only memory can hold, was counted in a 32-bit integer and wrapped,
  where the reference counts in 64 bits. Decoded outputs are far below that bound, so no verdict changes.
