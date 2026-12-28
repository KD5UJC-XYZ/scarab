### Changed (BlockFetch, #1403)

- A fetched block of Shelley or a later era has its era, point and body hash compared with the announced header before
  its transactions are decoded, so a body that is not the header's is refused with less work. The same blocks are
  accepted; the refusal of a block that is both mismatched and malformed now names the mismatch.
