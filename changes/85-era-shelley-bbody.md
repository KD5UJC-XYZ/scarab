### Added (era types, #85)

- Shelley's BBODY (`bbodyTransition`) for Shelley, Allegra and Mary on the era types, as the reference writes it:
  the body's size and hash against the header's, then LEDGERS at the header's slot and epoch, then the block
  counted for its issuer outside the overlay schedule, every failure recorded in the reference's order; only an era
  whose BBODY is Shelley's can run it. Allegra's and Mary's BBODY are Shelley's with their injections. Each era gets
  its block run with no phase 2, and TPraos's header serves the three eras as it serves Alonzo. On every block of these eras
  in the two era-walking captures, replayed from genesis and in sequence, they give the flat BBODY's verdict and
  state under each reference build, and the node's state after each block under 11.1; under 11.2, whose state layout is not
  implemented, a block that registers a pool has no verdict either way. A recorded refusal put in a block is refused
  for LEDGERS's failures, whose bytes are the reference's.
- The block readers of Shelley, Allegra and Mary read a body's segments in the reference's order: every body, every
  witness set, the auxiliary data's entries (an entry's key refused where it is not an integer), then their indices,
  the counts and the block's length (a missing segment refused where the reference meets the end or the break), so
  a block whose segments hold two causes is refused for the cause the reference reports (the whole block's CBOR is
  still parsed first, and a header's KES signature checked before its body, as on every era). They accept the
  reference's 31 recorded block bodies of these eras, with the recorded hash and transaction ids where the recording
  has them. Nothing in
  the node runs the new BBODY or readers yet; the flat rules still apply these eras' blocks.
