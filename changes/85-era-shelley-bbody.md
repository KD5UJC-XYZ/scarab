### Added (era types, #85)

- Shelley's BBODY (`bbodyTransition`) for Shelley, Allegra and Mary on the era types, as the reference writes it:
  the body's size and hash against the header's, then LEDGERS at the header's slot and epoch, then the block
  counted for its issuer outside the overlay schedule, every failure recorded in the reference's order. Allegra's
  and Mary's BBODY are Shelley's with their injections. Each era gets its block run with no phase 2, and TPraos's
  header serves the three eras as it serves Alonzo. On every captured block of these eras, from genesis and in
  sequence, they give the flat BBODY's verdict and state and the node's state after each block; a recorded refusal
  put in a block is refused for LEDGERS's failures, whose bytes are the reference's.
- The block readers of Shelley, Allegra and Mary read a body's segments in the reference's order: every body, every
  witness set, the auxiliary data's entries, then their indices and the counts, so a body refused for two causes is
  refused for the cause the reference reports. They read every recorded block body of these eras as the reference
  read it. Nothing in the node runs the new BBODY or readers yet; the flat rules still apply these eras' blocks.
