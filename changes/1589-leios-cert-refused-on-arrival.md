### Fixed (Leios, #1589)

- A block whose Leios certificate the arrival check rejects is now invalid, as `checkLeiosCert` makes it
  in the reference: the node records it invalid, blames the peer that delivered it for the block itself,
  and runs no chain selection for it, where before it only logged the rejection.
- A certifying block that the arrival check does not refuse, because it could not judge it (its
  predecessor's view not known) or because its verdict is not used (a block forged here, which it judges),
  has its certificate judged in the same way before its endorser block is applied, and a rejection refuses
  the block with the same failure: such a block over an endorser block that cannot be applied no longer
  stops the node. A certificate that holds, or one that neither check can judge (a
  committee the node cannot compute, a failure of the BLS backend), keeps the earlier path, a stop
  included when its endorser block cannot be applied.
