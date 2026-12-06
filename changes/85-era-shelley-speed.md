### Changed (era types, #85)

- The era rules that apply Shelley, Allegra and Mary blocks take less time per block, with the same results. A run
  reads the stored outputs it has not read yet in one pass. A block reads the parameters in force once, and the
  governance state's read reuses that reading for the same record. The check that a bounded ratio's parts fit in
  64 bits makes the largest 64-bit number once instead of for each part. The one-pass read of stored outputs also
  serves the Alonzo, Babbage and Conway runs, and the ratio check serves every era's parameters.
