### Changed (era types, #85)

- The era rules that apply Shelley, Allegra and Mary blocks take less time per block, with the same results. A run
  reads the stored outputs it has not read yet in one pass. A block reads the parameters in force once, and the
  governance state's read reuses that reading for the same record. The check that a bounded ratio's parts fit in
  64 bits no longer builds a big integer for each part. Every era's parameters, and its Alonzo-to-Conway runs,
  share the first and last of these.
