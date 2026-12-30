### Fixed (Byron header envelope, #2024)

- A Byron main header at the start of a chain that names the genesis hash is refused when headers are checked, as the
  reference refuses it: only a boundary block can come first. The node refused such a block only when it applied it.
- The first Shelley block after a Byron boundary block must be of a later slot, as the reference has it between two eras.
  The header check, the chain of recent blocks and the import of a Scalus database let the two share a slot, as a main
  block of Byron may. No block of the public networks is affected.
