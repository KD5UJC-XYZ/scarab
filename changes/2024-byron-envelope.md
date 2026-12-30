### Fixed (Byron header envelope, #2024)

- A Byron main header at the start of a chain that names the genesis hash is refused, as the reference refuses it: only a
  boundary block can come first. The node took it as the chain's first.
- The first Shelley header after a Byron boundary block must be of a later slot, as the reference has it between two eras.
  The node let the two share a slot, as a main block of Byron may. No block of the public networks is affected.
